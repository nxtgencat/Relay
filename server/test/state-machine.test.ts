import { describe, expect, test } from "bun:test";

import {
  EFFECTS,
  SENDING_TIMEOUT_MS,
  UNKNOWN_TTL_MS,
  isTerminalState,
  transition,
  type Ctx,
  type Effect,
  type MsgEvent,
  type MsgState,
  type PartReport,
} from "../src/domain/message-state.ts";
import { FakeClock } from "../src/lib/clock.ts";

const NOW = 1_700_000_000_000;
const EXP = NOW + 3_600_000; // expiresAt: one hour after NOW

function ctx(over: Partial<Ctx> = {}): Ctx {
  return {
    attempts: 0,
    maxAttempts: 3,
    now: NOW,
    expiresAt: EXP,
    entryAt: NOW - 60_000,
    ...over,
  };
}

const ok = (index: number): PartReport => ({ index, result: "ok" });
const err = (index: number, code: string): PartReport => ({
  index,
  result: code,
});

function report(
  dimension: "sent" | "delivered",
  parts: PartReport[],
  partCount: number,
): MsgEvent {
  return { type: "report", dimension, parts, partCount };
}

type Expected =
  | { next: MsgState; effects: Effect[]; deduplicated?: boolean }
  | { error: RegExp };

interface Case {
  name: string;
  state: MsgState;
  event: MsgEvent;
  ctx: Ctx;
  expected: Expected;
}

const TERMINAL: Effect = EFFECTS.terminal;
const CLEAR: Effect = EFFECTS.clearLease;
const INC: Effect = EFFECTS.incrementAttempts;
const RESET: Effect = EFFECTS.resetParts;

