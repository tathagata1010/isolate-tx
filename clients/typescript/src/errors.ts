/**
 * Abort reasons the server marks as retryable: redoing the step on fresh data can succeed.
 * Used only when a 409 response leaves out the `retryable` field.
 */
const RETRYABLE_REASONS = new Set([
  "WRITE_WRITE_CONFLICT",
  "READ_WRITE_CONFLICT",
  "WOUNDED",
  "LOCK_TIMEOUT",
]);

/**
 * Base class for every error this client throws.
 *
 * `status` is the HTTP status (0 when no response arrived), `code` is the server's `error` field
 * (for example `invalid_request`, `unknown_effect`, `not_active`), or `network_error` / `timeout` /
 * `bad_response` for problems on the client side.
 */
export class IsolateError extends Error {
  /** HTTP status code, or 0 if the request never got a response. */
  readonly status: number;
  /** Machine-readable error code, e.g. `"unknown_effect"`. */
  readonly code: string;
  /** The parsed error body from the server, if there was one. */
  readonly body?: Record<string, unknown>;

  constructor(
    status: number,
    code: string,
    message: string,
    options?: { body?: Record<string, unknown>; cause?: unknown },
  ) {
    super(message, options?.cause !== undefined ? { cause: options.cause } : undefined);
    this.name = new.target.name;
    this.status = status;
    this.code = code;
    if (options?.body !== undefined) this.body = options.body;
  }
}

/**
 * The transaction was aborted by the server (HTTP 409, `error: "aborted"`).
 *
 * When `retryable` is true (`WRITE_WRITE_CONFLICT`, `READ_WRITE_CONFLICT`, `WOUNDED`, `LOCK_TIMEOUT`),
 * begin a new transaction with `retryOf: txId` and redo the step. `Isolate.run` does this for you.
 */
export class TxAbortedError extends IsolateError {
  /** Why the server aborted, e.g. `"WRITE_WRITE_CONFLICT"` or `"IDLE_TIMEOUT"`. */
  readonly reason: string;
  /** True if redoing the step in a new transaction can succeed. */
  readonly retryable: boolean;
  /** Id of the aborted transaction, if known. Pass it as `retryOf` when you retry. */
  readonly txId: string | undefined;

  constructor(
    message: string,
    fields: { reason: string; retryable: boolean; txId?: string; body?: Record<string, unknown> },
  ) {
    super(409, "aborted", message, fields.body !== undefined ? { body: fields.body } : undefined);
    this.reason = fields.reason;
    this.retryable = fields.retryable;
    this.txId = fields.txId;
  }
}

/** The transaction id is unknown to the server or expired (HTTP 404, `tx_not_found`). Begin a new one. */
export class TransactionNotFoundError extends IsolateError {}

/** The API key is missing or wrong (HTTP 401, `unauthorized`). Pass `apiKey` to `new Isolate()`. */
export class UnauthorizedError extends IsolateError {}

/** This server node was replaced by a newer coordinator (HTTP 503, `fenced`). Talk to the new one. */
export class FencedError extends IsolateError {}

/** @internal Turn a non-2xx response into the right error class. */
export function errorFromResponse(status: number, text: string, txId?: string): IsolateError {
  let body: Record<string, unknown> | undefined;
  try {
    const parsed: unknown = JSON.parse(text);
    if (parsed !== null && typeof parsed === "object" && !Array.isArray(parsed)) {
      body = parsed as Record<string, unknown>;
    }
  } catch {
    // not JSON; fall through with the raw text as the message
  }

  const code = typeof body?.["error"] === "string" ? (body["error"] as string) : defaultCode(status);
  const message =
    typeof body?.["message"] === "string" && body["message"]
      ? (body["message"] as string)
      : text.trim().slice(0, 500) || `HTTP ${status}`;
  const opts = body !== undefined ? { body } : undefined;

  if (status === 409 && code === "aborted") {
    const reason = typeof body?.["reason"] === "string" ? (body["reason"] as string) : "UNKNOWN";
    const retryable =
      typeof body?.["retryable"] === "boolean"
        ? (body["retryable"] as boolean)
        : RETRYABLE_REASONS.has(reason);
    const id = typeof body?.["txId"] === "string" ? (body["txId"] as string) : txId;
    return new TxAbortedError(message, {
      reason,
      retryable,
      ...(id !== undefined ? { txId: id } : {}),
      ...(body !== undefined ? { body } : {}),
    });
  }
  if (status === 401 || code === "unauthorized") return new UnauthorizedError(status, code, message, opts);
  if (code === "tx_not_found") return new TransactionNotFoundError(status, code, message, opts);
  if (code === "fenced" || (status === 503 && body?.["error"] === undefined)) {
    return new FencedError(status, "fenced", message, opts);
  }
  return new IsolateError(status, code, message, opts);
}

function defaultCode(status: number): string {
  switch (status) {
    case 400:
      return "invalid_request";
    case 401:
      return "unauthorized";
    case 404:
      return "not_found";
    case 413:
      return "too_large";
    case 429:
      return "too_many_transactions";
    case 503:
      return "fenced";
    default:
      return status >= 500 ? "internal_error" : `http_${status}`;
  }
}
