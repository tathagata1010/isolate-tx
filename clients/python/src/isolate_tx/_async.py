"""Asyncio client: :class:`AsyncIsolate` and :class:`AsyncTransaction`.

Why threads instead of an async HTTP library: the package has zero runtime dependencies, and
the standard library has no async HTTP client. Each call runs the blocking :mod:`urllib` request
in a worker thread via :func:`asyncio.to_thread`, so the event loop is never blocked. Server
round trips are short next to LLM calls, so the thread hop costs little in practice.
"""

from __future__ import annotations

import asyncio
import functools
import inspect
from types import TracebackType
from typing import (
    Any,
    Awaitable,
    Callable,
    Dict,
    Iterable,
    Mapping,
    Optional,
    Type,
    TypeVar,
    Union,
)

from . import _client
from ._client import ACTIVE, CommitResult, Isolate, Transaction, _backoff_delay
from ._errors import TooManyTransactions, TxAborted

T = TypeVar("T")


class AsyncTransaction:
    """Async view of a :class:`Transaction`. Use with ``async with iso.transaction(...) as tx``.

    Commits when the block exits normally (result in :attr:`result`), aborts if it raises.
    """

    def __init__(self, tx: Transaction) -> None:
        self._tx = tx

    @property
    def sync(self) -> Transaction:
        """The underlying synchronous :class:`Transaction`."""
        return self._tx

    @property
    def tx_id(self) -> Optional[str]:
        """Server-assigned transaction id (a string), once begun."""
        return self._tx.tx_id

    @property
    def snapshot_ts(self) -> Optional[str]:
        """Snapshot timestamp (a string), once begun."""
        return self._tx.snapshot_ts

    @property
    def result(self) -> Optional[CommitResult]:
        """The :class:`CommitResult` after a successful commit, else ``None``."""
        return self._tx.result

    @property
    def status(self) -> str:
        """Client-side state: ``"NEW"``, ``"ACTIVE"``, ``"COMMITTED"`` or ``"ABORTED"``."""
        return self._tx.status

    @property
    def agent(self) -> str:
        """The agent name this transaction runs as."""
        return self._tx.agent

    @property
    def retry_of(self) -> Optional[str]:
        """The ``txId`` of the attempt this one retries, if any."""
        return self._tx.retry_of

    async def begin(self) -> "AsyncTransaction":
        """Begin on the server. Called for you by ``async with``."""
        await asyncio.to_thread(self._tx.begin)
        return self

    async def read(self, key: str) -> Optional[str]:
        """Read one key at the snapshot; ``None`` if absent."""
        return await asyncio.to_thread(self._tx.read, key)

    async def read_many(self, keys: Iterable[str]) -> Dict[str, Optional[str]]:
        """Read several keys in one round trip."""
        return await asyncio.to_thread(self._tx.read_many, list(keys))

    async def read_json(self, key: str, default: Any = None) -> Any:
        """Read a key and decode it as JSON; ``default`` if absent."""
        return await asyncio.to_thread(self._tx.read_json, key, default)

    async def write(self, key: str, value: Optional[str]) -> None:
        """Buffer a write (``None`` deletes)."""
        await asyncio.to_thread(self._tx.write, key, value)

    async def write_many(self, writes: Mapping[str, Optional[str]]) -> None:
        """Buffer several writes in one round trip."""
        await asyncio.to_thread(self._tx.write_many, dict(writes))

    async def write_json(self, key: str, obj: Any) -> None:
        """Encode ``obj`` as JSON and buffer it."""
        await asyncio.to_thread(self._tx.write_json, key, obj)

    async def delete(self, key: str) -> None:
        """Buffer a delete of ``key``."""
        await asyncio.to_thread(self._tx.delete, key)

    async def after_commit(self, name: str, payload: Any) -> None:
        """Queue an effect delivered only after commit (str payload as-is, else ``json.dumps``)."""
        await asyncio.to_thread(self._tx.after_commit, name, payload)

    async def record_tokens(self, tokens: int) -> int:
        """Add tokens spent in this attempt; returns the running total."""
        return await asyncio.to_thread(self._tx.record_tokens, tokens)

    async def commit(self) -> CommitResult:
        """Validate and commit; raises :class:`TxAborted` on conflict."""
        return await asyncio.to_thread(self._tx.commit)

    async def abort(self) -> None:
        """Throw the work away. Safe to call more than once."""
        await asyncio.to_thread(self._tx.abort)

    async def info(self) -> Dict[str, Any]:
        """Server-side status (``GET /v1/tx/{txId}``)."""
        return await asyncio.to_thread(self._tx.info)

    async def __aenter__(self) -> "AsyncTransaction":
        return await self.begin()

    async def __aexit__(
        self,
        exc_type: Optional[Type[BaseException]],
        exc: Optional[BaseException],
        tb: Optional[TracebackType],
    ) -> None:
        await asyncio.to_thread(self._tx.__exit__, exc_type, exc, tb)

    def __repr__(self) -> str:
        return f"Async{self._tx!r}"


