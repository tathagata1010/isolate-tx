package dev.isolate.server;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A failure with an HTTP status and a stable, machine-readable {@code error} code (see
 * docs/http-api.md#errors). The HTTP layer and the MCP layer both render it; the service layer throws it.
 */
final class ApiError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    final int status;
    final String code;
    final String reason;     // abort reason, only for code "aborted"
    final boolean retryable;

    ApiError(int status, String code, String message, String reason, boolean retryable) {
        super(message);
        this.status = status;
        this.code = code;
        this.reason = reason;
        this.retryable = retryable;
    }

    static ApiError badRequest(String message) {
        return new ApiError(400, "invalid_request", message, null, false);
    }

    static ApiError notFound(String txId) {
        return new ApiError(404, "tx_not_found", "transaction " + txId + " does not exist or has expired", null, false);
    }

    static ApiError aborted(String txId, String reason, boolean retryable, String detail) {
        String message = "transaction " + txId + " aborted: " + reason + (detail == null ? "" : " (" + detail + ")");
        return new ApiError(409, "aborted", message, reason, retryable);
    }

    static ApiError notActive(String txId, String status) {
        return new ApiError(409, "not_active", "transaction " + txId + " is " + status, null, false);
    }

    Map<String, Object> body() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        if (reason != null) {
            body.put("reason", reason);
        }
        body.put("retryable", retryable);
        body.put("message", getMessage());
        return body;
    }
}
