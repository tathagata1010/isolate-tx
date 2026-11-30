import { test, describe, beforeEach, afterEach } from "node:test";
import assert from "node:assert/strict";
import {
  Isolate,
  Transaction,
  IsolateError,
  TxAbortedError,
  TransactionNotFoundError,
  UnauthorizedError,
  FencedError,
  isolateTool,
  backoffDelay,
} from "../dist/esm/index.js";
import { startFakeServer } from "./fake-server.mjs";

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const supportsAwaitUsing = (() => {
  try {
    new Function("return (async () => { await using x = null; })");
    return true;
  } catch {
    return false;
  }
})();

let fake;
let iso;
beforeEach(async () => {
  fake = await startFakeServer();
  iso = new Isolate({ url: fake.url });
});
afterEach(async () => {
  await fake.close();
});

describe("transactions", () => {
  test("begin, write, read own writes, commit; ids and timestamps are strings", async () => {
    const tx = await iso.begin({ agent: "a" });
    assert.ok(tx instanceof Transaction);
    assert.equal(typeof tx.txId, "string");
    assert.equal(typeof tx.snapshotTs, "string");
    assert.equal(tx.state, "active");

    await tx.write("k", "v");
    assert.equal(await tx.read("k"), "v");
    assert.equal(await iso.get("k"), null, "writes stay private until commit");

    const result = await tx.commit();
    assert.equal(result.txId, tx.txId);
    assert.equal(typeof result.commitTs, "string");
    assert.equal(result.readOnly, false);
    assert.equal(result.complete, true);
    assert.equal(tx.state, "committed");
    assert.equal(tx.finished, true);
    assert.equal(await iso.get("k"), "v");
  });

  test("begin sends only the options that are set", async () => {
    const tx = await iso.begin({ agent: "a", isolation: "serializable", policy: "adaptive", expectedTokens: 4000, lockTimeoutMs: undefined });
    await tx.abort();
    assert.deepEqual(fake.state.begins[0], { agent: "a", isolation: "serializable", policy: "adaptive", expectedTokens: 4000 });
  });

  test("CommitResult.complete is false while apply or effects are pending", async () => {
    const tx = await iso.begin({ agent: "a" });
    fake.inject({ path: `/v1/tx/${tx.txId}/commit`, status: 200, body: { txId: tx.txId, commitTs: "9", readOnly: false, applyPending: false, pendingEffects: 2 } });
    const r = await tx.commit();
    assert.equal(r.pendingEffects, 2);
    assert.equal(r.complete, false);
  });

  test("readMany, missing keys, delete, writeMany", async () => {
    fake.set("a", "1");
    const tx = await iso.begin({ agent: "a" });
    assert.deepEqual(await tx.readMany(["a", "b"]), { a: "1", b: null });
    assert.deepEqual(await tx.readMany([]), {});
    assert.equal(await tx.read("nope"), null);
    await tx.writeMany({ b: "2", c: "3" });
    await tx.delete("a");
    await tx.commit();
    assert.equal(await iso.get("a"), null);
    assert.equal(await iso.get("b"), "2");
    assert.equal(await iso.get("c"), "3");
  });

  test("readJson / writeJson round-trip", async () => {
    await iso.run({ agent: "a" }, (tx) => tx.writeJson("obj", { cents: 7000, tags: ["x"] }));
    assert.equal(fake.get("obj"), '{"cents":7000,"tags":["x"]}');
    const obj = await iso.run({ agent: "a" }, (tx) => tx.readJson("obj"));
    assert.deepEqual(obj, { cents: 7000, tags: ["x"] });
    assert.equal(await iso.run({ agent: "a" }, (tx) => tx.readJson("missing")), null);
    await assert.rejects(iso.run({ agent: "a" }, (tx) => tx.writeJson("bad", undefined)), TypeError);
  });

  test("snapshot reads ignore commits made after begin", async () => {
    fake.set("k", "old");
    const tx = await iso.begin({ agent: "a" });
    fake.set("k", "new");
    assert.equal(await tx.read("k"), "old");
    await tx.abort();
  });

  test("afterCommit sends strings as-is and objects as JSON; delivered only on commit", async () => {
    await iso.run({ agent: "a" }, async (tx) => {
      await tx.afterCommit("issue-refund", "raw");
      await tx.afterCommit("issue-refund", { amount: 7000 });
    });
    assert.deepEqual(fake.state.delivered.map((e) => e.payload), ["raw", '{"amount":7000}']);

    const tx = await iso.begin({ agent: "a" });
    await tx.afterCommit("issue-refund", { amount: 1 });
    await tx.abort();
    assert.equal(fake.state.delivered.length, 2, "aborted tx sends nothing");
  });

  test("recordTokens returns the running total as a string; status() reports it", async () => {
    const tx = await iso.begin({ agent: "a" });
    assert.equal(await tx.recordTokens(1850), "1850");
    assert.equal(await tx.recordTokens(150), "2000");
    const s = await tx.status();
    assert.equal(s.status, "ACTIVE");
    assert.equal(s.tokens, "2000");
    assert.equal(s.agent, "a");
    await tx.abort();
  });

  test("abort is idempotent and a no-op after commit", async () => {
    const tx = await iso.begin({ agent: "a" });
    await tx.abort();
    await tx.abort();
    assert.equal(tx.state, "aborted");
    assert.equal(fake.state.txs.get(tx.txId).status, "ABORTED");

    const tx2 = await iso.begin({ agent: "a" });
    await tx2.commit();
    const before = fake.state.requests.length;
    await tx2.abort();
    assert.equal(fake.state.requests.length, before, "no request after commit");
  });

  test("Symbol.asyncDispose aborts an uncommitted transaction and leaves a committed one alone", async () => {
    assert.equal(typeof Symbol.asyncDispose, "symbol");
    const tx = await iso.begin({ agent: "a" });
    await tx.write("k", "v");
    await tx[Symbol.asyncDispose]();
    assert.equal(fake.state.txs.get(tx.txId).status, "ABORTED");

    const tx2 = await iso.begin({ agent: "a" });
    await tx2.commit();
    await tx2[Symbol.asyncDispose]();
    assert.equal(fake.state.txs.get(tx2.txId).status, "COMMITTED");
  });

  // Skip via options: a runtime t.skip() leaves afterEach unrun on Node 20/22, so the fake server leaks.
  test("await using syntax works where the runtime supports it", { skip: !supportsAwaitUsing && "runtime does not support `await using`" }, async () => {
    const fn = new Function("iso", "return (async () => { await using tx = await iso.begin({ agent: 'u' }); await tx.write('u', '1'); return tx.txId; })();");
    const txId = await fn(iso);
    assert.equal(fake.state.txs.get(txId).status, "ABORTED");
  });
});

