# isolate-tx

TypeScript/JavaScript client for [Isolate](https://github.com/tathagata1010/isolate-tx),
a transaction server for AI agents that share data.

When two agents read the same record, think for a few seconds, and then both write, one of them
silently overwrites the other. Isolate gives each agent a transaction: reads come from a consistent
snapshot, writes stay private until commit, and a conflicting commit is rejected so the agent can
redo its step on fresh data. Irreversible actions (refunds, emails) are queued and sent only after
commit.

- Zero runtime dependencies. Uses the global `fetch`.
- ESM and CommonJS builds with type declarations.
- Works on Node.js 18+, Bun, Deno, Cloudflare Workers and Vercel Edge.

## Quickstart

```bash
docker run -p 127.0.0.1:7070:7070 ghcr.io/tathagata1010/isolate
npm i isolate-tx
```

```ts
import { Isolate } from "isolate-tx";

const iso = new Isolate(); // http://localhost:7070, or ISOLATE_URL

await iso.run({ agent: "hello" }, async (tx) => {
  await tx.write("greeting", "hi");
});

console.log(await iso.get("greeting")); // "hi"
```

`iso.run` begins a transaction, runs your function, and commits. If the commit conflicts with
another agent, it runs your function again in a new transaction.

## The refund example

Two support agents each want to approve a `$70` refund from the same `$100` budget.

```ts
import { Isolate } from "isolate-tx";

const iso = new Isolate();

async function approveRefund(agent: string, cents: number) {
  return iso.run({ agent, isolation: "serializable" }, async (tx) => {
    const budget = Number(await tx.read("refunds/account-42"));
    // ... the LLM decides, which takes a few seconds ...
    if (budget < cents) return "declined";

    await tx.write("refunds/account-42", String(budget - cents));
    await tx.afterCommit("issue-refund", { account: "account-42", cents });
    return "approved";
  });
}

await Promise.all([approveRefund("agent-1", 7000), approveRefund("agent-2", 7000)]);
// one "approved", one "declined"; one refund sent; balance $30
```

Both agents read `$100`. The first to commit wins. The second gets a conflict, `run` retries it, it
reads `$30` and declines. Its first attempt queued a refund too, but that attempt aborted, so the
refund was never sent.

A runnable version that also shows what happens without isolation lives in
[`examples/refund-race.mjs`](examples/refund-race.mjs):

```bash
npm install && npm run build
node examples/refund-race.mjs
```

```text
READ_COMMITTED  $140.00 refunded from a $100.00 budget; recorded balance $30.00
                refunds issued: 2; automatic retries: 0; invariant: VIOLATED
SERIALIZABLE    $70.00 refunded from a $100.00 budget; recorded balance $30.00
                refunds issued: 1; automatic retries: 1; invariant: PRESERVED
```

## API

### `new Isolate(options?)`

| Option | Default | |
|---|---|---|
| `url` | `process.env.ISOLATE_URL` or `http://localhost:7070` | Server base URL |
| `apiKey` | `process.env.ISOLATE_API_KEY` | Sent as `Authorization: Bearer <key>` |
| `timeoutMs` | `30000` | Per request. `0` disables it |
| `fetch` | global `fetch` | Bring your own (tests, proxies) |

The environment variables are read only where `process.env` exists.

### `iso.run(options, fn)`

```ts
const result = await iso.run(
  {
    agent: "refund-agent",             // required
    isolation: "serializable",         // "read_committed" | "snapshot" (server default) | "serializable"
    policy: "optimistic",              // "optimistic" | "pessimistic" | "adaptive"
    maxAttempts: 8,                    // total attempts, default 8
    expectedTokens: 4000,              // tokens per attempt, used by "adaptive"
    lockTimeoutMs: 5000,
    idleTimeoutMs: 30000,
  },
  async (tx) => { /* ... */ return something; },
);
```

- Commits after `fn` returns and resolves to `fn`'s return value.
- On a retryable abort (`WRITE_WRITE_CONFLICT`, `READ_WRITE_CONFLICT`, `WOUNDED`, `LOCK_TIMEOUT`) it
  waits (exponential backoff with full jitter, 10 ms base, 1 s cap) and calls `fn` again in a new
  transaction that passes `retryOf` = the previous `txId`, so retries keep their place in line.
  After `maxAttempts` it rethrows the last `TxAbortedError`.
- If `fn` throws anything else, the transaction is aborted and the error is rethrown.
- An unfinished transaction is always aborted before `run` returns or throws.

Because `fn` can run more than once, keep side effects inside the transaction with `tx.afterCommit`.

### `Transaction`

```ts
await tx.read("k");                        // string | null
await tx.readMany(["a", "b"]);             // { a: string | null, b: string | null }
await tx.readJson<Account>("k");           // parsed JSON or null
await tx.write("k", "v");                  // null deletes
await tx.writeMany({ a: "1", b: null });
await tx.writeJson("k", { cents: 7000 });
await tx.delete("k");
await tx.afterCommit("issue-refund", { cents: 7000 }); // strings sent as-is, objects as JSON
await tx.recordTokens(1850);               // running total for this attempt, as a string
await tx.status();                         // server view: { txId, status, agent, snapshotTs, tokens }
await tx.commit();                         // CommitResult
await tx.abort();                          // no-op if already finished
tx.txId; tx.snapshotTs; tx.state;          // "active" | "committed" | "aborted"
```

`afterCommit` names an effect configured on the server (`--effect issue-refund=https://...`); the
server never calls a URL chosen by the agent.

### Manual transactions

```ts
const tx = await iso.begin({ agent: "a", isolation: "snapshot" });
try {
  await tx.write("k", "v");
  const result = await tx.commit(); // { txId, commitTs, readOnly, applyPending, pendingEffects, complete }
} finally {
  await tx.abort(); // no-op after commit
}
```

`complete` is `true` when the writes are applied and every effect was delivered.

With TypeScript 5.2+ on a runtime that supports explicit resource management, `await using` aborts
the transaction at the end of the scope unless it was committed:

```ts
await using tx = await iso.begin({ agent: "a" });
await tx.write("k", "v");
await tx.commit();
```

### Outside a transaction

```ts
await iso.get("refunds/account-42"); // latest committed value or null
await iso.stats();                   // commits, aborts by reason, retries, tokens, latency
await iso.health();                  // { status: "ok", epoch, nodeId }
```

## Errors

Every error is an `IsolateError` with `status` (HTTP status, `0` if no response arrived), `code`
and `message`.

| Class | Status | `code` | What to do |
|---|---|---|---|
| `TxAbortedError` | 409 | `aborted` | Has `reason`, `retryable`, `txId`. If `retryable`, begin again with `retryOf: txId` (`run` does this) |
| `UnauthorizedError` | 401 | `unauthorized` | Pass the right `apiKey` |
| `TransactionNotFoundError` | 404 | `tx_not_found` | The transaction expired or never existed. Begin a new one |
| `FencedError` | 503 | `fenced` | This server was replaced. Talk to the new coordinator |
| `IsolateError` | 409 | `not_active` | The transaction already committed or aborted |
| `IsolateError` | 400 | `invalid_request` | Fix the request (missing field, key or value too large) |
| `IsolateError` | 413 | `too_large` | Split the request |
| `IsolateError` | 422 | `unknown_effect` | Configure the effect on the server, or fix its name |
| `IsolateError` | 429 | `too_many_transactions` | Back off and retry |
| `IsolateError` | 500 | `in_doubt` | The commit outcome is unknown. Do not retry blindly |
| `IsolateError` | 500 | `internal_error` | Report it |
| `IsolateError` | 0 | `network_error` / `timeout` | The server is unreachable or slow |

```ts
import { TxAbortedError, IsolateError } from "isolate-tx";

try {
  await iso.run({ agent: "a", maxAttempts: 3 }, step);
} catch (err) {
  if (err instanceof TxAbortedError) console.log("gave up:", err.reason, err.txId);
  else if (err instanceof IsolateError) console.log(err.status, err.code, err.message);
  else throw err; // your own error from inside step
}
```

## Using it with agent frameworks

`isolateTool(iso, options, fn)` turns a tool body into a plain `(args) => Promise<result>` that runs
inside `iso.run`. Any framework that accepts an async function can use it.

```ts
import { Isolate, isolateTool } from "isolate-tx";

const iso = new Isolate();

export const approveRefund = isolateTool(
  iso,
  { agent: "refund-agent", isolation: "serializable" },
  async (tx, { account, cents }: { account: string; cents: number }) => {
    const key = `refunds/${account}`;
    const budget = Number(await tx.read(key));
    if (budget < cents) return { approved: false, budget };
    await tx.write(key, String(budget - cents));
    await tx.afterCommit("issue-refund", { account, cents });
    return { approved: true, remaining: budget - cents };
  },
);
```

The snippets below are **illustrative patterns, not official integrations**. Framework APIs change
between versions, so check each framework's docs for the exact signature.

**Vercel AI SDK**

```ts
import { tool } from "ai";
import { z } from "zod";

const refundTool = tool({
  description: "Approve a refund if the account budget allows it",
  inputSchema: z.object({ account: z.string(), cents: z.number().int() }),
  execute: approveRefund,
});
```

**LangGraph.js**

```ts
import { tool } from "@langchain/core/tools";
import { createReactAgent } from "@langchain/langgraph/prebuilt";
import { z } from "zod";

const refundTool = tool(approveRefund, {
  name: "approve_refund",
  description: "Approve a refund if the account budget allows it",
  schema: z.object({ account: z.string(), cents: z.number().int() }),
});

const agent = createReactAgent({ llm, tools: [refundTool] });

// Or make a whole graph node transactional:
const decideNode = (state: { account: string }) =>
  iso.run({ agent: "langgraph-decider", isolation: "serializable" }, async (tx) => {
    const budget = Number(await tx.read(`refunds/${state.account}`));
    return { budget };
  });
```

**Mastra**

```ts
import { createTool } from "@mastra/core/tools";
import { z } from "zod";

export const refundTool = createTool({
  id: "approve-refund",
  description: "Approve a refund if the account budget allows it",
  inputSchema: z.object({ account: z.string(), cents: z.number().int() }),
  execute: async ({ context }) => approveRefund(context),
});
```

**OpenAI Agents SDK (JS)**

```ts
import { Agent, tool } from "@openai/agents";
import { z } from "zod";

const refundTool = tool({
  name: "approve_refund",
  description: "Approve a refund if the account budget allows it",
  parameters: z.object({ account: z.string(), cents: z.number().int() }),
  execute: approveRefund,
});

const agent = new Agent({ name: "Support", tools: [refundTool] });
```

If the LLM call itself happens inside the transaction, record what it cost with
`tx.recordTokens(n)` so `iso.stats()` can show useful vs. wasted tokens.

## Runtimes

| Runtime | Notes |
|---|---|
| Node.js 18+ | ESM `import` or CommonJS `require` |
| Bun | Works as is |
| Deno | `import { Isolate } from "npm:isolate-tx"`. Pass `url` if you don't grant `--allow-env` |
| Cloudflare Workers | Pass `url` (and `apiKey`) from your bindings; there is no `process.env` |
| Vercel Edge | Works as is |

`await using` needs a runtime with `Symbol.asyncDispose` (Node 20.4+, recent Bun and Deno). On older
runtimes everything else works and you call `abort()` yourself.

## Development

```bash
npm install
npm run build   # tsc: dist/esm and dist/cjs, with .d.ts
npm test        # builds, then runs node:test against an in-memory fake server
```

## License

MIT
