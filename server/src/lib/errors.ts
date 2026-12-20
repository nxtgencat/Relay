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

  constructor(
    status: number,
    code: string,
    message: string,
    details?: ErrorDetails,
  ) {
    super(message);
    this.name = "AppError";
    this.status = status;
    this.code = code;
    this.details = details;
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

  static internal(message = "internal error"): AppError {
    return new AppError(500, "internal", message);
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
  });
}
