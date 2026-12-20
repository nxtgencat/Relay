/**
 * Pure message state machine (no DB, no I/O, no Date.now() — the caller
 * injects time via Ctx.now). Rules are exactly wire.md §State machine +
 * Round-2/Round-3 freezes; units/server-messages.md is subordinate.
 *
 * Effects vocabulary (stable names; Task 5 service consumes these):
 * - "increment_attempts": caller increments DB.messages.attempts by 1.
 *   Emitted on lease-expiry reclaim and on retryable requeue — never on
 *   claim, never on revoke-release.
 * - "reset_parts": caller clears parts_json ({}). Retryable requeue only.
 * - "clear_lease": caller clears claimed_by/claimed_at/lease_expires_at.
 *   Emitted whenever leaving a state that can hold a claimant
 *   (claimed/sending/sent/unknown), including every terminal entry from
 *   those states and revoke-release.
 * - "terminal": next is a terminal state (delivered/failed/expired/
 *   cancelled); caller sets terminal timestamps/error and enqueues the
 *   webhook event in the same transaction.
 * Effects are always listed in that canonical order above.
 *
 * Caller obligations that are implied by (next, event) rather than effects:
 * - next=claimed: set claimed_by/claimed_at/lease_expires_at.
 * - event leaves claimed for sending/sent/delivered/failed: set
 *   device_id := claimed_by (wire.md Round-2 claim assignment).
 * - any accepted report (non-error, non-deduplicated): persist the merged
 *   parts_json. The merge is the caller's, using the same first-wins rule
 *   as ctx.partsAccumulated below; reset_parts overrides it with {}.
 *
 * Parts accumulation (first-wins, deterministic):
 * Ctx.partsAccumulated is the already-persisted per-dimension record
 * ({sent:{idx:result}, delivered:{idx:result}}). transition() merges
 * event.parts into it without mutating inputs: an index already present
 * keeps its existing value (conflicting duplicates lose; the phone logs
 * the conflict), and within one report the earliest entry for an index
 * wins. Aggregation then evaluates the merged record for BOTH dimensions
 * over indexes [0, partCount): terminal error anywhere -> failed; a
 * dimension holding both ok and retryable parts -> failed (mixed, no
 * partial resend, decided immediately rather than at completeness);
 * a dimension complete with only retryable codes -> requeue; delivered
 * complete all-ok -> delivered; sent complete all-ok -> sent; otherwise
 * incomplete -> stay (claimed advances to sending once a report records
 * a new part, since a report proves the radio started).
 * RESULT_CANCELED parts in the delivered dimension are ignored (Round-3:
 * dimension incomplete), never recorded.
 * ABORTED_LOCAL is treated as retryable (Round-3: pre-radio abort reports
 * all-ABORTED_LOCAL and the server requeues, or expires if TTL passed) —
 * see RETRYABLE_ERROR_CODES. Requeue target is expired (not pending)
 * when attempts+1 >= maxAttempts or now >= expiresAt.
 *
 * Guards (all comparisons against the injected ctx.now):
 * - claim requires now < expiresAt; at/after -> error (the sweeper's
 *   ttl_expired event performs the expiry transition).
 * - ttl_expired from pending/claimed requires now >= expiresAt;
 *   from unknown requires entryAt + 7d <= now. Premature -> error.
 * - timeout_sending from sending requires entryAt + 10m <= now.
 *   entryAt is the entry transition time from DB.message_events
 *   (wire.md nit-fixes), never updated_at. Missing entryAt -> error.
 * `sent` never times out and never expires via ttl_expired.
 *
 * Deduplication: terminal states (delivered/failed/expired/cancelled)
 * absorb every event as {next: same, effects: [], deduplicated: true}.
 * duplicate_skip is a no-op in every non-terminal state. A report that
 * records no new part and does not change state is deduplicated.
 * radio_started after the radio already started (sending/sent/unknown)
 * and timeout_sending in unknown are likewise deduplicated. Every other
 * undefined (state, event) pair is an error, never a silent no-op.
 */

export const MSG_STATES = [
  "pending",
  "claimed",
  "sending",
  "sent",
  "delivered",
  "failed",
  "unknown",
  "expired",
  "cancelled",
] as const;
export type MsgState = (typeof MSG_STATES)[number];

