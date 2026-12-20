import { buildApp } from "./app.ts";
import { closeDb, openDb } from "./db/client.ts";
import { runMigrations } from "./db/migrate.ts";
import { loadConfig, type Config } from "./lib/config.ts";
import { configureLogger, getLogger } from "./lib/logger.ts";

const VERSION = "0.1.0";

/**
 * Boot sequence: config → logger → db open + migrate → serve → graceful
 * shutdown. Config errors are fatal before the logger exists, so they are
 * reported on stderr (variable names only, never values) and exit non-zero.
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

  const app = buildApp({ version: VERSION });
  const server = Bun.serve({
    port: config.port,
    hostname: config.host,
    fetch: app.fetch,
    ...(config.tlsCertFile !== undefined && config.tlsKeyFile !== undefined
      ? {
          tls: {
            cert: Bun.file(config.tlsCertFile),
            key: Bun.file(config.tlsKeyFile),
          },
        }
      : {}),
  });

  log.info("relay server listening", {
    host: config.host,
    port: server.port,
    lan_mode: config.lanMode,
    tls: config.tlsCertFile !== undefined,
  });

  let shuttingDown = false;
  const shutdown = (signal: string): void => {
    if (shuttingDown) {
      return;
    }
    shuttingDown = true;
    log.info("shutting down", { signal });
    void server.stop(false).then(() => {
      closeDb(handle);
      process.exit(0);
    });
  };
  process.once("SIGTERM", () => shutdown("SIGTERM"));
  process.once("SIGINT", () => shutdown("SIGINT"));
}

await main();
