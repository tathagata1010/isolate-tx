"""Synchronous client: :class:`Isolate`, :class:`Transaction`, :class:`CommitResult`."""

from __future__ import annotations

import functools
import json
import os
import random
import time
from dataclasses import dataclass
from types import TracebackType
from typing import (
    Any,
    Callable,
    Dict,
    Iterable,
    List,
    Mapping,
    Optional,
    Type,
    TypeVar,
)

from ._errors import (
    IsolateError,
    TooManyTransactions,
    TransactionNotActive,
    TransactionNotFound,
    TxAborted,
)
from ._http import HttpTransport, tx_path

T = TypeVar("T")

DEFAULT_URL = "http://localhost:7070"
#: Server limit on keys per read or write request; larger batches are split.
MAX_KEYS_PER_REQUEST = 1000

# Transaction states as seen by the client.
NEW = "NEW"
ACTIVE = "ACTIVE"
COMMITTED = "COMMITTED"
ABORTED = "ABORTED"

# Indirection so tests can replace the sleep/jitter used between retries.
_sleep = time.sleep
_random = random.random


@dataclass(frozen=True)
class CommitResult:
    """What the server returned for a successful commit.

    ``commit_ts`` is a string (64-bit timestamps are sent as strings). ``apply_pending`` is true
    when the commit is durable but writes are still being applied; ``pending_effects`` counts
    queued effects not yet delivered.
    """

    tx_id: str
    commit_ts: str
    read_only: bool
    apply_pending: bool
    pending_effects: int

    @property
    def complete(self) -> bool:
        """True when all writes are applied and no effects are waiting for delivery."""
        return not self.apply_pending and self.pending_effects == 0

    @classmethod
    def _from_json(cls, body: Mapping[str, Any], tx_id: str) -> "CommitResult":
        return cls(
            tx_id=str(body.get("txId", tx_id)),
            commit_ts=str(body.get("commitTs", "")),
            read_only=bool(body.get("readOnly", False)),
            apply_pending=bool(body.get("applyPending", False)),
            pending_effects=int(body.get("pendingEffects", 0) or 0),
        )


def _check_value(key: str, value: Any) -> Optional[str]:
    if value is None or isinstance(value, str):
        return value
    raise TypeError(
        f"value for {key!r} must be str or None, got {type(value).__name__}; "
        "use write_json() to store structured data"
    )


def _payload_str(payload: Any) -> str:
    if isinstance(payload, str):
        return payload
    return json.dumps(payload, separators=(",", ":"), ensure_ascii=False)


def _backoff_delay(attempt: int, base: float, cap: float, rnd: Callable[[], float]) -> float:
    """Exponential backoff with full jitter: uniform(0, min(cap, base * 2**(attempt-1)))."""
    return float(rnd() * min(cap, base * (2.0 ** (attempt - 1))))


def _begin_body(
    agent: str,
    isolation: Optional[str],
    policy: Optional[str],
    expected_tokens: Optional[int],
    lock_timeout_ms: Optional[int],
    idle_timeout_ms: Optional[int],
    retry_of: Optional[str],
) -> Dict[str, Any]:
    if not agent:
        raise ValueError("agent is required")
    body: Dict[str, Any] = {"agent": agent}
    optional = {
        "isolation": isolation,
        "policy": policy,
        "expectedTokens": expected_tokens,
        "lockTimeoutMs": lock_timeout_ms,
        "idleTimeoutMs": idle_timeout_ms,
        "retryOf": retry_of,
    }
    body.update({k: v for k, v in optional.items() if v is not None})
    return body


