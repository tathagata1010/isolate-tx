// The CommonJS build loads with require() and works end to end.
const { test } = require("node:test");
const assert = require("node:assert/strict");
const { Isolate, TxAbortedError, IsolateError, isolateTool } = require("isolate-tx");

test("CommonJS build: require('isolate-tx') runs a transaction", async () => {
  const { startFakeServer } = await import("./fake-server.mjs");
  const fake = await startFakeServer();
  try {
    const iso = new Isolate({ url: fake.url });
    const value = await iso.run({ agent: "cjs" }, async (tx) => {
      await tx.write("k", "cjs");
      return tx.read("k");
    });
    assert.equal(value, "cjs");
    assert.equal(await iso.get("k"), "cjs");
    assert.ok(new TxAbortedError("x", { reason: "WOUNDED", retryable: true }) instanceof IsolateError);
    assert.equal(typeof isolateTool, "function");
  } finally {
    await fake.close();
  }
});
