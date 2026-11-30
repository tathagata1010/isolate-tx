"""Python client for Isolate, a transaction server for concurrent AI agents.

Quick example::

    from isolate_tx import Isolate

    iso = Isolate()  # $ISOLATE_URL or http://localhost:7070

    def approve(tx):
        budget = int(tx.read("refunds/account-42") or "0")
        if budget < 7000:
            return False
        tx.write("refunds/account-42", str(budget - 7000))
        tx.after_commit("issue-refund", {"amount": 7000})
        return True

    approved = iso.run(approve, agent="refund-agent", isolation="serializable")
"""

from ._async import AsyncIsolate, AsyncTransaction
from ._client import CommitResult, Isolate, Transaction
from ._errors import (
    Fenced,
    InDoubt,
    InvalidRequest,
    IsolateConnectionError,
    IsolateError,
    TooManyTransactions,
    TransactionNotActive,
    TransactionNotFound,
    TxAborted,
    Unauthorized,
    UnknownEffect,
)
from ._version import __version__

__all__ = [
    "Isolate",
    "AsyncIsolate",
    "Transaction",
    "AsyncTransaction",
    "CommitResult",
    "IsolateError",
    "TxAborted",
    "TransactionNotActive",
    "TransactionNotFound",
    "InvalidRequest",
    "Unauthorized",
    "UnknownEffect",
    "TooManyTransactions",
    "InDoubt",
    "Fenced",
    "IsolateConnectionError",
    "__version__",
]
