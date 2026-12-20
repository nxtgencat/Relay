import { z } from "zod";

import type { Db } from "../db/client.ts";
import {
  getAccount,
  getApiKey,
  getApiKeyByLookupHash,
  insertApiKey,
  listApiKeys as listApiKeyRows,
  updateApiKey,
  type ApiKeyRow,
} from "../db/repos.ts";
import { SCOPES, type Actor, type Scope } from "../lib/auth.ts";
import type { Clock } from "../lib/clock.ts";
import { AppError } from "../lib/errors.ts";
import { newId } from "../lib/ids.ts";
import { hashToken, newToken } from "../lib/tokens.ts";

/**
 * API-key service (wire.md §Credentials, foundations/security.md): scoped
 * `rt_live_` tokens, SHA-256 lookup hash at rest, masked prefix display,
 * revocable. Plaintext is returned exactly once at creation. Admin
 * creation is gated by the `admin` scope at the route layer (Task 6);
 * this service validates inputs and account existence.
 */

const createApiKeyInputSchema = z.strictObject({
  name: z.string().min(1).max(128),
  scopes: z
    .array(z.enum(SCOPES))
    .min(1)
    .max(SCOPES.length)
    .refine((scopes) => new Set(scopes).size === scopes.length, {
      error: "duplicate scopes",
    }),
});

export interface CreatedApiKey {
  readonly id: string;
  /** Plaintext token — shown once, never stored. */
  readonly plain: string;
  /** Masked display (`rt_live_xxxx...wxyz`), safe to list/store. */
  readonly prefix: string;
  readonly prefixDisplay: string;
  readonly name: string;
  readonly scopes: readonly Scope[];
  readonly createdAt: number;
}

export interface MaskedApiKey {
  readonly id: string;
  readonly name: string;
  readonly prefix: string;
  readonly scopes: readonly Scope[];
  readonly createdAt: number;
  readonly lastUsedAt: number | null;
  readonly revokedAt: number | null;
}

function parseScopes(scopesJson: string): Scope[] {
  const parsed = z.array(z.enum(SCOPES)).safeParse(JSON.parse(scopesJson));
  // Rows are only written by createApiKey; a corrupt row fails closed.
  return parsed.success ? [...parsed.data] : [];
}

export function createApiKey(
  db: Db,
  accountId: string,
  input: unknown,
  clock: Clock,
): CreatedApiKey {
  const parsed = createApiKeyInputSchema.safeParse(input);
  if (!parsed.success) {
    throw AppError.validation("validation failed");
  }
  if (getAccount(db, accountId) === undefined) {
    throw AppError.notFound("account not found");
  }
  const token = newToken("rt_live_");
  const id = newId();
  const createdAt = clock.now();
  insertApiKey(db, {
    id,
    accountId,
    name: parsed.data.name,
    prefix: token.prefixDisplay,
    lookupHash: token.hash,
    scopesJson: JSON.stringify(parsed.data.scopes),
    createdAt,
    lastUsedAt: null,
    revokedAt: null,
  });
  return {
    id,
    plain: token.plain,
    prefix: token.prefixDisplay,
    prefixDisplay: token.prefixDisplay,
    name: parsed.data.name,
    scopes: [...parsed.data.scopes],
    createdAt,
  };
}

/** Masked listing for the dashboard: prefix display only, never plaintext. */
export function listApiKeys(db: Db, accountId: string): MaskedApiKey[] {
  if (getAccount(db, accountId) === undefined) {
    throw AppError.notFound("account not found");
  }
  return listApiKeyRows(db, accountId).map((row) => ({
    id: row.id,
    name: row.name,
    prefix: row.prefix,
    scopes: parseScopes(row.scopesJson),
    createdAt: row.createdAt,
    lastUsedAt: row.lastUsedAt,
    revokedAt: row.revokedAt,
  }));
}

/** Idempotent: re-revoking keeps the original `revoked_at`. */
export function revokeApiKey(db: Db, keyId: string, clock: Clock): ApiKeyRow {
  const row = getApiKey(db, keyId);
  if (row === undefined) {
    throw AppError.notFound("api key not found");
  }
  if (row.revokedAt !== null) {
    return row;
  }
  const updated = updateApiKey(db, keyId, { revokedAt: clock.now() });
  // Row was just read inside the same sync connection; it cannot vanish.
  return updated ?? row;
}

/**
 * Authenticate an `rt_live_` plaintext: SHA-256 lookup, revoked keys
 * rejected. On success stamps `last_used_at` and returns the api-key actor.
 */
export function authenticateApiKey(
  db: Db,
  plain: string,
  clock: Clock,
): Actor | null {
  if (plain === "") {
    return null;
  }
  const row = getApiKeyByLookupHash(db, hashToken(plain));
  if (row === undefined || row.revokedAt !== null) {
    return null;
  }
  updateApiKey(db, row.id, { lastUsedAt: clock.now() });
  return {
    kind: "api-key",
    accountId: row.accountId,
    keyId: row.id,
    scopes: parseScopes(row.scopesJson),
  };
}