describe("run()", () => {
  test("commits after the callback and returns its value", async () => {
    fake.set("budget", "10000");
    const out = await iso.run({ agent: "refund-agent", isolation: "serializable" }, async (tx) => {
      const b = Number(await tx.read("budget"));
      await tx.write("budget", String(b - 7000));
      return { approved: true };
    });
    assert.deepEqual(out, { approved: true });
    assert.equal(fake.get("budget"), "3000");
    assert.equal(fake.state.commits, 1);
  });

  test("retries a write-write conflict with retryOf = previous txId", async () => {
    fake.set("counter", "0");
    const seen = [];
    const out = await iso.run({ agent: "a", isolation: "snapshot" }, async (tx) => {
      seen.push(tx.txId);
      const n = Number(await tx.read("counter"));
      if (seen.length === 1) fake.set("counter", "100"); // another agent commits meanwhile
      await tx.write("counter", String(n + 1));
      return n + 1;
    });
    assert.equal(seen.length, 2);
    assert.equal(out, 101);
    assert.equal(fake.get("counter"), "101");
    assert.equal(fake.state.begins[0].retryOf, undefined);
    assert.equal(fake.state.begins[1].retryOf, seen[0]);
    assert.equal(fake.state.aborts.WRITE_WRITE_CONFLICT, 1);
  });

  test("retries chain retryOf through several attempts", async () => {
    const seen = [];
    await iso.run({ agent: "a" }, async (tx) => {
      seen.push(tx.txId);
      await tx.read("k");
      if (seen.length < 3) fake.set("k", String(seen.length));
      await tx.write("k", "mine");
    });
    assert.equal(seen.length, 3);
    assert.deepEqual(fake.state.begins.map((b) => b.retryOf), [undefined, seen[0], seen[1]]);
  });

  test("gives up after maxAttempts and rethrows the TxAbortedError", async () => {
    let attempts = 0;
    const err = await iso
      .run({ agent: "a", maxAttempts: 3 }, async (tx) => {
        attempts++;
        await tx.read("k");
        fake.set("k", String(attempts));
        await tx.write("k", "x");
      })
      .catch((e) => e);
    assert.equal(attempts, 3);
    assert.ok(err instanceof TxAbortedError);
    assert.ok(err instanceof IsolateError);
    assert.equal(err.status, 409);
    assert.equal(err.code, "aborted");
    assert.equal(err.reason, "WRITE_WRITE_CONFLICT");
    assert.equal(err.retryable, true);
    assert.equal(typeof err.txId, "string");
  });

  test("serializable catches read-write conflicts (write skew)", async () => {
    fake.set("alice", "on");
    fake.set("bob", "on");
    let attempts = 0;
    await iso.run({ agent: "a", isolation: "serializable" }, async (tx) => {
      attempts++;
      const bob = await tx.read("bob");
      if (attempts === 1) fake.set("bob", "off");
      if (bob === "on") await tx.write("alice", "off");
    });
    assert.equal(attempts, 2);
    assert.equal(fake.get("alice"), "on", "second attempt saw bob off and kept alice on call");
  });

  test("aborts on throw, rethrows the same error, and does not retry", async () => {
    let txId;
    let attempts = 0;
    const boom = new Error("model said no");
    await assert.rejects(
      iso.run({ agent: "a" }, async (tx) => {
        attempts++;
        txId = tx.txId;
        await tx.write("k", "v");
        throw boom;
      }),
      (e) => e === boom,
    );
    assert.equal(attempts, 1);
    assert.equal(fake.state.txs.get(txId).status, "ABORTED");
    assert.equal(fake.get("k"), null);
  });

  test("does not retry a non-retryable abort", async () => {
    let attempts = 0;
    const err = await iso
      .run({ agent: "a" }, async (tx) => {
        attempts++;
        fake.inject({ path: `/v1/tx/${tx.txId}/read`, status: 409, markAborted: true, body: { error: "aborted", reason: "IDLE_TIMEOUT", retryable: false, message: "idle" } });
        await tx.read("k");
      })
      .catch((e) => e);
    assert.equal(attempts, 1);
    assert.ok(err instanceof TxAbortedError);
    assert.equal(err.reason, "IDLE_TIMEOUT");
    assert.equal(err.retryable, false);
    const abortCalls = fake.state.requests.filter((r) => r.path.endsWith("/abort"));
    assert.equal(abortCalls.length, 0, "client knows the server already aborted it");
  });

  test("retries a retryable abort raised during a read (e.g. WOUNDED)", async () => {
    let attempts = 0;
    const out = await iso.run({ agent: "a", policy: "pessimistic" }, async (tx) => {
      attempts++;
      if (attempts === 1) {
        fake.inject({ path: `/v1/tx/${tx.txId}/read`, status: 409, markAborted: true, body: { error: "aborted", reason: "WOUNDED", retryable: true, message: "wounded" } });
      }
      return tx.read("k");
    });
    assert.equal(attempts, 2);
    assert.equal(out, null);
    assert.equal(fake.state.begins[1].retryOf, [...fake.state.txs.keys()][0]);
  });

  test("infers retryable from reason when the field is missing", async () => {
    const tx = await iso.begin({ agent: "a" });
    fake.inject({ path: `/v1/tx/${tx.txId}/commit`, status: 409, body: { error: "aborted", reason: "LOCK_TIMEOUT", message: "x" } });
    const err = await tx.commit().catch((e) => e);
    assert.equal(err.retryable, true);
    assert.equal(err.txId, tx.txId);
    assert.equal(tx.state, "aborted");
  });

  test("leaves a transaction the callback committed or aborted itself", async () => {
    await iso.run({ agent: "a" }, async (tx) => {
      await tx.write("k", "1");
      await tx.commit();
    });
    assert.equal(fake.state.commits, 1);
    await iso.run({ agent: "a" }, async (tx) => {
      await tx.write("k", "2");
      await tx.abort();
    });
    assert.equal(fake.get("k"), "1");
    assert.equal(fake.state.commits, 1);
  });

  test("passes an initial retryOf through", async () => {
    await iso.run({ agent: "a", retryOf: "abc" }, () => 1);
    assert.equal(fake.state.begins[0].retryOf, "abc");
    assert.equal(fake.state.begins[0].maxAttempts, undefined, "maxAttempts is client-only");
  });

  test("rejects an invalid maxAttempts", async () => {
    await assert.rejects(iso.run({ agent: "a", maxAttempts: 0 }, () => 1), RangeError);
  });

  test("two agents racing for one $100 budget: serializable refunds once, read_committed twice", async () => {
    async function race(isolation) {
      fake.set("refunds/account-42", "10000");
      fake.state.delivered.length = 0;
      const agent = (name) =>
        iso.run({ agent: name, isolation }, async (tx) => {
          const budget = Number(await tx.read("refunds/account-42"));
          await sleep(30); // the LLM thinks
          if (budget < 7000) return "declined";
          await tx.write("refunds/account-42", String(budget - 7000));
          await tx.afterCommit("issue-refund", { amount: 7000, agent: name });
          return "approved";
        });
      const outcomes = await Promise.all([agent("agent-1"), agent("agent-2")]);
      return { outcomes: outcomes.sort(), refunds: fake.state.delivered.length, balance: fake.get("refunds/account-42") };
    }

    const rc = await race("read_committed");
    assert.deepEqual(rc, { outcomes: ["approved", "approved"], refunds: 2, balance: "3000" });

    const ser = await race("serializable");
    assert.deepEqual(ser, { outcomes: ["approved", "declined"], refunds: 1, balance: "3000" });
    assert.ok(fake.state.begins.some((b) => b.retryOf), "the loser retried with retryOf");
  });
});

