"""Two agents race to approve a $70 refund from the same $100 budget.

Runs the race twice against a live Isolate server: once with ``read_committed`` (no conflict
checks, so both refunds go through) and once with ``serializable`` (the second agent retries,
sees $30 left, and declines).

    docker run -p 127.0.0.1:7070:7070 -e ISOLATE_EFFECTS="issue-refund=https://example.invalid/refund" \\
        ghcr.io/tathagata1010/isolate
    python examples/refund_race.py            # or: --url http://host:7070

The ``issue-refund`` effect must be configured on the server; it is only sent after commit.
"""

from __future__ import annotations

import argparse
import os
import sys
import threading
import time
import uuid
from typing import List

try:
    import isolate_tx  # noqa: F401
except ImportError:  # running from a source checkout without `pip install isolate-tx`
    sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "src"))

from isolate_tx import (  # noqa: E402
    Isolate,
    IsolateConnectionError,
    IsolateError,
    Transaction,
    UnknownEffect,
)

BUDGET_CENTS = 10_000
REFUND_CENTS = 7_000
THINK_SECONDS = 0.5  # simulated LLM latency


def dollars(cents: int) -> str:
    return f"${cents / 100:,.2f}"


def race(iso: Isolate, isolation: str) -> None:
    key = f"demo/{uuid.uuid4().hex[:8]}/refund-budget"
    with iso.transaction(agent="setup") as tx:
        tx.write(key, str(BUDGET_CENTS))

    approved: List[str] = []
    attempts: List[str] = []
    errors: List[BaseException] = []
    lock = threading.Lock()

    def approve(tx: Transaction) -> bool:
        with lock:
            attempts.append(tx.agent)
        available = int(tx.read(key) or "0")
        time.sleep(THINK_SECONDS)  # the "agent" thinks about the refund
        if available < REFUND_CENTS:
            return False
        tx.write(key, str(available - REFUND_CENTS))
        tx.after_commit("issue-refund", {"account": key, "amount": REFUND_CENTS})
        return True

    def agent(name: str) -> None:
        try:
            if iso.run(approve, agent=name, isolation=isolation):
                with lock:
                    approved.append(name)
        except BaseException as exc:  # report it after the threads finish
            errors.append(exc)

    threads = [threading.Thread(target=agent, args=(f"support-agent-{i}",)) for i in (1, 2)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    if errors:
        raise errors[0]

    refunded = REFUND_CENTS * len(approved)
    balance = int(iso.get(key) or "0")
    ok = refunded <= BUDGET_CENTS
    retries = len(attempts) - len(threads)
    print(
        f"{isolation.upper():<15} {dollars(refunded)} refunded from a {dollars(BUDGET_CENTS)} budget; "
        f"recorded balance {dollars(balance)}"
    )
    print(
        f"{'':<15} refunds issued: {len(approved)}; retries: {retries}; "
        f"invariant: {'PRESERVED' if ok else 'VIOLATED'}"
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--url", default=None, help="server URL (default: $ISOLATE_URL or http://localhost:7070)")
    args = parser.parse_args()
    iso = Isolate(args.url)
    try:
        iso.health()
    except IsolateConnectionError:
        print(f"Could not reach an Isolate server at {iso.url}.")
        print("Start one with:  docker run -p 127.0.0.1:7070:7070 ghcr.io/tathagata1010/isolate")
        print("or point this script at yours with --url or ISOLATE_URL.")
        return 1
    try:
        race(iso, "read_committed")
        race(iso, "serializable")
    except UnknownEffect:
        print("The server has no 'issue-refund' effect configured. Start it with, for example:")
        print('  docker run -p 127.0.0.1:7070:7070 -e ISOLATE_EFFECTS="issue-refund=https://example.invalid/refund" \\')
        print("      ghcr.io/tathagata1010/isolate")
        return 1
    except IsolateError as exc:
        print(f"Isolate returned an error: {exc}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
