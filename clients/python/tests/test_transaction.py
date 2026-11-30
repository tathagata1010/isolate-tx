import json
import unittest

from fake_server import FakeServer

from isolate_tx import (
    CommitResult,
    Isolate,
    Transaction,
    TransactionNotActive,
    TxAborted,
)


class TransactionTest(unittest.TestCase):
    def setUp(self) -> None:
        self.server = FakeServer().__enter__()
        self.state = self.server.state
        self.iso = Isolate(self.server.url)

    def tearDown(self) -> None:
        self.server.__exit__(None, None, None)

    def test_context_manager_commits(self) -> None:
        self.state.seed("refunds/account-42", "10000")
        with self.iso.transaction(agent="refund-agent", isolation="serializable") as tx:
            self.assertIsInstance(tx, Transaction)
            self.assertIsInstance(tx.tx_id, str)
            self.assertIsInstance(tx.snapshot_ts, str)
            self.assertEqual(tx.status, "ACTIVE")
            self.assertEqual(tx.read("refunds/account-42"), "10000")
            tx.write("refunds/account-42", "3000")
            self.assertEqual(tx.read("refunds/account-42"), "3000")  # sees own writes
        self.assertEqual(tx.status, "COMMITTED")
        self.assertIsInstance(tx.result, CommitResult)
        assert tx.result is not None
        self.assertEqual(tx.result.tx_id, tx.tx_id)
        self.assertIsInstance(tx.result.commit_ts, str)
        self.assertFalse(tx.result.read_only)
        self.assertTrue(tx.result.complete)
        self.assertEqual(self.iso.get("refunds/account-42"), "3000")

    def test_begin_body_sends_only_given_options(self) -> None:
        with self.iso.transaction("a"):
            pass
        with self.iso.transaction(
            "b",
            isolation="serializable",
            policy="adaptive",
            expected_tokens=4000,
            lock_timeout_ms=5000,
            idle_timeout_ms=30000,
            retry_of="1a2b",
        ):
            pass
        self.assertEqual(self.state.begins[0], {"agent": "a"})
        self.assertEqual(
            self.state.begins[1],
            {
                "agent": "b",
                "isolation": "serializable",
                "policy": "adaptive",
                "expectedTokens": 4000,
                "lockTimeoutMs": 5000,
                "idleTimeoutMs": 30000,
                "retryOf": "1a2b",
            },
        )

    def test_context_manager_aborts_on_exception(self) -> None:
        with self.assertRaises(RuntimeError):
            with self.iso.transaction(agent="x") as tx:
                tx.write("k", "v")
                raise RuntimeError("model said no")
        self.assertEqual(tx.status, "ABORTED")
        self.assertIsNone(tx.result)
        self.assertIsNone(self.iso.get("k"))
        self.assertEqual(self.state.txs[tx.tx_id].status, "ABORTED")

    def test_explicit_abort_inside_block_skips_commit(self) -> None:
        with self.iso.transaction(agent="x") as tx:
            tx.write("k", "v")
            tx.abort()
            tx.abort()  # idempotent
        self.assertEqual(tx.status, "ABORTED")
        self.assertIsNone(self.iso.get("k"))

    def test_explicit_commit_inside_block(self) -> None:
        with self.iso.transaction(agent="x") as tx:
            tx.write("k", "v")
            res = tx.commit()
        self.assertIs(tx.result, res)
        self.assertEqual(self.state.commits, 1)

    def test_operations_after_finish_raise_not_active(self) -> None:
        with self.iso.transaction(agent="x") as tx:
            pass
        with self.assertRaises(TransactionNotActive):
            tx.read("k")
        tx.abort()  # no-op on a finished tx

    def test_read_many_write_many_delete(self) -> None:
        self.state.seed("a", "1")
        self.state.seed("gone", "x")
        with self.iso.transaction(agent="x") as tx:
            self.assertEqual(tx.read_many(["a", "b"]), {"a": "1", "b": None})
            self.assertEqual(tx.read_many([]), {})
            tx.write_many({"a": "2", "b": "3"})
            tx.delete("gone")
        self.assertEqual(self.iso.get("a"), "2")
        self.assertEqual(self.iso.get("b"), "3")
        self.assertIsNone(self.iso.get("gone"))

    def test_read_many_splits_large_batches(self) -> None:
        keys = [f"k{i}" for i in range(2500)]
        with self.iso.transaction(agent="x") as tx:
            values = tx.read_many(keys)
            tx.write_many({k: "v" for k in keys})
        self.assertEqual(len(values), 2500)
        reads = [p for m, p, _ in self.state.requests if p.endswith("/read")]
        writes = [p for m, p, _ in self.state.requests if p.endswith("/write")]
        self.assertEqual((len(reads), len(writes)), (3, 3))

    def test_write_rejects_non_string(self) -> None:
        with self.iso.transaction(agent="x") as tx:
            with self.assertRaises(TypeError):
                tx.write("k", 42)  # type: ignore[arg-type]

    def test_json_helpers(self) -> None:
        with self.iso.transaction(agent="x") as tx:
            self.assertIsNone(tx.read_json("cfg"))
            self.assertEqual(tx.read_json("cfg", default={}), {})
            tx.write_json("cfg", {"limit": 100, "tags": ["a", "é"]})
            self.assertEqual(tx.read_json("cfg"), {"limit": 100, "tags": ["a", "é"]})
        self.assertEqual(json.loads(self.iso.get("cfg") or ""), {"limit": 100, "tags": ["a", "é"]})

    def test_after_commit_payloads(self) -> None:
        with self.iso.transaction(agent="x") as tx:
            tx.after_commit("issue-refund", {"amount": 7000})
            tx.after_commit("issue-refund", "raw-string")
            tx.after_commit("issue-refund", 5)
        payloads = [e["payload"] for e in self.state.delivered_effects]
        self.assertEqual(payloads, ['{"amount":7000}', "raw-string", "5"])

    def test_effects_dropped_on_abort(self) -> None:
        with self.iso.transaction(agent="x") as tx:
            tx.after_commit("issue-refund", {"amount": 7000})
            tx.abort()
        self.assertEqual(self.state.delivered_effects, [])

    def test_record_tokens_and_info(self) -> None:
        with self.iso.transaction(agent="refund-agent") as tx:
            self.assertEqual(tx.record_tokens(1850), 1850)
            self.assertEqual(tx.record_tokens(150), 2000)
            info = tx.info()
            self.assertEqual(info["status"], "ACTIVE")
            self.assertEqual(info["agent"], "refund-agent")
            self.assertEqual(info["tokens"], "2000")

    def test_read_only_commit(self) -> None:
        with self.iso.transaction(agent="x") as tx:
            tx.read("k")
        assert tx.result is not None
        self.assertTrue(tx.result.read_only)

    def test_commit_conflict_raises_from_exit(self) -> None:
        self.state.seed("k", "1")
        with self.assertRaises(TxAborted) as cm:
            with self.iso.transaction(agent="x") as tx:
                tx.read("k")
                self.state.seed("k", "2")  # someone else commits
                tx.write("k", "3")
        self.assertEqual(cm.exception.reason, "WRITE_WRITE_CONFLICT")
        self.assertTrue(cm.exception.retryable)
        self.assertEqual(cm.exception.tx_id, tx.tx_id)
        self.assertEqual(tx.status, "ABORTED")

    def test_swallowed_abort_is_not_reported_as_commit(self) -> None:
        self.state.inject["write"] = [
            (409, {"error": "aborted", "reason": "WOUNDED", "retryable": True, "message": "w"})
        ]
        with self.assertRaises(TxAborted):
            with self.iso.transaction(agent="x") as tx:
                try:
                    tx.write("k", "v")
                except TxAborted:
                    pass
        self.assertIsNone(tx.result)

    def test_transaction_without_with(self) -> None:
        tx = self.iso.begin("x")
        self.assertEqual(tx.status, "ACTIVE")
        tx.write("k", "v")
        tx.commit()
        self.assertEqual(self.iso.get("k"), "v")
        self.assertIn("COMMITTED", repr(tx))

    def test_lazy_begin_on_first_operation(self) -> None:
        tx = self.iso.transaction("x")
        self.assertEqual(tx.status, "NEW")
        tx.write("k", "v")
        self.assertEqual(tx.status, "ACTIVE")
        tx.abort()

    def test_abort_before_begin_sends_nothing(self) -> None:
        tx = self.iso.transaction("x")
        tx.abort()
        self.assertEqual(tx.status, "ABORTED")
        self.assertEqual(self.state.begins, [])

    def test_agent_required(self) -> None:
        with self.assertRaises(ValueError):
            self.iso.transaction("")

    def test_commit_result_complete(self) -> None:
        self.assertFalse(CommitResult("1", "2", False, True, 0).complete)
        self.assertFalse(CommitResult("1", "2", False, False, 3).complete)
        self.assertTrue(CommitResult("1", "2", True, False, 0).complete)


class OutsideTransactionTest(unittest.TestCase):
    def test_get_stats_health(self) -> None:
        with FakeServer() as server:
            iso = Isolate(server.url)
            server.state.seed("k", "v")
            self.assertEqual(iso.get("k"), "v")
            self.assertIsNone(iso.get("missing"))
            self.assertEqual(iso.health()["status"], "ok")
            self.assertIn("commits", iso.stats())
            # keys with special characters are URL-encoded
            server.state.seed("tenant 7/refunds&x=1", "ok")
            self.assertEqual(iso.get("tenant 7/refunds&x=1"), "ok")


if __name__ == "__main__":
    unittest.main()
