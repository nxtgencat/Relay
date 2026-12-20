/**
 * In-memory fixed-window rate limiter (pairing create/complete IP limits,
 * login limit). Single-process MVP: state lives in the app instance and
 * resets on restart (documented, like the SMS pacing bucket).
 */

export interface RateLimitResult {
  readonly allowed: boolean;
  /** Seconds until the current window resets (>= 1 when limited). */
  readonly retryAfterS: number;
}

interface WindowState {
  count: number;
  windowStartMs: number;
}

export class FixedWindowLimiter {
  private readonly windows = new Map<string, WindowState>();

  constructor(
    private readonly limit: number,
    private readonly windowMs: number,
  ) {}

  take(key: string, nowMs: number): RateLimitResult {
    let state = this.windows.get(key);
    if (state === undefined || nowMs - state.windowStartMs >= this.windowMs) {
      state = { count: 0, windowStartMs: nowMs };
      this.windows.set(key, state);
      // Opportunistic prune so the map cannot grow unboundedly.
      if (this.windows.size > 10_000) {
        for (const [k, v] of this.windows) {
          if (nowMs - v.windowStartMs >= this.windowMs) {
            this.windows.delete(k);
          }
        }
      }
    }
    state.count += 1;
    if (state.count <= this.limit) {
      return { allowed: true, retryAfterS: 0 };
    }
    const retryAfterS = Math.max(
      1,
      Math.ceil((state.windowStartMs + this.windowMs - nowMs) / 1000),
    );
    return { allowed: false, retryAfterS };
  }
}

interface TokenBucketState {
  tokens: number;
  lastMs: number;
}

/**
 * Per-key token bucket (API-key REST limit: 600/min sustained, burst 60):
 * buckets start full, refill continuously at `perMinute`, and each allowed
 * request consumes one token. Memory is bounded: once the map exceeds
 * `maxEntries`, idle buckets (untouched for `idleEvictMs`) are evicted on
 * the next take; `prune` forces an eviction sweep. Single-process MVP.
 */
export class TokenBucketLimiter {
  private readonly buckets = new Map<string, TokenBucketState>();
  private readonly perMinute: number;
  private readonly burst: number;
  private readonly maxEntries: number;
  private readonly idleEvictMs: number;

  constructor(
    perMinute: number,
    burst: number,
    opts: {
      readonly maxEntries?: number;
      readonly idleEvictMs?: number;
    } = {},
  ) {
    this.perMinute = perMinute;
    this.burst = burst;
    this.maxEntries = opts.maxEntries ?? 10_000;
    this.idleEvictMs = opts.idleEvictMs ?? 60_000;
  }

  get size(): number {
    return this.buckets.size;
  }

  /** Evict buckets idle for at least `idleEvictMs`; returns evict count. */
  prune(nowMs: number): number {
    let evicted = 0;
    for (const [key, state] of this.buckets) {
      if (nowMs - state.lastMs >= this.idleEvictMs) {
        this.buckets.delete(key);
        evicted += 1;
      }
    }
    return evicted;
  }

  take(key: string, nowMs: number): RateLimitResult {
    if (this.buckets.size > this.maxEntries) {
      this.prune(nowMs);
    }
    let state = this.buckets.get(key);
    if (state === undefined) {
      state = { tokens: this.burst, lastMs: nowMs };
      this.buckets.set(key, state);
    } else if (nowMs > state.lastMs) {
      const refill = ((nowMs - state.lastMs) / 60_000) * this.perMinute;
      state.tokens = Math.min(this.burst, state.tokens + refill);
      state.lastMs = nowMs;
    }
    if (state.tokens >= 1) {
      state.tokens -= 1;
      return { allowed: true, retryAfterS: 0 };
    }
    const msUntilToken = ((1 - state.tokens) / this.perMinute) * 60_000;
    return {
      allowed: false,
      retryAfterS: Math.max(1, Math.ceil(msUntilToken / 1000)),
    };
  }
}

/** Production defaults for the per-API-key bucket (wire.md). */
export const API_RATE_LIMIT_PER_MINUTE = 600;
export const API_RATE_LIMIT_BURST = 60;

export function apiKeyLimiter(
  perMinute: number = API_RATE_LIMIT_PER_MINUTE,
  burst: number = API_RATE_LIMIT_BURST,
): TokenBucketLimiter {
  return new TokenBucketLimiter(perMinute, burst);
}

/** Pairing creation: 5/min/IP (units/server-devices.md, Task 4 handoff). */
export const PAIRING_CREATE_LIMIT_PER_MIN = 5;
/** Pairing complete + SAS confirm: 30/min/IP. */
export const PAIRING_COMPLETE_LIMIT_PER_MIN = 30;
/** Dashboard login attempts: 10/min/IP (catalogs/api.md "rate-limited"). */
export const LOGIN_LIMIT_PER_MIN = 10;

export function pairingCreateLimiter(): FixedWindowLimiter {
  return new FixedWindowLimiter(PAIRING_CREATE_LIMIT_PER_MIN, 60_000);
}

export function pairingCompleteLimiter(): FixedWindowLimiter {
  return new FixedWindowLimiter(PAIRING_COMPLETE_LIMIT_PER_MIN, 60_000);
}

export function loginLimiter(): FixedWindowLimiter {
  return new FixedWindowLimiter(LOGIN_LIMIT_PER_MIN, 60_000);
}
