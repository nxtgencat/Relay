/**
 * API error type + wire envelope (docs/blueprint/catalogs/errors.md):
 * `{ error: { code, message, details? } }` — codes are UPPER_SNAKE tokens
 * mapped to the snake_case strings below per the catalog table.
 */
export type ErrorDetails = Readonly<Record<string, unknown>>;

export interface ErrorBody {
  readonly error: {
    readonly code: string;
    readonly message: string;
    readonly details?: ErrorDetails;
  };
}

export class AppError extends Error {
  readonly status: number;
  readonly code: string;
  readonly details: ErrorDetails | undefined;
  readonly retryAfterS: number | undefined;

  constructor(
    status: number,
    code: string,
    message: string,
    details?: ErrorDetails,
    retryAfterS?: number,
  ) {
    super(message);
    this.name = "AppError";
    this.status = status;
    this.code = code;
    this.details = details;
    this.retryAfterS = retryAfterS;
  }

  static validation(message: string, details?: ErrorDetails): AppError {
    return new AppError(400, "validation_failed", message, details);
  }

  static unauthorized(message = "unauthorized"): AppError {
    return new AppError(401, "unauthorized", message);
  }

  static notFound(message = "not found"): AppError {
    return new AppError(404, "not_found", message);
  }

  /** Valid credential, insufficient scope (catalogs/errors.md ERR.forbidden-scope). */
  static forbiddenScope(scope: string): AppError {
    return new AppError(403, "scope_required", "scope required", { scope });
  }

  /**
   * Unified pairing failure (catalogs/errors.md ERR.pairing-invalid):
   * wrong, expired, and used pairing secrets are indistinguishable.
   */
  static pairingInvalid(): AppError {
    return new AppError(401, "pairing_invalid", "pairing invalid");
  }

  /** State guard conflict, e.g. cancel/resolve on a non-cancellable state. */
  static conflict(message = "conflict"): AppError {
    return new AppError(409, "conflict", message);
  }

  /** Idempotency-Key reused with a different payload fingerprint (422). */
  static keyReused(): AppError {
    return new AppError(
      422,
      "key_reused",
      "idempotency key reused with a different payload",
    );
  }

  /** An identical Idempotency-Key request is still in flight (409). */
  static idempotencyInflight(): AppError {
    return new AppError(
      409,
      "idempotency_inflight",
      "idempotency key request in flight",
    );
  }

  static internal(message = "internal error"): AppError {
    return new AppError(500, "internal", message);
  }

  /** Request body exceeded the 64KB wire cap (catalogs/errors.md). */
  static payloadTooLarge(): AppError {
    return new AppError(413, "payload_too_large", "payload too large");
  }

  /** DB write failure (busy/full/readonly): ERR.queue-backpressure 503. */
  static queueBackpressure(): AppError {
    return new AppError(503, "queue_full", "queue backpressure");
  }

  /** Rate limited; carries `Retry-After` seconds (catalogs/errors.md). */
  static rateLimited(retryAfterS: number): AppError {
    return new AppError(
      429,
      "rate_limited",
      "rate limited",
      undefined,
      retryAfterS,
    );
  }
}

export function errorBody(
  code: string,
  message: string,
  details?: ErrorDetails,
): ErrorBody {
  if (details === undefined) {
    return { error: { code, message } };
  }
  return { error: { code, message, details } };
}

export function errorResponse(error: AppError): Response {
  return Response.json(errorBody(error.code, error.message, error.details), {
    status: error.status,
    headers:
      error.retryAfterS !== undefined
        ? { "retry-after": String(Math.max(1, Math.ceil(error.retryAfterS))) }
        : undefined,
  });
}
