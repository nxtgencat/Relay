/**
 * Time source. `now()` returns epoch milliseconds (UTC), per
 * docs/blueprint/catalogs/wire.md timestamp convention.
 */
export interface Clock {
  now(): number;
}

export const systemClock: Clock = Object.freeze({
  now: (): number => Date.now(),
});

/** Deterministic clock for tests (state machine / sweeper). */
export class FakeClock implements Clock {
  private t: number;

  constructor(initialMs = 0) {
    this.t = initialMs;
  }

  now(): number {
    return this.t;
  }

  set(ms: number): void {
    this.t = ms;
  }

  advance(ms: number): void {
    this.t += ms;
  }
}