const CASES: Case[] = [
  // ---- pending ----
  {
    name: "pending + claim before expiry -> claimed",
    state: "pending",
    event: { type: "claim" },
    ctx: ctx(),
    expected: { next: "claimed", effects: [] },
  },
  {
    name: "pending + claim at expiresAt -> error",
    state: "pending",
    event: { type: "claim" },
    ctx: ctx({ now: EXP }),
    expected: { error: /claim rejected: message expired/ },
  },
  {
    name: "pending + claim after expiresAt -> error",
    state: "pending",
    event: { type: "claim" },
    ctx: ctx({ now: EXP + 1 }),
    expected: { error: /claim rejected: message expired/ },
  },
  {
    name: "pending + lease_expired -> error",
    state: "pending",
    event: { type: "lease_expired" },
    ctx: ctx(),
    expected: { error: /invalid transition: lease_expired from pending/ },
  },
  {
    name: "pending + radio_started -> error",
    state: "pending",
    event: { type: "radio_started" },
    ctx: ctx(),
    expected: { error: /invalid transition: radio_started from pending/ },
  },
  {
    name: "pending + report -> error",
    state: "pending",
    event: report("sent", [ok(0)], 1),
    ctx: ctx(),
    expected: { error: /invalid transition: report from pending/ },
  },
  {
    name: "pending + duplicate_skip -> deduplicated no-op",
    state: "pending",
    event: { type: "duplicate_skip" },
    ctx: ctx(),
    expected: { next: "pending", effects: [], deduplicated: true },
  },
  {
    name: "pending + timeout_sending -> error",
    state: "pending",
    event: { type: "timeout_sending" },
    ctx: ctx(),
    expected: { error: /invalid transition: timeout_sending from pending/ },
  },
  {
    name: "pending + ttl_expired before expiresAt -> error (premature)",
    state: "pending",
    event: { type: "ttl_expired" },
    ctx: ctx({ now: EXP - 1 }),
    expected: { error: /ttl_expired premature/ },
  },
  {
    name: "pending + ttl_expired at expiresAt -> expired",
    state: "pending",
    event: { type: "ttl_expired" },
    ctx: ctx({ now: EXP }),
    expected: { next: "expired", effects: [TERMINAL] },
  },
  {
    name: "pending + cancel -> cancelled",
    state: "pending",
    event: { type: "cancel" },
    ctx: ctx(),
    expected: { next: "cancelled", effects: [TERMINAL] },
  },
  {
    name: "pending + resolve -> error (resolve only from unknown)",
    state: "pending",
    event: { type: "resolve", outcome: "delivered" },
    ctx: ctx(),
    expected: { error: /invalid transition: resolve from pending/ },
  },
  {
    name: "pending + revoked -> deduplicated no-op",
    state: "pending",
    event: { type: "revoked" },
    ctx: ctx(),
    expected: { next: "pending", effects: [], deduplicated: true },
  },

  // ---- claimed ----
  {
    name: "claimed + claim -> error (already claimed)",
    state: "claimed",
    event: { type: "claim" },
    ctx: ctx(),
    expected: { error: /invalid transition: claim from claimed/ },
  },
  {
    name: "claimed + lease_expired -> pending, attempts+1, lease cleared",
    state: "claimed",
    event: { type: "lease_expired" },
    ctx: ctx({ attempts: 0 }),
    expected: { next: "pending", effects: [INC, CLEAR] },
  },
  {
    name: "claimed + lease_expired at attempts boundary -> pending",
    state: "claimed",
    event: { type: "lease_expired" },
    ctx: ctx({ attempts: 1 }),
    expected: { next: "pending", effects: [INC, CLEAR] },
  },
  {
    name: "claimed + lease_expired exhausting attempts -> expired",
    state: "claimed",
    event: { type: "lease_expired" },
    ctx: ctx({ attempts: 2 }),
    expected: { next: "expired", effects: [INC, CLEAR, TERMINAL] },
  },
  {
    name: "claimed + radio_started -> sending",
    state: "claimed",
    event: { type: "radio_started" },
    ctx: ctx(),
    expected: { next: "sending", effects: [] },
  },
  {
    name: "claimed + report sent complete ok -> sent (radio_started lost)",
    state: "claimed",
    event: report("sent", [ok(0)], 1),
    ctx: ctx(),
    expected: { next: "sent", effects: [] },
  },
  {
    name: "claimed + report sent partial ok -> sending",
    state: "claimed",
    event: report("sent", [ok(0)], 2),
    ctx: ctx(),
    expected: { next: "sending", effects: [] },
  },
  {
    name: "claimed + report all ABORTED_LOCAL -> pending requeue",
    state: "claimed",
    event: report("sent", [err(0, "ABORTED_LOCAL")], 1),
    ctx: ctx(),
    expected: { next: "pending", effects: [INC, RESET, CLEAR] },
  },
  {
    name: "claimed + report terminal error -> failed",
    state: "claimed",
    event: report("sent", [err(0, "GENERIC_FAILURE")], 1),
    ctx: ctx(),
    expected: { next: "failed", effects: [CLEAR, TERMINAL] },
  },
  {
    name: "claimed + duplicate_skip -> deduplicated no-op",
    state: "claimed",
    event: { type: "duplicate_skip" },
    ctx: ctx(),
    expected: { next: "claimed", effects: [], deduplicated: true },
  },
  {
    name: "claimed + timeout_sending -> error",
    state: "claimed",
    event: { type: "timeout_sending" },
    ctx: ctx(),
    expected: { error: /invalid transition: timeout_sending from claimed/ },
  },
  {
    name: "claimed + ttl_expired before expiresAt -> error (premature)",
    state: "claimed",
    event: { type: "ttl_expired" },
    ctx: ctx({ now: EXP - 1 }),
    expected: { error: /ttl_expired premature/ },
  },
  {
    name: "claimed + ttl_expired after expiresAt -> expired",
    state: "claimed",
    event: { type: "ttl_expired" },
    ctx: ctx({ now: EXP + 1 }),
    expected: { next: "expired", effects: [CLEAR, TERMINAL] },
  },
  {
    name: "claimed + cancel -> cancelled, lease cleared",
    state: "claimed",
    event: { type: "cancel" },
    ctx: ctx(),
    expected: { next: "cancelled", effects: [CLEAR, TERMINAL] },
  },
  {
    name: "claimed + resolve -> error",
    state: "claimed",
    event: { type: "resolve", outcome: "failed" },
    ctx: ctx(),
    expected: { error: /invalid transition: resolve from claimed/ },
  },
  {
    name: "claimed + revoked -> pending, lease cleared, attempts untouched",
    state: "claimed",
    event: { type: "revoked" },
    ctx: ctx({ attempts: 2 }),
    expected: { next: "pending", effects: [CLEAR] },
  },

  // ---- sending ----
  {
    name: "sending + claim -> error",
    state: "sending",
    event: { type: "claim" },
    ctx: ctx(),
    expected: { error: /invalid transition: claim from sending/ },
  },
  {
    name: "sending + lease_expired -> error (timeout governs sending)",
    state: "sending",
    event: { type: "lease_expired" },
    ctx: ctx(),
    expected: { error: /invalid transition: lease_expired from sending/ },
  },
  {
    name: "sending + radio_started duplicate -> deduplicated no-op",
    state: "sending",
    event: { type: "radio_started" },
    ctx: ctx(),
    expected: { next: "sending", effects: [], deduplicated: true },
  },
  {
    name: "sending + report sent complete all-ok -> sent",
    state: "sending",
    event: report("sent", [ok(0), ok(1)], 2),
    ctx: ctx(),
    expected: { next: "sent", effects: [] },
  },
  {
    name: "sending + report sent partial ok -> stays sending",
    state: "sending",
    event: report("sent", [ok(1)], 2),
    ctx: ctx(),
    expected: { next: "sending", effects: [] },
  },
  {
    name: "sending + report delivered complete all-ok -> delivered (sent skipped)",
    state: "sending",
    event: report("delivered", [ok(0)], 1),
    ctx: ctx(),
    expected: { next: "delivered", effects: [CLEAR, TERMINAL] },
  },
  {
    name: "sending + report one terminal part -> failed",
    state: "sending",
    event: report("sent", [ok(0), err(1, "GENERIC_FAILURE")], 2),
    ctx: ctx(),
    expected: { next: "failed", effects: [CLEAR, TERMINAL] },
  },
  {
    name: "sending + report all retryable complete -> pending requeue",
    state: "sending",
    event: report("sent", [err(0, "RADIO_OFF"), err(1, "NO_SERVICE")], 2),
    ctx: ctx(),
    expected: { next: "pending", effects: [INC, RESET, CLEAR] },
  },
  {
    name: "sending + report all retryable, attempts exhausted -> expired",
    state: "sending",
    event: report("sent", [err(0, "RADIO_OFF")], 1),
    ctx: ctx({ attempts: 2 }),
    expected: { next: "expired", effects: [INC, RESET, CLEAR, TERMINAL] },
  },
  {
    name: "sending + report all retryable after TTL -> expired",
    state: "sending",
    event: report("sent", [err(0, "RADIO_OFF")], 1),
    ctx: ctx({ now: EXP + 1 }),
    expected: { next: "expired", effects: [INC, RESET, CLEAR, TERMINAL] },
  },
  {
    name: "sending + report retryable partial -> stays sending",
    state: "sending",
    event: report("sent", [err(0, "RADIO_OFF")], 2),
    ctx: ctx(),
    expected: { next: "sending", effects: [] },
  },
  {
    name: "sending + report mixed ok+retryable complete -> failed",
    state: "sending",
    event: report("sent", [ok(0), err(1, "RADIO_OFF")], 2),
    ctx: ctx(),
    expected: { next: "failed", effects: [CLEAR, TERMINAL] },
  },
  {
    name: "sending + report mixed ok+retryable partial -> failed immediately",
    state: "sending",
    event: report("sent", [ok(0), err(1, "NO_SERVICE")], 3),
    ctx: ctx(),
    expected: { next: "failed", effects: [CLEAR, TERMINAL] },
  },
  {
    name: "sending + report conflicting duplicate idx: accumulated first wins",
    state: "sending",
    event: report("sent", [err(0, "GENERIC_FAILURE")], 1),
    ctx: ctx({
      partsAccumulated: { sent: { 0: "ok" }, delivered: {} },
    }),
    expected: { next: "sent", effects: [] },
  },
  {
    name: "sending + report conflicting duplicate idx within report: first wins (ok)",
    state: "sending",
    event: report("sent", [ok(0), err(0, "GENERIC_FAILURE")], 1),
    ctx: ctx(),
    expected: { next: "sent", effects: [] },
  },
  {
    name: "sending + report conflicting duplicate idx within report: first wins (error)",
    state: "sending",
    event: report("sent", [err(0, "RADIO_OFF"), ok(0)], 1),
    ctx: ctx(),
    expected: { next: "pending", effects: [INC, RESET, CLEAR] },
  },
  {
    name: "sending + report delivered RESULT_CANCELED -> ignored, stays sending",
    state: "sending",
    event: report("delivered", [err(0, "RESULT_CANCELED")], 1),
    ctx: ctx(),
    expected: { next: "sending", effects: [], deduplicated: true },
  },
  {
    name: "sending + report exact duplicate of recorded part -> deduplicated",
    state: "sending",
    event: report("sent", [ok(0)], 2),
    ctx: ctx({
      partsAccumulated: { sent: { 0: "ok" }, delivered: {} },
    }),
    expected: { next: "sending", effects: [], deduplicated: true },
  },
  {
    name: "sending + report partCount invalid -> error",
    state: "sending",
    event: report("sent", [ok(0)], 0),
    ctx: ctx(),
    expected: { error: /invalid report: partCount/ },
  },
  {
    name: "sending + report part index out of range -> error",
    state: "sending",
    event: report("sent", [ok(2)], 2),
    ctx: ctx(),
    expected: { error: /part index out of range/ },
  },
  {
    name: "sending + duplicate_skip -> deduplicated no-op",
    state: "sending",
    event: { type: "duplicate_skip" },
    ctx: ctx(),
    expected: { next: "sending", effects: [], deduplicated: true },
  },
  {
    name: "sending + timeout_sending before 10m -> error (premature)",
    state: "sending",
    event: { type: "timeout_sending" },
    ctx: ctx({ entryAt: NOW - SENDING_TIMEOUT_MS + 1 }),
    expected: { error: /timeout_sending premature/ },
  },
  {
    name: "sending + timeout_sending at entry+10m -> unknown",
    state: "sending",
    event: { type: "timeout_sending" },
    ctx: ctx({ entryAt: NOW - SENDING_TIMEOUT_MS }),
    expected: { next: "unknown", effects: [] },
  },
  {
    name: "sending + timeout_sending without entryAt -> error",
    state: "sending",
    event: { type: "timeout_sending" },
    ctx: ctx({ entryAt: undefined }),
    expected: { error: /entryAt required for timeout_sending/ },
  },
  {
    name: "sending + ttl_expired -> error (timeout governs sending)",
    state: "sending",
    event: { type: "ttl_expired" },
    ctx: ctx({ now: EXP + 1 }),
    expected: { error: /invalid transition: ttl_expired from sending/ },
  },
  {
    name: "sending + cancel -> error",
    state: "sending",
    event: { type: "cancel" },
    ctx: ctx(),
    expected: { error: /invalid transition: cancel from sending/ },
  },
  {
    name: "sending + resolve -> error",
    state: "sending",
    event: { type: "resolve", outcome: "delivered" },
    ctx: ctx(),
    expected: { error: /invalid transition: resolve from sending/ },
  },
  {
    name: "sending + revoked -> unknown, lease cleared",
    state: "sending",
    event: { type: "revoked" },
    ctx: ctx(),
    expected: { next: "unknown", effects: [CLEAR] },
  },

  // ---- sent ----
  {
    name: "sent + claim -> error",
    state: "sent",
    event: { type: "claim" },
    ctx: ctx(),
    expected: { error: /invalid transition: claim from sent/ },
  },
  {
    name: "sent + lease_expired -> error",
    state: "sent",
    event: { type: "lease_expired" },
    ctx: ctx(),
    expected: { error: /invalid transition: lease_expired from sent/ },
  },
  {
    name: "sent + radio_started -> deduplicated no-op",
    state: "sent",
    event: { type: "radio_started" },
    ctx: ctx(),
    expected: { next: "sent", effects: [], deduplicated: true },
  },
  {
    name: "sent + report delivered complete all-ok -> delivered",
    state: "sent",
    event: report("delivered", [ok(0), ok(1)], 2),
    ctx: ctx({
      partsAccumulated: { sent: { 0: "ok", 1: "ok" }, delivered: {} },
    }),
    expected: { next: "delivered", effects: [CLEAR, TERMINAL] },
  },
  {
    name: "sent + report delivered partial ok -> stays sent",
    state: "sent",
    event: report("delivered", [ok(0)], 2),
    ctx: ctx({
      partsAccumulated: { sent: { 0: "ok", 1: "ok" }, delivered: {} },
    }),
    expected: { next: "sent", effects: [] },
  },
  {
    name: "sent + report delivered terminal error -> failed (sent->failed)",
    state: "sent",
    event: report("delivered", [err(0, "GENERIC_FAILURE")], 1),
    ctx: ctx({
      partsAccumulated: { sent: { 0: "ok" }, delivered: {} },
    }),
    expected: { next: "failed", effects: [CLEAR, TERMINAL] },
  },
  {
    name: "sent + report delivered all retryable -> pending requeue (uniform aggregation)",
    state: "sent",
    event: report("delivered", [err(0, "RADIO_OFF")], 1),
    ctx: ctx({
      partsAccumulated: { sent: { 0: "ok" }, delivered: {} },
    }),
    expected: { next: "pending", effects: [INC, RESET, CLEAR] },
  },
  {
    name: "sent + report duplicate sent ok (already complete) -> deduplicated",
    state: "sent",
    event: report("sent", [ok(0)], 1),
    ctx: ctx({
      partsAccumulated: { sent: { 0: "ok" }, delivered: {} },
    }),
    expected: { next: "sent", effects: [], deduplicated: true },
  },
  {
    name: "sent + duplicate_skip -> deduplicated no-op",
    state: "sent",
    event: { type: "duplicate_skip" },
    ctx: ctx(),
    expected: { next: "sent", effects: [], deduplicated: true },
  },
  {
    name: "sent + timeout_sending -> error (sent never times out)",
    state: "sent",
    event: { type: "timeout_sending" },
    ctx: ctx({ entryAt: NOW - 30 * 24 * 3600_000 }),
    expected: { error: /invalid transition: timeout_sending from sent/ },
  },
  {
    name: "sent + ttl_expired -> error",
    state: "sent",
    event: { type: "ttl_expired" },
    ctx: ctx({ now: EXP + 1 }),
    expected: { error: /invalid transition: ttl_expired from sent/ },
  },
  {
    name: "sent + cancel -> error",
    state: "sent",
    event: { type: "cancel" },
    ctx: ctx(),
    expected: { error: /invalid transition: cancel from sent/ },
  },
  {
    name: "sent + resolve -> error",
    state: "sent",
    event: { type: "resolve", outcome: "failed" },
    ctx: ctx(),
    expected: { error: /invalid transition: resolve from sent/ },
  },
  {
    name: "sent + revoked -> deduplicated no-op",
    state: "sent",
    event: { type: "revoked" },
    ctx: ctx(),
    expected: { next: "sent", effects: [], deduplicated: true },
  },

  // ---- unknown ----
  {
    name: "unknown + claim -> error (never auto-resend)",
    state: "unknown",
    event: { type: "claim" },
    ctx: ctx(),
    expected: { error: /invalid transition: claim from unknown/ },
  },
  {
    name: "unknown + lease_expired -> error",
    state: "unknown",
    event: { type: "lease_expired" },
    ctx: ctx(),
    expected: { error: /invalid transition: lease_expired from unknown/ },
  },
  {
    name: "unknown + radio_started -> deduplicated no-op",
    state: "unknown",
    event: { type: "radio_started" },
    ctx: ctx(),
    expected: { next: "unknown", effects: [], deduplicated: true },
  },
  {
    name: "unknown + late report sent complete ok -> sent (revive)",
    state: "unknown",
    event: report("sent", [ok(0)], 1),
    ctx: ctx(),
    expected: { next: "sent", effects: [] },
  },
  {
    name: "unknown + late report delivered complete ok -> delivered (revive)",
    state: "unknown",
    event: report("delivered", [ok(0)], 1),
    ctx: ctx(),
    expected: { next: "delivered", effects: [CLEAR, TERMINAL] },
  },
  {
    name: "unknown + late report terminal error -> failed (revive)",
    state: "unknown",
    event: report("sent", [err(0, "GENERIC_FAILURE")], 1),
    ctx: ctx(),
    expected: { next: "failed", effects: [CLEAR, TERMINAL] },
  },
  {
    name: "unknown + late report partial ok -> stays unknown",
    state: "unknown",
    event: report("sent", [ok(0)], 2),
    ctx: ctx(),
    expected: { next: "unknown", effects: [] },
  },
  {
    name: "unknown + late report all retryable complete -> pending requeue",
    state: "unknown",
    event: report("sent", [err(0, "NO_SERVICE")], 1),
    ctx: ctx(),
    expected: { next: "pending", effects: [INC, RESET, CLEAR] },
  },
  {
    name: "unknown + duplicate_skip -> deduplicated no-op",
    state: "unknown",
    event: { type: "duplicate_skip" },
    ctx: ctx(),
    expected: { next: "unknown", effects: [], deduplicated: true },
  },
  {
    name: "unknown + timeout_sending -> deduplicated no-op (already unknown)",
    state: "unknown",
    event: { type: "timeout_sending" },
    ctx: ctx(),
    expected: { next: "unknown", effects: [], deduplicated: true },
  },
  {
    name: "unknown + ttl_expired before 7d -> error (premature)",
    state: "unknown",
    event: { type: "ttl_expired" },
    ctx: ctx({ entryAt: NOW - UNKNOWN_TTL_MS + 1 }),
    expected: { error: /ttl_expired premature/ },
  },
  {
    name: "unknown + ttl_expired at entry+7d -> expired",
    state: "unknown",
    event: { type: "ttl_expired" },
    ctx: ctx({ entryAt: NOW - UNKNOWN_TTL_MS }),
    expected: { next: "expired", effects: [CLEAR, TERMINAL] },
  },
  {
    name: "unknown + ttl_expired without entryAt -> error",
    state: "unknown",
    event: { type: "ttl_expired" },
    ctx: ctx({ entryAt: undefined }),
    expected: { error: /entryAt required for ttl_expired/ },
  },
  {
    name: "unknown + cancel -> error (resolve radio question first)",
    state: "unknown",
    event: { type: "cancel" },
    ctx: ctx(),
    expected: { error: /invalid transition: cancel from unknown/ },
  },
  {
    name: "unknown + resolve delivered -> delivered",
    state: "unknown",
    event: { type: "resolve", outcome: "delivered" },
    ctx: ctx(),
    expected: { next: "delivered", effects: [CLEAR, TERMINAL] },
  },
  {
    name: "unknown + resolve failed -> failed",
    state: "unknown",
    event: { type: "resolve", outcome: "failed" },
    ctx: ctx(),
    expected: { next: "failed", effects: [CLEAR, TERMINAL] },
  },
  {
    name: "unknown + revoked -> deduplicated no-op",
    state: "unknown",
    event: { type: "revoked" },
    ctx: ctx(),
    expected: { next: "unknown", effects: [], deduplicated: true },
  },
];

