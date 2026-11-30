#!/usr/bin/env node
// Stdio MCP bridge: `npx -y isolate-tx mcp` forwards each JSON-RPC line to a shared Isolate server's /mcp.
import { createInterface } from "node:readline";

const USAGE = `usage: isolate-tx mcp [--url URL]

Bridges an MCP client that speaks stdio (Claude Desktop, Cursor, ...) to a running Isolate server.
  --url URL           server URL (default: $ISOLATE_URL or http://localhost:7070)
  ISOLATE_API_KEY     sent as "Authorization: Bearer <key>" when the server requires one
`;

const args = process.argv.slice(2);
if (args[0] !== "mcp" || args.includes("-h") || args.includes("--help")) {
  process.stderr.write(USAGE);
  process.exit(args[0] === "mcp" ? 0 : 2);
}

let base = process.env.ISOLATE_URL || "http://localhost:7070";
for (let i = 1; i < args.length; i++) {
  if (args[i] === "--url" && i + 1 < args.length) base = args[++i];
  else if (args[i].startsWith("--url=")) base = args[i].slice("--url=".length);
}
const endpoint = new URL("/mcp", base).toString();
const apiKey = process.env.ISOLATE_API_KEY;
process.stderr.write(`isolate mcp: forwarding stdio to ${endpoint}\n`);

const send = (line) => process.stdout.write(line.endsWith("\n") ? line : line + "\n");

function errorFor(message, text) {
  let id;
  try {
    id = JSON.parse(message).id;
  } catch {
    return; // unparseable input: nothing to answer
  }
  if (id === undefined || id === null) return; // notifications get no reply
  send(JSON.stringify({ jsonrpc: "2.0", id, error: { code: -32603, message: text } }));
}

async function forward(message) {
  const headers = { "Content-Type": "application/json", Accept: "application/json, text/event-stream" };
  if (apiKey) headers.Authorization = `Bearer ${apiKey}`;
  let response;
  try {
    // long timeout: a lock wait under the pessimistic policy can take minutes
    response = await fetch(endpoint, { method: "POST", headers, body: message, signal: AbortSignal.timeout(600_000) });
  } catch (err) {
    process.stderr.write(`isolate mcp: cannot reach ${endpoint}: ${err.message}\n`);
    return errorFor(message, `Isolate server unreachable at ${endpoint}. Start one with: docker run -p 127.0.0.1:7070:7070 ghcr.io/tathagata1010/isolate`);
  }
  const body = await response.text();
  if (response.status === 202 || body.trim() === "") return;
  if (response.status === 401) {
    return errorFor(message, "Isolate rejected the API key: set ISOLATE_API_KEY to the server's key");
  }
  send(body.trim());
}

// one request at a time keeps replies in the order the client sent them
let queue = Promise.resolve();
const rl = createInterface({ input: process.stdin, crlfDelay: Infinity });
rl.on("line", (line) => {
  if (line.trim() === "") return;
  queue = queue.then(() => forward(line));
});
rl.on("close", () => {
  queue.then(() => process.exit(0));
});
