import type { LogLevel } from "@logtape/logtape";
import { z } from "zod";

/**
 * Runtime configuration from environment variables.
 * Field source: docs/blueprint/catalogs/config.md (CFG.*).
 * All fields are optional in the env schema with catalog defaults, except
 * RELAY_ADMIN_PASSWORD which is required (>= 12 chars) outside LAN mode.
 */
export interface Config {
  readonly port: number;
  readonly host: string;
  readonly dbPath: string;
  readonly adminPassword: string | undefined;
  readonly tlsCertFile: string | undefined;
  readonly tlsKeyFile: string | undefined;
  readonly lanMode: boolean;
  readonly publicUrl: string | undefined;
  readonly retentionDays: number;
  readonly messageTtlSeconds: number;
  readonly maxSendAttempts: number;
  readonly webhookTimeoutMs: number;
  readonly logLevel: LogLevel;
  readonly webhookMasterKey: string | undefined;
  readonly sessionSecret: string | undefined;
  readonly smsPerMinuteDefault: number;
  /** Per-API-key REST token bucket: sustained refill per minute. */
  readonly apiRateLimitPerMinute: number;
  /** Per-API-key REST token bucket: burst capacity. */
  readonly apiRateLimitBurst: number;
}

function intEnv(min: number, max: number) {
  return z
    .string()
    .regex(/^-?\d+$/, { error: "expected an integer" })
    .transform((v) => Number.parseInt(v, 10))
    .pipe(z.number().int().min(min).max(max));
}

function boolEnv() {
  return z
    .enum(["true", "false", "1", "0"])
    .transform((v) => v === "true" || v === "1");
}

function logLevelEnv() {
  return z
    .enum(["trace", "debug", "info", "warning", "warn", "error", "fatal"])
    .transform((v): LogLevel => (v === "warn" ? "warning" : v));
}

function urlEnv() {
  return z.string().refine(
    (v) => {
      try {
        new URL(v);
        return true;
      } catch {
        return false;
      }
    },
    { error: "expected a valid URL" },
  );
}

const envSchema = z.object({
  PORT: intEnv(1, 65535).default(8080),
  HOST: z.string().min(1).default("0.0.0.0"),
  RELAY_DB: z.string().min(1).default("./data.db"),
  RELAY_ADMIN_PASSWORD: z
    .string()
    .min(12, "must be at least 12 characters")
    .optional(),
  RELAY_TLS_CERT: z.string().min(1).optional(),
  RELAY_TLS_KEY: z.string().min(1).optional(),
  RELAY_LAN_MODE: boolEnv().default(false),
  RELAY_PUBLIC_URL: urlEnv().optional(),
  RELAY_RETENTION_DAYS: intEnv(0, 3650).default(30),
  RELAY_MSG_TTL: intEnv(1, 604800).default(3600),
  RELAY_MAX_SEND_ATTEMPTS: intEnv(1, 100).default(3),
  RELAY_WEBHOOK_TIMEOUT_MS: intEnv(1, 120000).default(10000),
  RELAY_LOG_LEVEL: logLevelEnv().default("info"),
  RELAY_WEBHOOK_MASTER_KEY: z
    .string()
    .regex(/^[0-9a-fA-F]{64}$/, {
      error: "expected 64 hex characters (32-byte key)",
    })
    .optional(),
  // HMAC key for the dashboard session cookie; when set it must be at
  // least 32 chars (Task 4 hardening). Unset -> generated into DB.settings.
  RELAY_SESSION_SECRET: z
    .string()
    .min(32, "must be at least 32 characters")
    .optional(),
  RELAY_SMS_PER_MINUTE: intEnv(1, 10000).default(30),
  RELAY_API_RATE_LIMIT_PER_MINUTE: intEnv(1, 100000).default(600),
  RELAY_API_RATE_LIMIT_BURST: intEnv(1, 10000).default(60),
});

/** Empty / whitespace-only env values count as unset (e.g. from .env.example). */
function cleanEnv(
  env: Record<string, string | undefined>,
): Record<string, string> {
  const out: Record<string, string> = {};
  for (const [key, value] of Object.entries(env)) {
    if (value !== undefined && value.trim() !== "") {
      out[key] = value;
    }
  }
  return out;
}

/**
 * Parse + validate configuration. Fail-fast: throws an Error naming the
 * offending environment variable (never its value).
 */
export function loadConfig(env: Record<string, string | undefined>): Config {
  const parsed = envSchema.safeParse(cleanEnv(env));
  if (!parsed.success) {
    const detail = parsed.error.issues
      .map((issue) => `${issue.path.join(".") || "(env)"}: ${issue.message}`)
      .join("; ");
    throw new Error(`invalid configuration: ${detail}`);
  }
  const e = parsed.data;

  if (!e.RELAY_LAN_MODE && e.RELAY_ADMIN_PASSWORD === undefined) {
    throw new Error(
      "RELAY_ADMIN_PASSWORD: required (>= 12 characters) unless " +
        "RELAY_LAN_MODE=true (trusted LAN only)",
    );
  }
  if ((e.RELAY_TLS_CERT === undefined) !== (e.RELAY_TLS_KEY === undefined)) {
    throw new Error(
      "RELAY_TLS_CERT and RELAY_TLS_KEY: must be set together (or neither)",
    );
  }

  return {
    port: e.PORT,
    host: e.HOST,
    dbPath: e.RELAY_DB,
    adminPassword: e.RELAY_ADMIN_PASSWORD,
    tlsCertFile: e.RELAY_TLS_CERT,
    tlsKeyFile: e.RELAY_TLS_KEY,
    lanMode: e.RELAY_LAN_MODE,
    publicUrl: e.RELAY_PUBLIC_URL,
    retentionDays: e.RELAY_RETENTION_DAYS,
    messageTtlSeconds: e.RELAY_MSG_TTL,
    maxSendAttempts: e.RELAY_MAX_SEND_ATTEMPTS,
    webhookTimeoutMs: e.RELAY_WEBHOOK_TIMEOUT_MS,
    logLevel: e.RELAY_LOG_LEVEL,
    webhookMasterKey: e.RELAY_WEBHOOK_MASTER_KEY,
    sessionSecret: e.RELAY_SESSION_SECRET,
    smsPerMinuteDefault: e.RELAY_SMS_PER_MINUTE,
    apiRateLimitPerMinute: e.RELAY_API_RATE_LIMIT_PER_MINUTE,
    apiRateLimitBurst: e.RELAY_API_RATE_LIMIT_BURST,
  };
}
