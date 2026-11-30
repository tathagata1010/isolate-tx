import asyncio
import unittest
from typing import List
from unittest import mock

from fake_server import FakeServer, aborted

import isolate_tx._client as client_mod
from isolate_tx import AsyncIsolate, AsyncTransaction, Isolate, TxAborted, UnknownEffect


class AsyncTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self) -> None:
        self.server = FakeServer().__enter__()
        self.state = self.server.state
        self.iso = AsyncIsolate(self.server.url)
        patcher = mock.patch.object(client_mod, "_random", lambda: 0.0)  # no real backoff waits
        patcher.start()
        self.addCleanup(patcher.stop)

    def tearDown(self) -> None:
        self.server.__exit__(None, None, None)

    async def test_async_with_commits(self) -> None:
        self.state.seed("a", "1")
        async with self.iso.transaction(agent="x", isolation="serializable") as tx:
            self.assertIsInstance(tx, AsyncTransaction)
            self.assertEqual(tx.status, "ACTIVE")
            self.assertIsInstance(tx.tx_id, str)
            self.assertIsInstance(tx.snapshot_ts, str)
            self.assertEqual(tx.agent, "x")
            self.assertEqual(await tx.read("a"), "1")
            self.assertEqual(await tx.read_many(["a", "b"]), {"a": "1", "b": None})
            await tx.write("a", "2")
            await tx.write_many({"b": "3", "c": "4"})
            await tx.delete("c")
            await tx.write_json("j", [1, 2])
            self.assertEqual(await tx.read_json("j"), [1, 2])
            await tx.after_commit("issue-refund", {"amount": 1})
            self.assertEqual(await tx.record_tokens(10), 10)
            self.assertEqual((await tx.info())["status"], "ACTIVE")
        self.assertEqual(tx.status, "COMMITTED")
        self.assertIsNotNone(tx.result)
        self.assertEqual(await self.iso.get("a"), "2")
        self.assertEqual(await self.iso.get("b"), "3")
        self.assertIsNone(await self.iso.get("c"))
        self.assertEqual((await self.iso.health())["status"], "ok")
        self.assertIn("commits", await self.iso.stats())

    async def test_async_with_aborts_on_exception(self) -> None:
        with self.assertRaises(ValueError):
            async with self.iso.transaction(agent="x") as tx:
                await tx.write("k", "v")
                raise ValueError("no")
        self.assertEqual(tx.status, "ABORTED")
        self.assertIsNone(await self.iso.get("k"))

    async def test_explicit_begin_commit_abort(self) -> None:
        tx = await self.iso.begin("x")
        await tx.write("k", "v")
        res = await tx.commit()
        self.assertEqual(res.tx_id, tx.tx_id)
        tx2 = await self.iso.begin("x")
        await tx2.abort()
        self.assertEqual(tx2.sync.status, "ABORTED")

    async def test_run_retries_with_retry_of(self) -> None:
        self.state.seed("counter", "0")
        other = Isolate(self.server.url)
        ids: List[str] = []

        async def increment(tx: AsyncTransaction) -> int:
            ids.append(tx.tx_id or "")
            n = int(await tx.read("counter") or "0")
            if len(ids) == 1:
                await asyncio.to_thread(other.run, lambda t: t.write("counter", "5"), agent="o")
            await tx.write("counter", str(n + 1))
            return n + 1

        self.assertEqual(await self.iso.run(increment, agent="inc"), 6)
        mine = [b for b in self.state.begins if b["agent"] == "inc"]
        self.assertEqual(mine[1]["retryOf"], ids[0])

    async def test_run_accepts_sync_function(self) -> None:
        self.assertEqual(await self.iso.run(lambda tx: 7, agent="x"), 7)

    async def test_run_non_retryable(self) -> None:
        self.state.inject["commit"] = [(409, aborted("x", "USER_ABORT", False))]
        with self.assertRaises(TxAborted):
            await self.iso.run(lambda tx: None, agent="x")
        self.assertEqual(len(self.state.begins), 1)

    async def test_run_gives_up(self) -> None:
        self.state.inject["commit"] = [(409, aborted("x", "WOUNDED", True))] * 2
        with self.assertRaises(TxAborted):
            await self.iso.run(lambda tx: None, agent="x", max_attempts=2)

    async def test_run_aborts_on_user_error(self) -> None:
        holder: List[AsyncTransaction] = []

        async def fn(tx: AsyncTransaction) -> None:
            holder.append(tx)
            await tx.after_commit("nope", "x")

        with self.assertRaises(UnknownEffect):
            await self.iso.run(fn, agent="x")
        self.assertEqual(holder[0].status, "ABORTED")

    async def test_transactional(self) -> None:
        self.state.seed("budget", "10000")

        @self.iso.transactional(agent="refund-agent", isolation="serializable")
        async def approve(tx: AsyncTransaction, amount: int) -> bool:
            budget = int(await tx.read("budget") or "0")
            if budget < amount:
                return False
            await tx.write("budget", str(budget - amount))
            return True

        results = await asyncio.gather(approve(7000), approve(7000))
        self.assertEqual(sorted(results), [False, True])
        self.assertEqual(await self.iso.get("budget"), "3000")


if __name__ == "__main__":
    unittest.main()