describe("errors", () => {
  test("401 maps to UnauthorizedError; the right key works", async () => {
    const secured = await startFakeServer({ apiKey: "s3cret" });
    try {
      const bad = new Isolate({ url: secured.url, apiKey: "wrong" });
      const err = await bad.begin({ agent: "a" }).catch((e) => e);
      assert.ok(err instanceof UnauthorizedError);
      assert.equal(err.status, 401);
      assert.equal(err.code, "unauthorized");
      assert.equal(err.message, "missing or wrong API key");

      const good = new Isolate({ url: secured.url, apiKey: "s3cret" });
      await good.run({ agent: "a" }, (tx) => tx.write("k", "v"));
      assert.equal(await good.get("k"), "v");
      assert.equal(secured.state.requests.at(-1).headers.authorization, "Bearer s3cret");
      // health stays open without a key
      assert.equal((await bad.health()).status, "ok");
    } finally {
      await secured.close();
    }
  });

  test("404 tx_not_found maps to TransactionNotFoundError", async () => {
    const tx = new Transaction(iso, "dead", "1");
    const err = await tx.read("k").catch((e) => e);
    assert.ok(err instanceof TransactionNotFoundError);
    assert.equal(err.status, 404);
    assert.equal(err.code, "tx_not_found");
    assert.equal(tx.state, "aborted");
    await tx.abort(); // no throw
  });

  test("409 not_active after commit is an IsolateError with code not_active", async () => {
    const tx = await iso.begin({ agent: "a" });
    await tx.commit();
    const err = await tx.write("k", "v").catch((e) => e);
    assert.ok(err instanceof IsolateError);
    assert.ok(!(err instanceof TxAbortedError));
    assert.equal(err.status, 409);
    assert.equal(err.code, "not_active");
  });

  test("422 unknown_effect is an IsolateError and run() aborts without retrying", async () => {
    let attempts = 0;
    const err = await iso
      .run({ agent: "a" }, async (tx) => {
        attempts++;
        await tx.afterCommit("launch-missiles", {});
      })
      .catch((e) => e);
    assert.equal(attempts, 1);
    assert.ok(err instanceof IsolateError);
    assert.equal(err.status, 422);
    assert.equal(err.code, "unknown_effect");
    assert.equal(err.body.error, "unknown_effect");
  });

  test("503 fenced maps to FencedError", async () => {
    fake.state.fenced = true;
    const err = await iso.health().catch((e) => e);
    assert.ok(err instanceof FencedError);
    assert.equal(err.status, 503);
    assert.equal(err.code, "fenced");
  });

  test("400 and 429 keep the server's code", async () => {
    const err = await iso.begin({ agent: "" }).catch((e) => e);
    assert.equal(err.code, "invalid_request");
    assert.equal(err.status, 400);
    fake.inject({ path: "/v1/tx", status: 429, body: { error: "too_many_transactions", message: "limit" } });
    const err2 = await iso.begin({ agent: "a" }).catch((e) => e);
    assert.equal(err2.code, "too_many_transactions");
  });

  test("non-JSON error body still yields an IsolateError", async () => {
    fake.inject({ path: "/v1/stats", status: 502, raw: "Bad Gateway" });
    const err = await iso.stats().catch((e) => e);
    assert.ok(err instanceof IsolateError);
    assert.equal(err.status, 502);
    assert.equal(err.code, "internal_error");
    assert.equal(err.message, "Bad Gateway");
  });

  test("timeout and network errors have status 0", async () => {
    const slow = new Isolate({ url: fake.url, timeoutMs: 50 });
    fake.inject({ path: "/v1/stats", delayMs: 300 });
    const err = await slow.stats().catch((e) => e);
    assert.ok(err instanceof IsolateError);
    assert.equal(err.code, "timeout");
    assert.equal(err.status, 0);

    const down = new Isolate({ url: "http://127.0.0.1:1" });
    const err2 = await down.health().catch((e) => e);
    assert.equal(err2.code, "network_error");
    assert.equal(err2.status, 0);
  });
});

