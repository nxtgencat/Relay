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