class Transaction:
    """One server-side transaction. Get one from :meth:`Isolate.transaction`.

    Use it as a context manager: the transaction begins on ``with``, commits when the block
    exits normally (the result is in :attr:`result`), and aborts if the block raises.
    A ``Transaction`` is not safe to share between threads.
    """

    def __init__(self, http: HttpTransport, begin_body: Dict[str, Any]) -> None:
        self._http = http
        self._begin_body = begin_body
        self._status = NEW
        self._abort_error: Optional[TxAborted] = None
        self.tx_id: Optional[str] = None
        """Server-assigned transaction id (a string), set once the transaction has begun."""
        self.snapshot_ts: Optional[str] = None
        """Snapshot timestamp (a string), set once the transaction has begun."""
        self.result: Optional[CommitResult] = None
        """The :class:`CommitResult` after a successful commit, else ``None``."""

    # -- state ---------------------------------------------------------------------------

    @property
    def agent(self) -> str:
        """The agent name this transaction runs as."""
        return str(self._begin_body["agent"])

    @property
    def retry_of(self) -> Optional[str]:
        """The ``txId`` of the attempt this one retries, if any."""
        return self._begin_body.get("retryOf")

    @property
    def status(self) -> str:
        """Client-side state: ``"NEW"``, ``"ACTIVE"``, ``"COMMITTED"`` or ``"ABORTED"``."""
        return self._status

    @property
    def active(self) -> bool:
        """True while the transaction can still read, write and commit."""
        return self._status in (NEW, ACTIVE)

    def begin(self) -> "Transaction":
        """Begin on the server (``POST /v1/tx``). Called for you by ``with`` or the first operation."""
        if self._status != NEW:
            return self
        body = self._http.request("POST", "/v1/tx", self._begin_body)
        self.tx_id = str(body["txId"])
        snap = body.get("snapshotTs")
        self.snapshot_ts = str(snap) if snap is not None else None
        self._status = ACTIVE
        return self

    def _call(self, action: str, body: Mapping[str, Any]) -> Dict[str, Any]:
        if self._status == NEW:
            self.begin()
        if self._status != ACTIVE:
            if self._abort_error is not None:
                raise self._abort_error
            raise TransactionNotActive(
                409,
                "not_active",
                f"tx {self.tx_id} is already {self._status.lower()}",
                tx_id=self.tx_id,
            )
        assert self.tx_id is not None
        try:
            return self._http.request("POST", tx_path(self.tx_id, action), body, tx_id=self.tx_id)
        except TxAborted as exc:
            self._status = ABORTED
            self._abort_error = exc
            raise

    # -- reads ---------------------------------------------------------------------------

    def read(self, key: str) -> Optional[str]:
        """Read one key at this transaction's snapshot. Returns ``None`` if absent."""
        return self.read_many([key])[key]

    def read_many(self, keys: Iterable[str]) -> Dict[str, Optional[str]]:
        """Read several keys in one round trip (split into batches of 1,000).

        Returns a dict with an entry for every requested key; absent keys map to ``None``.
        """
        wanted: List[str] = list(dict.fromkeys(keys))
        out: Dict[str, Optional[str]] = {}
        for i in range(0, len(wanted), MAX_KEYS_PER_REQUEST):
            chunk = wanted[i : i + MAX_KEYS_PER_REQUEST]
            values = self._call("read", {"keys": chunk}).get("values") or {}
            for k in chunk:
                v = values.get(k)
                out[k] = None if v is None else str(v)
        return out

    def read_json(self, key: str, default: Any = None) -> Any:
        """Read a key and decode it as JSON. Returns ``default`` if the key is absent."""
        raw = self.read(key)
        return default if raw is None else json.loads(raw)

    # -- writes --------------------------------------------------------------------------

    def write(self, key: str, value: Optional[str]) -> None:
        """Buffer a write. ``value`` must be a string; ``None`` deletes the key on commit."""
        self.write_many({key: value})

    def write_many(self, writes: Mapping[str, Optional[str]]) -> None:
        """Buffer several writes in one round trip (``None`` values delete)."""
        items = [(k, _check_value(k, v)) for k, v in writes.items()]
        for i in range(0, len(items), MAX_KEYS_PER_REQUEST):
            self._call("write", {"writes": dict(items[i : i + MAX_KEYS_PER_REQUEST])})

    def write_json(self, key: str, obj: Any) -> None:
        """Encode ``obj`` as JSON and buffer it as the key's value."""
        self.write(key, json.dumps(obj, separators=(",", ":"), ensure_ascii=False))

    def delete(self, key: str) -> None:
        """Buffer a delete of ``key`` (same as ``write(key, None)``)."""
        self.write(key, None)

    # -- effects and tokens --------------------------------------------------------------

    def after_commit(self, name: str, payload: Any) -> None:
        """Queue an effect the server delivers only after commit (e.g. ``"issue-refund"``).

        ``payload`` is sent as-is if it is a string, otherwise it is encoded with ``json.dumps``.
        The effect name must be configured on the server, else :class:`UnknownEffect` is raised.
        """
        self._call("effects", {"effects": [{"name": name, "payload": _payload_str(payload)}]})

    def record_tokens(self, tokens: int) -> int:
        """Add LLM tokens spent in this attempt. Returns the running total for the attempt."""
        body = self._call("tokens", {"tokens": int(tokens)})
        return int(body.get("tokens", 0))

    # -- finish --------------------------------------------------------------------------

    def commit(self) -> CommitResult:
        """Validate and commit. Raises :class:`TxAborted` on conflict (check ``.retryable``)."""
        body = self._call("commit", {})
        self._status = COMMITTED
        assert self.tx_id is not None
        self.result = CommitResult._from_json(body, self.tx_id)
        return self.result

    def abort(self) -> None:
        """Throw the work away. Safe to call more than once or after the transaction finished."""
        if self._status == NEW:
            self._status = ABORTED
            return
        if self._status != ACTIVE:
            return
        assert self.tx_id is not None
        try:
            self._http.request("POST", tx_path(self.tx_id, "abort"), {}, tx_id=self.tx_id)
        except (TransactionNotFound, TransactionNotActive, TxAborted):
            pass  # expired or already finished: nothing left to abort
        finally:
            self._status = ABORTED

    def info(self) -> Dict[str, Any]:
        """Server-side status (``GET /v1/tx/{txId}``): status, agent, snapshotTs, tokens."""
        if self.tx_id is None:
            raise TransactionNotFound(404, "tx_not_found", "transaction has not begun")
        return self._http.request("GET", tx_path(self.tx_id), tx_id=self.tx_id)

    def _abort_quietly(self) -> None:
        try:
            self.abort()
        except IsolateError:
            self._status = ABORTED  # best effort; the server's idle timeout cleans up

    # -- context manager -----------------------------------------------------------------

    def __enter__(self) -> "Transaction":
        return self.begin()

    def __exit__(
        self,
        exc_type: Optional[Type[BaseException]],
        exc: Optional[BaseException],
        tb: Optional[TracebackType],
    ) -> None:
        if exc_type is not None:
            self._abort_quietly()
            return None
        if self._status == ACTIVE:
            self.commit()
        elif self._abort_error is not None:
            # The server aborted us and the block swallowed the error: don't pretend it committed.
            raise self._abort_error
        return None

    def __repr__(self) -> str:
        return f"Transaction(tx_id={self.tx_id!r}, agent={self.agent!r}, status={self._status!r})"


