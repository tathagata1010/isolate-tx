import threading
import time
import unittest
from typing import List
from unittest import mock

from fake_server import FakeServer, aborted

import isolate_tx._client as client_mod
from isolate_tx import Isolate, IsolateError, Transaction, TxAborted
from isolate_tx._client import _backoff_delay


class RunTest(unittest.TestCase):
    def setUp(self) -> None:
        self.server = FakeServer().__enter__()
        self.state = self.server.state
        self.iso = Isolate(self.server.url)
        self.other = Isolate(self.server.url)
        self.sleeps: List[float] = []
        patcher = mock.patch.object(client_mod, "_sleep", self.sleeps.append)
        patcher.start()
        self.addCleanup(patcher.stop)

    def tearDown(self) -> None:
        self.server.__exit__(None, None, None)

    def _bump_from_other_agent(self, key: str, value: str) -> None:
        with self.other.transaction(agent="other") as tx:
            tx.write(key, value)

    def test_returns_value_and_commits(self) -> None:
        result = self.iso.run(lambda tx: (tx.write("k", "v"), 42)[1], agent="a")
        self.assertEqual(result, 42)
        self.assertEqual(self.iso.get("k"), "v")
        self.assertEqual(self.sleeps, [])

    def test_retries_conflict_with_retry_of(self) -> None:
        self.state.seed("counter", "0")
        attempts: List[str] = []

        def increment(tx: Transaction) -> int:
            attempts.append(tx.tx_id or "")
            n = int(tx.read("counter") or "0")
            if len(attempts) == 1:
                self._bump_from_other_agent("counter", "10")
            tx.write("counter", str(n + 1))
            return n + 1

        result = self.iso.run(increment, agent="counter-agent", isolation="snapshot")
        self.assertEqual(result, 11)
        self.assertEqual(self.iso.get("counter"), "11")
        self.assertEqual(len(attempts), 2)
        mine = [b for b in self.state.begins if b["agent"] == "counter-agent"]
        self.assertNotIn("retryOf", mine[0])
        self.assertEqual(mine[1]["retryOf"], attempts[0])
        self.assertEqual(mine[1]["isolation"], "snapshot")
        self.assertEqual(len(self.sleeps), 1)

    def test_retry_of_chains_to_previous_attempt(self) -> None:
        self.state.inject["commit"] = [
            (409, aborted("x", "WRITE_WRITE_CONFLICT", True)),
            (409, aborted("y", "LOCK_TIMEOUT", True)),
        ]
        ids: List[str] = []
        self.iso.run(lambda tx: ids.append(tx.tx_id or ""), agent="a")
        self.assertEqual(len(ids), 3)
        self.assertEqual([b.get("retryOf") for b in self.state.begins], [None, ids[0], ids[1]])

    def test_backoff_grows_with_full_jitter(self) -> None:
        self.state.inject["commit"] = [(409, aborted("x", "WOUNDED", True))] * 5
        with mock.patch.object(client_mod, "_random", lambda: 1.0):
            self.iso.run(lambda tx: None, agent="a", backoff_base=0.01, backoff_cap=0.05)
        self.assertEqual(self.sleeps, [0.01, 0.02, 0.04, 0.05, 0.05])

    def test_backoff_delay_bounds(self) -> None:
        for attempt in range(1, 20):
            d = _backoff_delay(attempt, 0.01, 1.0, client_mod.random.random)
            self.assertGreaterEqual(d, 0.0)
            self.assertLessEqual(d, min(1.0, 0.01 * 2 ** (attempt - 1)))

    def test_gives_up_after_max_attempts(self) -> None:
        self.state.inject["commit"] = [(409, aborted("x", "WRITE_WRITE_CONFLICT", True))] * 3
        with self.assertRaises(TxAborted) as cm:
            self.iso.run(lambda tx: tx.write("k", "v"), agent="a", max_attempts=3)
        self.assertTrue(cm.exception.retryable)
        self.assertEqual(len(self.state.begins), 3)
        self.assertEqual(len(self.sleeps), 2)

    def test_non_retryable_abort_is_raised_immediately(self) -> None:
        self.state.inject["read"] = [(409, aborted("x", "IDLE_TIMEOUT", False))]
        with self.assertRaises(TxAborted) as cm:
            self.iso.run(lambda tx: tx.read("k"), agent="a")
        self.assertEqual(cm.exception.reason, "IDLE_TIMEOUT")
        self.assertFalse(cm.exception.retryable)
        self.assertEqual(len(self.state.begins), 1)

    def test_abort_mid_function_is_retried(self) -> None:
        self.state.inject["write"] = [(409, aborted("x", "WOUNDED", True))]
        calls: List[int] = []

        def fn(tx: Transaction) -> str:
            calls.append(1)
            tx.write("k", "v")
            return "ok"

        self.assertEqual(self.iso.run(fn, agent="a"), "ok")
        self.assertEqual(len(calls), 2)

    def test_swallowed_abort_still_retried(self) -> None:
        self.state.inject["write"] = [(409, aborted("x", "WOUNDED", True))]
        calls: List[int] = []

        def fn(tx: Transaction) -> None:
            calls.append(1)
            try:
                tx.write("k", "v")
            except TxAborted:
                pass

        self.iso.run(fn, agent="a")
        self.assertEqual(len(calls), 2)
        self.assertEqual(self.iso.get("k"), "v")

    def test_user_exception_aborts_and_propagates(self) -> None:
        txs: List[Transaction] = []

        def fn(tx: Transaction) -> None:
            txs.append(tx)
            tx.write("k", "v")
            raise KeyError("boom")

        with self.assertRaises(KeyError):
            self.iso.run(fn, agent="a")
        self.assertEqual(txs[0].status, "ABORTED")
        self.assertEqual(self.state.txs[txs[0].tx_id or ""].status, "ABORTED")
        self.assertEqual(len(self.state.begins), 1)

    def test_fn_that_commits_itself(self) -> None:
        def fn(tx: Transaction) -> str:
            tx.write("k", "v")
            tx.commit()
            return "done"

        self.assertEqual(self.iso.run(fn, agent="a"), "done")
        self.assertEqual(self.state.commits, 1)

    def test_fn_that_aborts_itself_returns_value(self) -> None:
        def fn(tx: Transaction) -> bool:
            tx.write("k", "v")
            tx.abort()
            return False

        self.assertFalse(self.iso.run(fn, agent="a"))
        self.assertIsNone(self.iso.get("k"))
        self.assertEqual(self.state.commits, 0)

    def test_429_on_begin_is_retried(self) -> None:
        self.state.inject["tx"] = [(429, {"error": "too_many_transactions", "message": "full"})]
        self.assertEqual(self.iso.run(lambda tx: 1, agent="a"), 1)
        self.assertEqual(len(self.sleeps), 1)

    def test_other_errors_not_retried(self) -> None:
        with self.assertRaises(IsolateError) as cm:
            self.iso.run(lambda tx: tx.after_commit("nope", "x"), agent="a")
        self.assertEqual(cm.exception.status, 422)
        self.assertEqual(len(self.state.begins), 1)

    def test_invalid_max_attempts(self) -> None:
        with self.assertRaises(ValueError):
            self.iso.run(lambda tx: None, agent="a", max_attempts=0)

    def test_transactional_decorator(self) -> None:
        self.state.seed("budget", "10000")

        @self.iso.transactional(agent="refund-agent", isolation="serializable", max_attempts=3)
        def approve(tx: Transaction, amount: int, *, note: str = "") -> bool:
            budget = int(tx.read("budget") or "0")
            if budget < amount:
                return False
            tx.write("budget", str(budget - amount))
            tx.after_commit("issue-refund", {"amount": amount, "note": note})
            return True

        self.assertTrue(approve(7000, note="first"))
        self.assertFalse(approve(7000))
        self.assertEqual(approve.__name__, "approve")
        self.assertEqual(self.iso.get("budget"), "3000")
        self.assertEqual(self.state.begins[0]["agent"], "refund-agent")
        self.assertEqual(self.state.begins[0]["isolation"], "serializable")
        self.assertEqual(len(self.state.delivered_effects), 1)

    def test_transactional_default_agent_is_function_name(self) -> None:
        @self.iso.transactional()
        def tidy_up(tx: Transaction) -> None:
            tx.delete("k")

        tidy_up()
        self.assertEqual(self.state.begins[0]["agent"], "tidy_up")