// Terminal states absorb every event: same state, deduplicated, no effects.
const TERMINAL_STATES: MsgState[] = [
  "delivered",
  "failed",
  "expired",
  "cancelled",
];
const EVENT_SAMPLES: MsgEvent[] = [
  { type: "claim" },
  { type: "lease_expired" },
  { type: "radio_started" },
  report("sent", [err(0, "GENERIC_FAILURE")], 1),
  { type: "duplicate_skip" },
  { type: "timeout_sending" },
  { type: "ttl_expired" },
  { type: "cancel" },
  { type: "resolve", outcome: "failed" },
  { type: "revoked" },
];
for (const tstate of TERMINAL_STATES) {
  for (const sample of EVENT_SAMPLES) {
    CASES.push({
      name: `terminal ${tstate} + ${sample.type} -> absorbed deduplicated`,
      state: tstate,
      event: sample,
      ctx: ctx(),
      expected: { next: tstate, effects: [], deduplicated: true },
    });
  }
}

function deepFreeze<T>(value: T): T {
  if (value !== null && typeof value === "object") {
    for (const v of Object.values(value)) deepFreeze(v);
    Object.freeze(value);
  }
  return value;
}

describe("transition (pure message state machine)", () => {
  for (const c of CASES) {
    test(c.name, () => {
      const before = JSON.stringify({
        state: c.state,
        event: c.event,
        ctx: c.ctx,
      });
      deepFreeze(c.ctx);
      deepFreeze(c.event);
      const result = transition(c.state, c.event, c.ctx);
      // Purity: inputs untouched (frozen above; snapshot double-checks).
      expect(
        JSON.stringify({ state: c.state, event: c.event, ctx: c.ctx }),
      ).toBe(before);
      if ("error" in c.expected) {
        expect(result).toHaveProperty("error");
        if ("error" in result) {
          expect(result.error).toMatch(c.expected.error);
        }
      } else {
        expect(result).toEqual(c.expected);
      }
    });
  }

  test("table covers every state x event combination (9 x 10)", () => {
    const combos = new Set(CASES.map((c) => `${c.state}:${c.event.type}`));
    expect(combos.size).toBe(90);
  });
});

