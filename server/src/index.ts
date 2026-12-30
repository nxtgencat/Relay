import { buildApp } from "./app.ts";
import { closeDb, openDb } from "./db/client.ts";
import { runMigrations } from "./db/migrate.ts";
import { systemClock } from "./lib/clock.ts";
import { loadConfig, type Config } from "./lib/config.ts";
import { configureLogger, getLogger } from "./lib/logger.ts";
import { createRealtime, type PublishServer } from "./lib/realtime.ts";
import { bootstrapAccount } from "./services/devices.ts";
import type { MessageDeps } from "./services/messages.ts";
import {
  nightlyBackup,
  retentionTick,
  type RetentionDeps,
} from "./services/retention.ts";
import { sweeperTick } from "./services/sweeper.ts";
import { drainDueWebhooks } from "./services/webhook-delivery.ts";
import { WS_BACKPRESSURE_LIMIT, WS_MAX_PAYLOAD_LENGTH } from "./routes/ws.ts";
import packageJson from "../package.json" with { type: "json" };

const VERSION: string = packageJson.version;
const SWEEPER_INTERVAL_MS = 30_000;

/**
 * Boot sequence: config → logger → db open + migrate → bootstrap account →
 * realtime (late-bound to the server) → serve (WS bounded) → 30s sweeper
 * interval → graceful shutdown. Config errors are fatal before the logger
 * exists, so they are reported on stderr (variable names only, never
 * values) and exit non-zero.
 */
function loadConfigOrExit(): Config {
  try {
    return loadConfig(process.env);
  } catch (err) {
    const message =
      err instanceof Error ? err.message : "invalid configuration";
    process.stderr.write(`relay: fatal: ${message}\n`);
    process.exit(1);
  }
}

async function main(): Promise<void> {
  const config = loadConfigOrExit();
  configureLogger(config.logLevel);
  const log = getLogger(["relay", "server"]);

  if (config.lanMode) {
    log.warning(
      "LAN mode enabled: HTTP allowed without TLS — trusted networks only",
    );
  }

  const handle = openDb(config.dbPath);
  const migration = runMigrations(handle);
  if (migration.appliedCount > 0) {
    log.info("database migrations applied", {
      count: migration.appliedCount,
      backup_taken: migration.backupPath !== null,
    });
  }

  const bootstrap = await bootstrapAccount(handle.db, config);
  log.info("primary account ready", { account_created: bootstrap.created });

  // The realtime publish layer needs the Bun server instance, which only
  // exists after Bun.serve returns — late-bind through a mutable holder so
  // services can publish from the first request onward.
  let liveServer: PublishServer | null = null;
  const realtime = createRealtime(() => liveServer);

  const messageDeps: MessageDeps = {
    db: handle.db,
    clock: systemClock,
    config,
    publish: realtime.publish,
  };

  const app = buildApp({
    version: VERSION,
    db: handle.db,
    config,
    clock: systemClock,
    publish: realtime.publish,
  });

  const server = Bun.serve({
    port: config.port,
    hostname: config.host,
    fetch: (req, srv) => app.fetch(req, srv),
    websocket: {
      ...app.websocket,
      maxPayloadLength: WS_MAX_PAYLOAD_LENGTH,
      backpressureLimit: WS_BACKPRESSURE_LIMIT,
    },
    ...(config.tlsCertFile !== undefined && config.tlsKeyFile !== undefined
      ? {
          tls: {
            cert: Bun.file(config.tlsCertFile),
            key: Bun.file(config.tlsKeyFile),
          },
        }
      : {}),
  });
  liveServer = server;

  log.info("relay server listening", {
    host: config.host,
    port: server.port,
    lan_mode: config.lanMode,
    tls: config.tlsCertFile !== undefined,
  });

  let drainInFlight = false;
  const tick = (): void => {
    try {
      sweeperTick(messageDeps, systemClock.now());
    } catch (err) {
      log.error("sweeper tick failed", {
        error: err instanceof Error ? err.message : "unknown error",
      });
    }
    // Webhook drain on the same 30s cadence (accepted simplification vs
    // immediate-on-enqueue); drainDueWebhooks never throws, catch is belt
    // and braces. Lease claims keep overlapping ticks from double-sending,
    // and the in-flight guard keeps a slow drain from piling up behind
    // the interval. Failures log the error name/code only, never messages.
    if (!drainInFlight) {
      drainInFlight = true;
      void drainDueWebhooks(
        { db: handle.db, config, clock: systemClock },
        systemClock.now(),
      )
        .catch((err: unknown) => {
          log.error("webhook drain failed", {
            code: err instanceof Error ? err.name : "error",
          });
        })
        .finally(() => {
          drainInFlight = false;
        });
    }
  };
  tick();
  const sweeperTimer = setInterval(tick, SWEEPER_INTERVAL_MS);

  // Daily retention + backup at 03:17 (in-process Bun.cron). Cron only —
  // no retention tick at boot (boot already sweeper-ticks above); the 30s
  // sweeper still purges idempotency rows if cron registration fails.
  const retentionDeps: RetentionDeps = {
    db: handle.db,
    sqlite: handle.sqlite,
    config,
    clock: systemClock,
  };
  let retentionCron: Bun.CronJob | null = null;
  try {
    retentionCron = Bun.cron("17 3 * * *", () => {
      try {
        retentionTick(retentionDeps, systemClock.now());
      } catch (err) {
        log.error("retention tick failed", {
          code: err instanceof Error ? err.name : "error",
        });
      }
      try {
        nightlyBackup(retentionDeps, systemClock.now());
      } catch (err) {
        log.error("nightly backup failed", {
          code: err instanceof Error ? err.name : "error",
        });
      }
    });
  } catch (err) {
    log.warning("retention cron registration failed", {
      code: err instanceof Error ? err.name : "error",
    });
  }

  let shuttingDown = false;
  const shutdown = (signal: string): void => {
    if (shuttingDown) {
      return;
    }
    shuttingDown = true;
    log.info("shutting down", { signal });
    clearInterval(sweeperTimer);
    try {
      retentionCron?.stop();
    } catch {
      // Cron teardown is best-effort during shutdown.
    }
    void server.stop(false).then(() => {
      closeDb(handle);
      process.exit(0);
    });
  };
  process.once("SIGTERM", () => shutdown("SIGTERM"));
  process.once("SIGINT", () => shutdown("SIGINT"));
}

await main();
