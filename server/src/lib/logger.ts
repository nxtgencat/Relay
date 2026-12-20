import {
  configureSync,
  getConsoleSink,
  getJsonLinesFormatter,
  getLogger as logtapeGetLogger,
  type Logger,
  type LogLevel,
  type TextFormatter,
} from "@logtape/logtape";
import {
  DEFAULT_REDACT_FIELDS,
  redactByField,
  type FieldPatterns,
} from "@logtape/redaction";

/**
 * Logging setup (docs/blueprint/foundations/ops-config.md): structured JSON
 * to stdout, one object per line: `{ts, level, unit, msg, ...properties}`.
 * Sensitive fields (tokens, secrets, bodies, phone numbers) are redacted by
 * the sink wrapper — never log them in the first place.
 *
 * This module is the ONLY place allowed to touch the platform console
 * (via the LogTape console sink); everything else logs via `getLogger`.
 */

const REDACT_FIELDS: FieldPatterns = [
  ...DEFAULT_REDACT_FIELDS,
  "body",
  "to",
  "from",
  /phone/i,
  "credential",
  "pairing_secret",
  "secret",
];

/** Remap LogTape's JSON-lines field names to the ops-config shape. */
function relayFormatter(): TextFormatter {
  const base = getJsonLinesFormatter({ categorySeparator: "." });
  return (record) => {
    let parsed: unknown;
    try {
      parsed = JSON.parse(base(record)) as unknown;
    } catch {
      return base(record);
    }
    if (typeof parsed !== "object" || parsed === null) {
      return base(record);
    }
    const obj = parsed as Record<string, unknown>;
    const rawProps = obj.properties;
    const props: Record<string, unknown> =
      typeof rawProps === "object" && rawProps !== null
        ? (rawProps as Record<string, unknown>)
        : {};
    return JSON.stringify({
      ts: obj["@timestamp"] ?? new Date(record.timestamp).toISOString(),
      level: record.level,
      unit: record.category.join("."),
      msg: obj.message ?? "",
      ...props,
    });
  };
}

/** Configure LogTape once at boot (called from src/index.ts). */
export function configureLogger(level: LogLevel): void {
  configureSync({
    sinks: {
      stdout: redactByField(getConsoleSink({ formatter: relayFormatter() }), {
        fieldPatterns: REDACT_FIELDS,
      }),
    },
    loggers: [
      { category: ["relay"], sinks: ["stdout"], lowestLevel: level },
      { category: ["logtape"], sinks: ["stdout"], lowestLevel: "error" },
    ],
    reset: true,
  });
}

/**
 * Logger for a category path, e.g. `getLogger(["relay", "messages"])`.
 * Usable before `configureLogger` (records are dropped until configured).
 */
export function getLogger(category: string[]): Logger {
  return logtapeGetLogger(category);
}