class AsyncIsolate:
    """Asyncio client for an Isolate server. Same arguments and defaults as :class:`Isolate`.

    Implemented with :func:`asyncio.to_thread` over the synchronous client to keep zero
    runtime dependencies.
    """

    def __init__(
        self,
        url: Optional[str] = None,
        api_key: Optional[str] = None,
        timeout: float = 30.0,
    ) -> None:
        self._sync = Isolate(url, api_key=api_key, timeout=timeout)

    @property
    def sync(self) -> Isolate:
        """The underlying synchronous :class:`Isolate` client."""
        return self._sync

    @property
    def url(self) -> str:
        """The server base URL."""
        return self._sync.url

    def __repr__(self) -> str:
        return f"AsyncIsolate({self.url!r})"

    def transaction(self, agent: str, **options: Any) -> AsyncTransaction:
        """Create a transaction for ``async with``. Options as in :meth:`Isolate.transaction`."""
        return AsyncTransaction(self._sync.transaction(agent, **options))

    async def begin(self, agent: str, **options: Any) -> AsyncTransaction:
        """Begin a transaction now and return it (for use without ``async with``)."""
        return await self.transaction(agent, **options).begin()

    async def run(
        self,
        fn: Callable[[AsyncTransaction], Union[Awaitable[T], T]],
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
        """Async :meth:`Isolate.run`: ``await fn(tx)``, commit, retry retryable aborts with backoff.

        ``fn`` is usually an ``async def``; a plain function also works.
        """
        if max_attempts < 1:
            raise ValueError("max_attempts must be >= 1")
        retry_of: Optional[str] = None
        attempt = 0
        while True:
            attempt += 1
            atx = self.transaction(
                agent,
                isolation=isolation,
                policy=policy,
                expected_tokens=expected_tokens,
                lock_timeout_ms=lock_timeout_ms,
                idle_timeout_ms=idle_timeout_ms,
                retry_of=retry_of,
            )
            tx = atx.sync
            try:
                await atx.begin()
                value = fn(atx)
                if inspect.isawaitable(value):
                    value = await value
                if tx._abort_error is not None:
                    raise tx._abort_error
                if tx.status == ACTIVE:
                    await atx.commit()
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
                    await asyncio.to_thread(tx._abort_quietly)
            await asyncio.sleep(
                _backoff_delay(attempt, backoff_base, backoff_cap, _client._random)
            )

    def transactional(
        self,
        agent: Optional[str] = None,
        *,
        max_attempts: int = 8,
        **options: Any,
    ) -> Callable[[Callable[..., Awaitable[T]]], Callable[..., Awaitable[T]]]:
        """Decorator form of :meth:`run` for ``async def fn(tx, ...)``; ``tx`` is injected."""

        def decorator(fn: Callable[..., Awaitable[T]]) -> Callable[..., Awaitable[T]]:
            name: str = agent or str(getattr(fn, "__name__", "agent"))

            @functools.wraps(fn)
            async def wrapper(*args: Any, **kwargs: Any) -> T:
                return await self.run(
                    lambda tx: fn(tx, *args, **kwargs),
                    agent=name,
                    max_attempts=max_attempts,
                    **options,
                )

            return wrapper

        return decorator

    async def get(self, key: str) -> Optional[str]:
        """Latest committed value of ``key``, or ``None``."""
        return await asyncio.to_thread(self._sync.get, key)

    async def stats(self) -> Dict[str, Any]:
        """Server statistics (``GET /v1/stats``)."""
        return await asyncio.to_thread(self._sync.stats)

    async def health(self) -> Dict[str, Any]:
        """Health check (``GET /healthz``)."""
        return await asyncio.to_thread(self._sync.health)