export const EFFECTS = {
  incrementAttempts: "increment_attempts",
  resetParts: "reset_parts",
  clearLease: "clear_lease",
  terminal: "terminal",
} as const;
export type Effect = (typeof EFFECTS)[keyof typeof EFFECTS];

/** Sending report timeout (wire.md sweeper: sending 10m -> unknown). */
export const SENDING_TIMEOUT_MS = 10 * 60_000;
/** Unknown lifetime before expiry (wire.md: unknown 7d -> expired). */
export const UNKNOWN_TTL_MS = 7 * 24 * 60 * 60_000;

/**
 * Retryable radio error codes (wire.md Round-2/3): a dimension whose
 * parts are ALL retryable requeues instead of failing. ABORTED_LOCAL is
 * the pre-radio abort code and requeues the same way.
 */
export const RETRYABLE_ERROR_CODES = [
  "RADIO_OFF",
  "NO_SERVICE",
  "ABORTED_LOCAL",
] as const;

const RETRYABLE: ReadonlySet<string> = new Set(RETRYABLE_ERROR_CODES);

export interface PartReport {
  index: number;
  /** "ok" or an UPPER_SNAKE error code (wire.md Round-3 defaults). */
  result: string;
}
export type PartsReport = PartReport;

/** Persisted per-dimension part results: {sent:{idx:result}, ...}. */
export interface PartsAccumulated {
  sent: Record<number, string>;
  delivered: Record<number, string>;
}

export type ReportDimension = "sent" | "delivered";

export type MsgEvent =
  | { type: "claim" }
  | { type: "lease_expired" }
  | { type: "radio_started" }
  | {
      type: "report";
      dimension: ReportDimension;
      parts: PartReport[];
      partCount: number;
    }
  | { type: "duplicate_skip" }
  | { type: "timeout_sending" }
  | { type: "ttl_expired" }
  | { type: "cancel" }
  | { type: "resolve"; outcome: "delivered" | "failed" }
  | { type: "revoked" };

export interface Ctx {
  /** Current stored attempts (before this transition). */
  attempts: number;
  maxAttempts: number;
  /** Injected clock reading, epoch-ms. */
  now: number;
  /** Message expiry (created_at + ttl), epoch-ms. */
  expiresAt: number;
  /** Entry time into the current state (message_events), epoch-ms. */
  entryAt?: number;
  /** Already-recorded part results; merged first-wins. See header. */
  partsAccumulated?: PartsAccumulated;
}

export type TransitionResult =
  | { next: MsgState; effects: Effect[]; deduplicated?: boolean }
  | { error: string };

const TERMINAL_STATES: ReadonlySet<MsgState> = new Set([
  "delivered",
  "failed",
  "expired",
  "cancelled",
]);

export function isTerminalState(state: MsgState): boolean {
  return TERMINAL_STATES.has(state);
}

function ok(next: MsgState, effects: Effect[]): TransitionResult {
  return { next, effects };
}

function dedup(state: MsgState): TransitionResult {
  return { next: state, effects: [], deduplicated: true };
}

function invalid(
  state: MsgState,
  eventType: MsgEvent["type"],
): TransitionResult {
  return { error: `invalid transition: ${eventType} from ${state}` };
}

export function transition(
  state: MsgState,
  event: MsgEvent,
  ctx: Ctx,
): TransitionResult {
  // Terminal states absorb every event: late/duplicate reports after a
  // terminal state are event-log-only at the service layer.
  if (isTerminalState(state)) return dedup(state);
  // duplicate_skip never changes state (wire.md Round-2 no-op reports).
  if (event.type === "duplicate_skip") return dedup(state);

  switch (event.type) {
    case "claim":
      return onClaim(state, ctx);
    case "lease_expired":
      return onLeaseExpired(state, ctx);
    case "radio_started":
      return onRadioStarted(state);
    case "report":
      return onReport(state, event, ctx);
    case "timeout_sending":
      return onTimeoutSending(state, ctx);
    case "ttl_expired":
      return onTtlExpired(state, ctx);
    case "cancel":
      return onCancel(state);
    case "resolve":
      return onResolve(state, event);
    case "revoked":
      return onRevoked(state);
    default: {
      const unreachable: never = event;
      throw new Error(`unreachable event: ${JSON.stringify(unreachable)}`);
    }
  }
}