class RefundRaceTest(unittest.TestCase):
    """The README scenario: two agents approve $70 refunds from a $100 budget."""

    def race(self, isolation: str) -> tuple:
        with FakeServer() as server:
            iso = Isolate(server.url)
            server.state.seed("refunds/account-42", "10000")
            both_read = threading.Barrier(2)
            approved: List[bool] = []

            def approve(tx: Transaction) -> bool:
                budget = int(tx.read("refunds/account-42") or "0")
                if tx.retry_of is None:
                    both_read.wait(timeout=5)  # make both first attempts read the same balance
                time.sleep(0.01)  # simulated LLM think time
                if budget < 7000:
                    return False
                tx.write("refunds/account-42", str(budget - 7000))
                tx.after_commit("issue-refund", {"amount": 7000})
                return True

            def agent(name: str) -> None:
                approved.append(iso.run(approve, agent=name, isolation=isolation))

            threads = [threading.Thread(target=agent, args=(f"agent-{i}",)) for i in (1, 2)]
            for t in threads:
                t.start()
            for t in threads:
                t.join(10)
            return (
                approved.count(True),
                len(server.state.delivered_effects),
                iso.get("refunds/account-42"),
            )

    def test_read_committed_double_spends(self) -> None:
        self.assertEqual(self.race("read_committed"), (2, 2, "3000"))

    def test_serializable_retries_and_declines(self) -> None:
        self.assertEqual(self.race("serializable"), (1, 1, "3000"))


if __name__ == "__main__":
    unittest.main()
