import type { z } from "zod";

import { AppError } from "./errors.ts";

/**
 * Boundary validation helpers (catalogs/errors.md, wire.md §Conventions):
 * every request body is size-capped (64KB -> 413), JSON-parsed (bad JSON ->
 * 400), then Zod-parsed fail-closed (schema failure -> 400
 * `validation_failed`). All three failures happen before any service call,
 * so malformed/oversized requests perform zero DB writes.
 */

export const MAX_BODY_BYTES = 64 * 1024;

/**
 * Stream-read the body counting bytes; abort (and cancel the reader) as
 * soon as the 64KB cap is exceeded, so a chunked request without
 * Content-Length cannot buffer unbounded input before the check.
 */
async function readBodyWithCap(req: Request): Promise<string> {
  if (req.body === null) {
    return "";
  }
  const reader = req.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) {
      break;
    }
    total += value.byteLength;
    if (total > MAX_BODY_BYTES) {
      await reader.cancel().catch(() => undefined);
      throw AppError.payloadTooLarge();
    }
    chunks.push(value);
  }
  const bytes = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return new TextDecoder().decode(bytes);
}

/**
 * Read + JSON-parse a request body under the 64KB cap, then validate it
 * against `schema`. With `allowEmpty`, a missing/empty body yields `{}` to
 * the schema (used by endpoints whose wire body is `{}`).
 */
export async function parseJsonBody<T>(
  req: Request,
  schema: z.ZodType<T>,
  opts: { readonly allowEmpty?: boolean } = {},
): Promise<T> {
  const contentLength = req.headers.get("content-length");
  if (contentLength !== null) {
    const declared = Number(contentLength);
    if (Number.isFinite(declared) && declared > MAX_BODY_BYTES) {
      throw AppError.payloadTooLarge();
    }
  }
  const text = await readBodyWithCap(req);
  if (text.trim() === "") {
    if (opts.allowEmpty === true) {
      return parseWith(schema, {});
    }
    throw AppError.validation("validation failed");
  }
  let parsed: unknown;
  try {
    parsed = JSON.parse(text) as unknown;
  } catch {
    throw AppError.validation("validation failed");
  }
  return parseWith(schema, parsed);
}

function parseWith<T>(schema: z.ZodType<T>, value: unknown): T {
  const result = schema.safeParse(value);
  if (!result.success) {
    const first = result.error.issues[0];
    const field =
      first !== undefined && first.path.length > 0
        ? first.path.join(".")
        : undefined;
    throw AppError.validation(
      "validation failed",
      field !== undefined ? { field } : undefined,
    );
  }
  return result.data;
}

/** Validate query parameters (values arrive as strings; coerce where needed). */
export function parseQuery<T>(req: Request, schema: z.ZodType<T>): T {
  const url = new URL(req.url);
  const params: Record<string, string> = {};
  for (const [key, value] of url.searchParams) {
    params[key] = value;
  }
  return parseWith(schema, params);
}

/** `Authorization: Bearer <token>` (or null when absent/malformed). */
export function bearerToken(req: Request): string | null {
  const header = req.headers.get("authorization");
  if (header === null) {
    return null;
  }
  const match = /^Bearer\s+(.+)$/i.exec(header.trim());
  return match?.[1]?.trim() || null;
}

/** `x-api-key` header fallback (units/server-api.md auth order). */
export function apiKeyHeader(req: Request): string | null {
  const value = req.headers.get("x-api-key");
  return value !== null && value.trim() !== "" ? value.trim() : null;
}

/** Value of the dashboard session cookie, or null. */
export function cookieValue(req: Request, name: string): string | null {
  const header = req.headers.get("cookie");
  if (header === null) {
    return null;
  }
  for (const part of header.split(";")) {
    const eq = part.indexOf("=");
    if (eq > 0 && part.slice(0, eq).trim() === name) {
      const value = part.slice(eq + 1).trim();
      return value === "" ? null : value;
    }
  }
  return null;
}

/**
 * Client IP for per-IP rate limits: the Bun server's `requestIP` when a
 * live server is present, else the first `X-Forwarded-For` hop (in-process
 * tests / single-operator LAN deployments), else "unknown".
 */
export function clientIp(
  req: Request,
  server?: { requestIP?: (req: Request) => { address: string } | null },
): string {
  const forwarded = req.headers.get("x-forwarded-for");
  if (server?.requestIP !== undefined) {
    try {
      const ip = server.requestIP(req);
      if (ip !== null && ip.address !== "") {
        return ip.address;
      }
    } catch {
      // fall through to header-based detection
    }
  }
  if (forwarded !== null && forwarded.trim() !== "") {
    return forwarded.split(",")[0]?.trim() || "unknown";
  }
  return "unknown";
}
