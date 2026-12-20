import { createHash, randomBytes, timingSafeEqual } from "node:crypto";

/**
 * Opaque bearer tokens (wire.md §Credentials): `rt_live_` API keys and
 * `rt_dev_` device credentials are 32 random bytes in base64url. Only the
 * SHA-256 hex (`hash`) is ever stored (`lookup_hash` / `credential_hash`);
 * the plaintext is shown exactly once at creation/rotation.
 */

export type TokenPrefix = "rt_live_" | "rt_dev_";

export interface NewToken {
  readonly plain: string;
  /** SHA-256 hex of `plain` — the only form persisted at rest. */
  readonly hash: string;
  /**
   * Masked display form (`<prefix><first4>...<last4>`, per
   * foundations/security.md "prefix+last4 display"), safe to store in
   * `DB.api_keys.prefix` and show in listings. Never contains the full token.
   */
  readonly prefixDisplay: string;
}

/** SHA-256 hex digest of a token plaintext. */
export function hashToken(token: string): string {
  return createHash("sha256").update(token, "utf8").digest("hex");
}

/** Mint a fresh token: prefix + base64url(32 random bytes). */
export function newToken(prefix: TokenPrefix): NewToken {
  const randomPart = randomBytes(32).toString("base64url");
  const plain = `${prefix}${randomPart}`;
  return {
    plain,
    hash: hashToken(plain),
    prefixDisplay: `${prefix}${randomPart.slice(0, 4)}...${randomPart.slice(-4)}`,
  };
}

/**
 * Constant-time string comparison for secrets (hashes, SAS codes,
 * signatures). Length mismatch returns false without throwing
 * (`timingSafeEqual` requires equal-length buffers); operands here are
 * fixed-length encodings, so length is not secret.
 */
export function secretEquals(a: string, b: string): boolean {
  const bufA = Buffer.from(a, "utf8");
  const bufB = Buffer.from(b, "utf8");
  if (bufA.length !== bufB.length) {
    return false;
  }
  return timingSafeEqual(bufA, bufB);
}