function onClaim(state: MsgState, ctx: Ctx): TransitionResult {
  if (state !== "pending") return invalid(state, "claim");
  if (ctx.now >= ctx.expiresAt) {
    return { error: "claim rejected: message expired (now >= expiresAt)" };
  }
  return ok("claimed", []);
}

function onLeaseExpired(state: MsgState, ctx: Ctx): TransitionResult {
  if (state !== "claimed") return invalid(state, "lease_expired");
  return ctx.attempts + 1 >= ctx.maxAttempts
    ? ok("expired", [
        EFFECTS.incrementAttempts,
        EFFECTS.clearLease,
        EFFECTS.terminal,
      ])
    : ok("pending", [EFFECTS.incrementAttempts, EFFECTS.clearLease]);
}

function onRadioStarted(state: MsgState): TransitionResult {
  switch (state) {
    case "claimed":
      return ok("sending", []);
    case "sending":
    case "sent":
    case "unknown":
      return dedup(state); // radio already started; duplicate uplink
    default:
      return invalid(state, "radio_started");
  }
}

function onTimeoutSending(state: MsgState, ctx: Ctx): TransitionResult {
  if (state === "unknown") return dedup(state); // already timed out
  if (state !== "sending") return invalid(state, "timeout_sending");
  if (ctx.entryAt === undefined) {
    return { error: "entryAt required for timeout_sending from sending" };
  }
  if (ctx.now < ctx.entryAt + SENDING_TIMEOUT_MS) {
    return { error: "timeout_sending premature: sending younger than 10m" };
  }
  return ok("unknown", []);
}

function onTtlExpired(state: MsgState, ctx: Ctx): TransitionResult {
  switch (state) {
    case "pending":
      return ctx.now >= ctx.expiresAt
        ? ok("expired", [EFFECTS.terminal])
        : { error: "ttl_expired premature: now < expiresAt" };
    case "claimed":
      return ctx.now >= ctx.expiresAt
        ? ok("expired", [EFFECTS.clearLease, EFFECTS.terminal])
        : { error: "ttl_expired premature: now < expiresAt" };
    case "unknown": {
      if (ctx.entryAt === undefined) {
        return { error: "entryAt required for ttl_expired from unknown" };
      }
      return ctx.now >= ctx.entryAt + UNKNOWN_TTL_MS
        ? ok("expired", [EFFECTS.clearLease, EFFECTS.terminal])
        : { error: "ttl_expired premature: unknown younger than 7d" };
    }
    default:
      return invalid(state, "ttl_expired");
  }
}

function onCancel(state: MsgState): TransitionResult {
  switch (state) {
    case "pending":
      return ok("cancelled", [EFFECTS.terminal]);
    case "claimed":
      return ok("cancelled", [EFFECTS.clearLease, EFFECTS.terminal]);
    default:
      return invalid(state, "cancel");
  }
}

function onResolve(
  state: MsgState,
  event: Extract<MsgEvent, { type: "resolve" }>,
): TransitionResult {
  if (state !== "unknown") return invalid(state, "resolve");
  return ok(event.outcome, [EFFECTS.clearLease, EFFECTS.terminal]);
}

function onRevoked(state: MsgState): TransitionResult {
  switch (state) {
    case "claimed":
      // Device released; attempts untouched (that happens on lease expiry).
      return ok("pending", [EFFECTS.clearLease]);
    case "sending":
      return ok("unknown", [EFFECTS.clearLease]);
    default:
      return dedup(state);
  }
}

interface DimensionEval {
  hasTerminalError: boolean;
  hasOk: boolean;
  hasRetryable: boolean;
  allOkComplete: boolean;
  allRetryableComplete: boolean;
}

