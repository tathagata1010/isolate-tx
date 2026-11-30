import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer } from "node:http";
import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";

const bridge = fileURLToPath(new URL("../bin/isolate-tx.mjs", import.meta.url));

async function startMcpEndpoint(requiredKey) {
  const seen = [];
  const server = createServer((req, res) => {
    let body = "";
    req.on("data", (c) => (body += c));
    req.on("end", () => {
      seen.push({ path: req.url, auth: req.headers.authorization, body });
      if (requiredKey && req.headers.authorization !== `Bearer ${requiredKey}`) {
        res.writeHead(401).end(JSON.stringify({ error: "unauthorized" }));
        return;
      }
      const msg = JSON.parse(body);
      if (msg.id === undefined) {
        res.writeHead(202).end();
        return;
      }
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ jsonrpc: "2.0", id: msg.id, result: { echo: msg.method } }));
    });
  });
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  const url = `http://127.0.0.1:${server.address().port}`;
  return { url, seen, close: () => new Promise((r) => server.close(r)) };
}

function runBridge(lines, env) {
  return new Promise((resolve) => {
    const child = spawn(process.execPath, [bridge, "mcp"], { env: { ...process.env, ...env } });
    let out = "";
    child.stdout.on("data", (c) => (out += c));
    child.on("close", (code) => resolve({ code, replies: out.trim().split("\n").filter(Boolean).map((l) => JSON.parse(l)) }));
    child.stdin.end(lines.map((l) => JSON.stringify(l)).join("\n") + "\n");
  });
}

test("forwards requests in order, sends the API key, and stays silent for notifications", async () => {
  const mcp = await startMcpEndpoint("k-123");
  try {
    const { code, replies } = await runBridge(
      [
        { jsonrpc: "2.0", id: 1, method: "initialize" },
        { jsonrpc: "2.0", method: "notifications/initialized" },
        { jsonrpc: "2.0", id: 2, method: "tools/list" },
      ],
      { ISOLATE_URL: mcp.url, ISOLATE_API_KEY: "k-123" },
    );
    assert.equal(code, 0);
    assert.deepEqual(replies.map((r) => [r.id, r.result.echo]), [[1, "initialize"], [2, "tools/list"]]);
    assert.ok(mcp.seen.every((s) => s.path === "/mcp" && s.auth === "Bearer k-123"));
  } finally {
    await mcp.close();
  }
});

test("turns a rejected key into a JSON-RPC error for that request", async () => {
  const mcp = await startMcpEndpoint("right-key");
  try {
    const { replies } = await runBridge([{ jsonrpc: "2.0", id: 7, method: "tools/list" }], {
      ISOLATE_URL: mcp.url,
      ISOLATE_API_KEY: "wrong-key",
    });
    assert.equal(replies.length, 1);
    assert.equal(replies[0].id, 7);
    assert.match(replies[0].error.message, /ISOLATE_API_KEY/);
  } finally {
    await mcp.close();
  }
});

test("answers with an error instead of hanging when the server is down", async () => {
  const mcp = await startMcpEndpoint();
  const url = mcp.url;
  await mcp.close();
  const { code, replies } = await runBridge([{ jsonrpc: "2.0", id: "a", method: "initialize" }], { ISOLATE_URL: url });
  assert.equal(code, 0);
  assert.equal(replies[0].id, "a");
  assert.match(replies[0].error.message, /unreachable/);
});
