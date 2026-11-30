"""Exceptions raised by the Isolate client."""

from __future__ import annotations

from typing import Any, Dict, Optional

#: Abort reasons the server marks as retryable (used when a 409 body has no ``retryable`` field).
RETRYABLE_REASONS = frozenset(
    {"WRITE_WRITE_CONFLICT", "READ_WRITE_CONFLICT", "WOUNDED", "LOCK_TIMEOUT"}
)


class IsolateError(Exception):
    """Base class for every error returned by the server or raised by the client.

    Attributes:
        status: HTTP status code (``0`` when the server could not be reached).
        error: The machine-readable ``error`` code, e.g. ``"tx_not_found"``.
        message: Human-readable explanation.
        reason: The ``reason`` field, if the server sent one (mostly for ``aborted``).
        retryable: ``True`` if the server says retrying may succeed.
        tx_id: The transaction this error belongs to, if any.
        body: The full decoded error body.
    """

    def __init__(
        self,
        status: int,
        error: str,
        message: str,
        *,
        reason: Optional[str] = None,
        retryable: bool = False,
        tx_id: Optional[str] = None,
        body: Optional[Dict[str, Any]] = None,
    ) -> None:
        super().__init__(message)
        self.status = status
        self.error = error
        self.message = message
        self.reason = reason
        self.retryable = retryable
        self.tx_id = tx_id
        self.body: Dict[str, Any] = dict(body or {})

    def __str__(self) -> str:
        return f"[{self.status} {self.error}] {self.message}"

    def __repr__(self) -> str:
        return (
            f"{type(self).__name__}(status={self.status!r}, error={self.error!r}, "
            f"message={self.message!r}, reason={self.reason!r}, tx_id={self.tx_id!r})"
        )


class TxAborted(IsolateError):
    """The transaction was aborted (HTTP 409 ``aborted``).

    ``reason`` is e.g. ``"WRITE_WRITE_CONFLICT"``. If ``retryable`` is true, begin a new
    transaction with ``retry_of=err.tx_id`` and redo the step; :meth:`Isolate.run` does this for you.
    """


class TransactionNotActive(IsolateError):
    """The transaction already committed or aborted (HTTP 409 ``not_active``)."""


class TransactionNotFound(IsolateError):
    """Unknown or expired transaction (HTTP 404 ``tx_not_found``)."""


class InvalidRequest(IsolateError):
    """Malformed request, missing field, or key/value too large (HTTP 400, 413)."""


class Unauthorized(IsolateError):
    """Missing or wrong API key (HTTP 401)."""


class UnknownEffect(IsolateError):
    """The effect name is not configured on the server (HTTP 422 ``unknown_effect``)."""


class TooManyTransactions(IsolateError):
    """The server's active-transaction limit was reached (HTTP 429). Back off and retry."""


class InDoubt(IsolateError):
    """The commit outcome is unknown (HTTP 500 ``in_doubt``). Do not retry blindly."""


class Fenced(IsolateError):
    """This server was replaced by a newer coordinator (HTTP 503 ``fenced``)."""


class IsolateConnectionError(IsolateError):
    """The server could not be reached, or the request timed out (``status == 0``)."""


_BY_CODE = {
    "invalid_request": InvalidRequest,
    "too_large": InvalidRequest,
    "unauthorized": Unauthorized,
    "tx_not_found": TransactionNotFound,
    "aborted": TxAborted,
    "not_active": TransactionNotActive,
    "unknown_effect": UnknownEffect,
    "too_many_transactions": TooManyTransactions,
    "in_doubt": InDoubt,
    "fenced": Fenced,
}

_BY_STATUS = {
    400: InvalidRequest,
    401: Unauthorized,
    404: TransactionNotFound,
    413: InvalidRequest,
    422: UnknownEffect,
    429: TooManyTransactions,
    503: Fenced,
}


def error_from_response(
    status: int, body: Any, tx_id: Optional[str] = None
) -> IsolateError:
    """Build the right :class:`IsolateError` subclass from an HTTP error response."""
    payload: Dict[str, Any] = body if isinstance(body, dict) else {}
    code = str(payload.get("error") or "http_error")
    message = str(payload.get("message") or f"HTTP {status}")
    reason = payload.get("reason")
    reason = str(reason) if reason is not None else None
    if "retryable" in payload:
        retryable = bool(payload["retryable"])
    else:
        retryable = reason in RETRYABLE_REASONS
    cls = _BY_CODE.get(code)
    if cls is None:
        # A 409 without a recognised code is treated as an abort; other codes fall back to status.
        cls = TxAborted if status == 409 else _BY_STATUS.get(status, IsolateError)
    return cls(
        status,
        code,
        message,
        reason=reason,
        retryable=retryable,
        tx_id=tx_id,
        body=payload,
    )