function evaluateDimension(
  record: Record<number, string>,
  dimension: ReportDimension,
  partCount: number,
): DimensionEval {
  let present = 0;
  let hasTerminalError = false;
  let hasOk = false;
  let hasRetryable = false;
  let allOk = true;
  let allRetryable = true;
  for (let i = 0; i < partCount; i++) {
    const value = record[i];
    // Delivered RESULT_CANCELED is ignored (dimension incomplete).
    if (
      value === undefined ||
      (dimension === "delivered" && value === "RESULT_CANCELED")
    ) {
      allOk = false;
      allRetryable = false;
      continue;
    }
    present++;
    if (value === "ok") {
      hasOk = true;
      allRetryable = false;
    } else if (RETRYABLE.has(value)) {
      hasRetryable = true;
      allOk = false;
    } else {
      hasTerminalError = true;
      allOk = false;
      allRetryable = false;
    }
  }
  const complete = present === partCount;
  return {
    hasTerminalError,
    hasOk,
    hasRetryable,
    allOkComplete: complete && allOk,
    allRetryableComplete: complete && allRetryable,
  };
}

function onReport(
  state: MsgState,
  event: Extract<MsgEvent, { type: "report" }>,
  ctx: Ctx,
): TransitionResult {
  // Reports are meaningful only once a device holds the message
  // (claimed onward). Pending has no claimant to report.
  if (state === "pending") return invalid(state, "report");

  const { partCount } = event;
  if (!Number.isInteger(partCount) || partCount < 1) {
    return {
      error: `invalid report: partCount must be a positive integer, got ${partCount}`,
    };
  }
  for (const part of event.parts) {
    if (
      !Number.isInteger(part.index) ||
      part.index < 0 ||
      part.index >= partCount
    ) {
      return {
        error: `invalid report: part index out of range: ${part.index} (partCount ${partCount})`,
      };
    }
  }

  // Merge first-wins into a copy; inputs are never mutated.
  const accumulated = ctx.partsAccumulated ?? { sent: {}, delivered: {} };
  const merged: Record<ReportDimension, Record<number, string>> = {
    sent: { ...accumulated.sent },
    delivered: { ...accumulated.delivered },
  };
  let newParts = 0;
  for (const part of event.parts) {
    if (event.dimension === "delivered" && part.result === "RESULT_CANCELED") {
      continue;
    }
    const record = merged[event.dimension];
    if (record[part.index] === undefined) {
      record[part.index] = part.result;
      newParts++;
    }
  }

  const sent = evaluateDimension(merged.sent, "sent", partCount);
  const delivered = evaluateDimension(merged.delivered, "delivered", partCount);

  // Precedence (wire.md Round-2 state formula + Round-3 retryable rule):
  // terminal error anywhere > mixed ok+retryable > retryable-complete
  // requeue > delivered all-ok > sent all-ok > incomplete stay.
  if (
    sent.hasTerminalError ||
    delivered.hasTerminalError ||
    (sent.hasOk && sent.hasRetryable) ||
    (delivered.hasOk && delivered.hasRetryable)
  ) {
    return ok("failed", [EFFECTS.clearLease, EFFECTS.terminal]);
  }
  if (sent.allRetryableComplete || delivered.allRetryableComplete) {
    const exhausted =
      ctx.attempts + 1 >= ctx.maxAttempts || ctx.now >= ctx.expiresAt;
    return exhausted
      ? ok("expired", [
          EFFECTS.incrementAttempts,
          EFFECTS.resetParts,
          EFFECTS.clearLease,
          EFFECTS.terminal,
        ])
      : ok("pending", [
          EFFECTS.incrementAttempts,
          EFFECTS.resetParts,
          EFFECTS.clearLease,
        ]);
  }
  if (delivered.allOkComplete) {
    return ok("delivered", [EFFECTS.clearLease, EFFECTS.terminal]);
  }
  if (sent.allOkComplete) {
    // A duplicate report in sent that records nothing new is deduplicated.
    return state === "sent" && newParts === 0 ? dedup(state) : ok("sent", []);
  }
  // Incomplete: a report recording a new part from claimed proves the
  // radio started, so claimed advances to sending.
  const next: MsgState =
    state === "claimed" && newParts > 0 ? "sending" : state;
  return next === state && newParts === 0 ? dedup(state) : ok(next, []);
}