describe("client", () => {
  test("get, stats, health", async () => {
    fake.set("k", "v");
    assert.equal(await iso.get("k"), "v");
    assert.equal(await iso.get("missing"), null);
    assert.deepEqual(await iso.health(), { status: "ok", epoch: "3", nodeId: "fake-node" });
    const stats = await iso.stats();
    assert.equal(typeof stats, "object");
    assert.equal(stats.commits, "0");
  });

  test("get() encodes keys with slashes and spaces", async () => {
    fake.set("tenant 7/refunds/a&b", "x");
    assert.equal(await iso.get("tenant 7/refunds/a&b"), "x");
  });

  test("url defaults: ISOLATE_URL env, trailing slash stripped", () => {
    const prev = process.env.ISOLATE_URL;
    try {
      process.env.ISOLATE_URL = "http://env-host:1234/";
      assert.equal(new Isolate().url, "http://env-host:1234");
      delete process.env.ISOLATE_URL;
      assert.equal(new Isolate().url, "http://localhost:7070");
      assert.equal(new Isolate({ url: "http://x:1//" }).url, "http://x:1");
    } finally {
      if (prev === undefined) delete process.env.ISOLATE_URL;
      else process.env.ISOLATE_URL = prev;
    }
  });

  test("custom fetch is used", async () => {
    const calls = [];
    const myFetch = (input, init) => {
      calls.push([input, init.method]);
      return fetch(input, init);
    };
    const custom = new Isolate({ url: fake.url, fetch: myFetch });
    await custom.health();
    assert.deepEqual(calls, [[`${fake.url}/healthz`, "GET"]]);
  });

  test("backoffDelay: full jitter, 10ms base, doubling, 1s cap", () => {
    assert.equal(backoffDelay(1, () => 0), 0);
    assert.equal(backoffDelay(1, () => 0.999999), 9);
    assert.equal(backoffDelay(2, () => 0.5), 10);
    assert.equal(backoffDelay(4, () => 0.5), 40);
    assert.equal(backoffDelay(30, () => 0.999999), 999);
    for (let i = 1; i < 20; i++) {
      const d = backoffDelay(i);
      assert.ok(d >= 0 && d < 1000);
    }
  });
});