class Isolate:
    """Client for an Isolate server.

    ``url`` defaults to ``$ISOLATE_URL`` or ``http://localhost:7070``; ``api_key`` defaults to
    ``$ISOLATE_API_KEY``. ``timeout`` is the per-request timeout in seconds. Instances are
    thread-safe; each transaction should stay on one thread.
    """

    def __init__(
        self,
        url: Optional[str] = None,
        api_key: Optional[str] = None,
        timeout: float = 30.0,
    ) -> None:
        url = url or os.environ.get("ISOLATE_URL") or DEFAULT_URL
        if api_key is None:
            api_key = os.environ.get("ISOLATE_API_KEY") or None
        self._http = HttpTransport(url, api_key, timeout)

    @property
    def url(self) -> str:
        """The server base URL."""
        return self._http.base_url

    def __repr__(self) -> str:
        return f"Isolate({self.url!r})"

    # -- transactions --------------------------------------------------------------------

    def transaction(
        self,
        agent: str,
        *,
        isolation: Optional[str] = None,
        policy: Optional[str] = None,
        expected_tokens: Optional[int] = None,
        lock_timeout_ms: Optional[int] = None,
        idle_timeout_ms: Optional[int] = None,
        retry_of: Optional[str] = None,
    ) -> Transaction:
        """Create a transaction to use with ``with``. It begins when the block is entered.

        ``isolation`` is ``"read_committed"``, ``"snapshot"`` or ``"serializable"``; ``policy`` is
        ``"optimistic"``, ``"pessimistic"`` or ``"adaptive"``. Options left as ``None`` are not
        sent, so the server defaults apply (``snapshot``, ``optimistic``).
        """
        body = _begin_body(
            agent, isolation, policy, expected_tokens, lock_timeout_ms, idle_timeout_ms, retry_of
        )
        return Transaction(self._http, body)

    def begin(self, agent: str, **options: Any) -> Transaction:
        """Begin a transaction now and return it (for use without ``with``)."""
        return self.transaction(agent, **options).begin()

    def run(
        self,
        fn: Callable[[Transaction], T],
        *,
        agent: str,
        isolation: Optional[str] = None,
        policy: Optional[str] = None,
        expected_tokens: Optional[int] = None,
        lock_timeout_ms: Optional[int] = None,
        idle_timeout_ms: Optional[int] = None,
        max_attempts: int = 8,
        backoff_base: float = 0.01,
        backoff_cap: float = 1.0,
    ) -> T:
        """Run ``fn(tx)`` in a transaction, commit, and return what ``fn`` returned.

        Retryable aborts (conflicts, wounds, lock timeouts) and ``429`` responses are retried up to
        ``max_attempts`` times with exponential backoff and full jitter, starting at
        ``backoff_base`` seconds and capped at ``backoff_cap``. Each retry sends ``retryOf`` with
        the previous attempt's ``txId``. Other errors are re-raised. If ``fn`` commits or aborts
        the transaction itself, ``run`` leaves it as is. An unfinished transaction is always
        aborted. ``fn`` may run more than once, so keep side effects in :meth:`Transaction.after_commit`.
        """
        if max_attempts < 1:
            raise ValueError("max_attempts must be >= 1")
        retry_of: Optional[str] = None
        attempt = 0
        while True:
            attempt += 1
            tx = self.transaction(
                agent,
                isolation=isolation,
                policy=policy,
                expected_tokens=expected_tokens,
                lock_timeout_ms=lock_timeout_ms,
                idle_timeout_ms=idle_timeout_ms,
                retry_of=retry_of,
            )
            try:
                tx.begin()
                value = fn(tx)
                if tx._abort_error is not None:
                    raise tx._abort_error  # fn swallowed a server abort
                if tx.status == ACTIVE:
                    tx.commit()
                return value
            except TxAborted as exc:
                if not exc.retryable or attempt >= max_attempts:
                    raise
                retry_of = tx.tx_id or retry_of
            except TooManyTransactions:
                if attempt >= max_attempts:
                    raise
            finally:
                if tx.status == ACTIVE:
                    tx._abort_quietly()
            _sleep(_backoff_delay(attempt, backoff_base, backoff_cap, _random))

    def transactional(
        self,
        agent: Optional[str] = None,
        *,
        isolation: Optional[str] = None,
        policy: Optional[str] = None,
        expected_tokens: Optional[int] = None,
        lock_timeout_ms: Optional[int] = None,
        idle_timeout_ms: Optional[int] = None,
        max_attempts: int = 8,
        backoff_base: float = 0.01,
        backoff_cap: float = 1.0,
    ) -> Callable[[Callable[..., T]], Callable[..., T]]:
        """Decorator form of :meth:`run`. The transaction is passed as the first argument.

        ``agent`` defaults to the function name::

            @iso.transactional(agent="refund-agent", isolation="serializable")
            def approve(tx, amount): ...

            approve(7000)   # tx is injected
        """

        def decorator(fn: Callable[..., T]) -> Callable[..., T]:
            name: str = agent or str(getattr(fn, "__name__", "agent"))

            @functools.wraps(fn)
            def wrapper(*args: Any, **kwargs: Any) -> T:
                return self.run(
                    lambda tx: fn(tx, *args, **kwargs),
                    agent=name,
                    isolation=isolation,
                    policy=policy,
                    expected_tokens=expected_tokens,
                    lock_timeout_ms=lock_timeout_ms,
                    idle_timeout_ms=idle_timeout_ms,
                    max_attempts=max_attempts,
                    backoff_base=backoff_base,
                    backoff_cap=backoff_cap,
                )

            return wrapper

        return decorator

    # -- outside a transaction -----------------------------------------------------------

    def get(self, key: str) -> Optional[str]:
        """Latest committed value of ``key`` (``GET /v1/kv``), or ``None`` if absent."""
        body = self._http.request("GET", "/v1/kv", query={"key": key})
        value = body.get("value")
        return None if value is None else str(value)

    def stats(self) -> Dict[str, Any]:
        """Server statistics (``GET /v1/stats``): commits, aborts by reason, tokens, latency."""
        return self._http.request("GET", "/v1/stats")

    def health(self) -> Dict[str, Any]:
        """Health check (``GET /healthz``). Raises :class:`Fenced` if the node was replaced."""
        return self._http.request("GET", "/healthz")