describe("effects vocabulary and helpers", () => {
  test("effect names are stable strings", () => {
    expect(EFFECTS.resetParts).toBe("reset_parts");
    expect(EFFECTS.clearLease).toBe("clear_lease");
    expect(EFFECTS.incrementAttempts).toBe("increment_attempts");
    expect(EFFECTS.terminal).toBe("terminal");
  });

  test("isTerminalState truth table", () => {
    const all: MsgState[] = [
      "pending",
      "claimed",
      "sending",
      "sent",
      "delivered",
      "failed",
      "unknown",
      "expired",
      "cancelled",
    ];
    for (const s of all) {
      expect(isTerminalState(s)).toBe(TERMINAL_STATES.includes(s));
    }
  });

  test("clock constants match wire freezes (10m sending, 7d unknown)", () => {
    expect(SENDING_TIMEOUT_MS).toBe(10 * 60_000);
    expect(UNKNOWN_TTL_MS).toBe(7 * 24 * 60 * 60_000);
  });
});

describe("transition driven by FakeClock", () => {
  test("claim eligibility follows the injected clock across expiresAt", () => {
    const clock = new FakeClock(NOW);
    const before = transition(
      "pending",
      { type: "claim" },
      ctx({ now: clock.now() }),
    );
    expect(before).toEqual({ next: "claimed", effects: [] });

    clock.advance(EXP - NOW); // now == expiresAt: no longer claimable
    const at = transition(
      "pending",
      { type: "claim" },
      ctx({ now: clock.now() }),
    );
    expect(at).toHaveProperty("error");

    const expired = transition(
      "pending",
      { type: "ttl_expired" },
      ctx({ now: clock.now() }),
    );
    expect(expired).toEqual({ next: "expired", effects: [TERMINAL] });
  });
});