describe("isolateTool", () => {
  test("runs the tool body in a transaction, passing args, with retries", async () => {
    fake.set("refunds/account-42", "10000");
    let calls = 0;
    const approveRefund = isolateTool(
      iso,
      { agent: "refund-agent", isolation: "serializable" },
      async (tx, { account, cents }) => {
        calls++;
        const key = `refunds/${account}`;
        const budget = Number(await tx.read(key));
        if (calls === 1) fake.set(key, "5000"); // someone else spends first
        if (budget < cents) return { approved: false, budget };
        await tx.write(key, String(budget - cents));
        await tx.afterCommit("issue-refund", { account, cents });
        return { approved: true, remaining: budget - cents };
      },
    );
    assert.equal(typeof approveRefund, "function");
    const out = await approveRefund({ account: "account-42", cents: 7000 });
    assert.equal(calls, 2);
    assert.deepEqual(out, { approved: false, budget: 5000 });
    assert.equal(fake.state.delivered.length, 0);
  });

  test("propagates errors from the tool body and aborts", async () => {
    const tool = isolateTool(iso, { agent: "t" }, async (tx) => {
      await tx.write("k", "v");
      throw new Error("nope");
    });
    await assert.rejects(tool({}), /nope/);
    assert.equal(fake.get("k"), null);
    assert.equal([...fake.state.txs.values()][0].status, "ABORTED");
  });
});
