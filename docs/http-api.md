# HTTP API (v1)

`isolate-server` exposes the transaction engine over plain HTTP + JSON, so agents written in any
language can use it. The official [Python](../clients/python) and [TypeScript](../clients/typescript)
clients wrap this API; you only need this page to write a client of your own or to debug with `curl`.

- Base URL: `http://localhost:7070` by default.
- Every request and response body is JSON (`Content-Type: application/json`), UTF-8.
- **Large numbers are strings.** Transaction ids and timestamps are 64-bit values, which JavaScript
  cannot represent exactly as numbers, so they are always sent as strings (`"txId": "1a2b"`).
- **Keys** are any non-empty string up to 1,024 bytes. Use a path-like convention such as
  `tickets/T-42` or `tenant-7/refunds/account-42`. **Values** are strings up to 1 MiB (store JSON as a
  string if you need structure). A `null` value means "absent" (on read) or "delete" (on write).

## Authentication

If the server was started with an API key (`ISOLATE_API_KEY` or `--api-key`), every `/v1/*` and
`/mcp` request must send `Authorization: Bearer <key>`. `/healthz` and `/metrics` stay open so load
balancers and Prometheus can reach them.

## Transaction lifecycle

```
POST /v1/tx                 → begin, returns txId
POST /v1/tx/{txId}/read     → read keys at the transaction's snapshot
POST /v1/tx/{txId}/write    → buffer writes (nothing leaves the server yet)
POST /v1/tx/{txId}/effects  → queue irreversible effects (webhooks sent only after commit)
POST /v1/tx/{txId}/commit   → validate and commit, or 409 with the conflict reason
POST /v1/tx/{txId}/abort    → throw the work away
```

A transaction that receives no request for `idleTimeoutMs` (default 120 s) is aborted automatically,
so a crashed agent never holds locks forever.

### Begin: `POST /v1/tx`

```json
{
  "agent": "refund-agent",
  "isolation": "serializable",
  "policy": "optimistic",
  "expectedTokens": 4000,
  "lockTimeoutMs": 5000,
  "idleTimeoutMs": 30000,
  "retryOf": "1a2b"
}
```

| Field | Required | Default | Meaning |
|---|---|---|---|
| `agent` | yes | | Who runs the transaction (metrics, audit) |
| `isolation` | no | `snapshot` | `read_committed`, `snapshot` or `serializable` |
| `policy` | no | `optimistic` | `optimistic`, `pessimistic` or `adaptive` |
| `expectedTokens` | no | `0` | Tokens the agent expects to spend per attempt (drives `adaptive`) |
| `lockTimeoutMs` | no | `5000` | Longest wait for one lock (`pessimistic`, `adaptive`) |
| `idleTimeoutMs` | no | `120000` | Auto-abort after this long without a request (1000 to 3600000). Leave room for your slowest LLM call |
| `retryOf` | no | | The `txId` of the attempt this one retries. Keeps its wound-wait age so retries cannot starve |

Response `201`:

```json
{ "txId": "1a2b", "snapshotTs": "112233445566", "status": "ACTIVE" }
```

### Read: `POST /v1/tx/{txId}/read`

```json
{ "keys": ["refunds/account-42", "refunds/account-43"] }
```

Response `200`: `{ "values": { "refunds/account-42": "10000", "refunds/account-43": null } }`

Reads are repeatable and see the transaction's own writes. Under `pessimistic` (or `adaptive` on a hot
key) a read locks the key and returns the latest committed value.

### Write: `POST /v1/tx/{txId}/write`

```json
{ "writes": { "refunds/account-42": "3000", "drafts/old": null } }
```

Response `200`: `{ "buffered": 2 }`

### Queue effects: `POST /v1/tx/{txId}/effects`

```json
{ "effects": [ { "name": "issue-refund", "payload": "{\"amount\":7000}" } ] }
```

Response `200`: `{ "queued": 1 }`. `name` must be an effect the server was configured with (see
[Webhook effects](#webhook-effects)); otherwise `422 unknown_effect`.

### Record tokens: `POST /v1/tx/{txId}/tokens`

```json
{ "tokens": 1850 }
```

Response `200`: `{ "tokens": "1850" }` (running total for this attempt). Tokens of committed attempts
count as useful, tokens of aborted attempts as wasted, in `/v1/stats` and `/metrics`.

### Commit: `POST /v1/tx/{txId}/commit`

Response `200`:

```json
{ "txId": "1a2b", "commitTs": "112233449999", "readOnly": false, "applyPending": false, "pendingEffects": 0 }
```

On return the commit is durable. Response `409` if validation failed (see [Errors](#errors)); begin a
new transaction with `retryOf` set and run the agent step again.

### Abort: `POST /v1/tx/{txId}/abort`

Response `200`: `{ "txId": "1a2b", "status": "ABORTED" }`. Aborting a finished transaction is a no-op.

### Status: `GET /v1/tx/{txId}`

Response `200`: `{ "txId": "1a2b", "status": "ACTIVE", "agent": "refund-agent", "snapshotTs": "…", "tokens": "0" }`

Finished transactions stay visible for 60 seconds, then return `404`.

## Outside a transaction

| Request | Response |
|---|---|
| `GET /v1/kv?key=refunds/account-42` | `{ "key": "refunds/account-42", "value": "3000" }`: latest committed value (`null` if absent) |
| `GET /v1/stats` | Commits, aborts by reason, retries, useful vs. wasted tokens, latency percentiles, active transactions |
| `GET /metrics` | The same numbers in Prometheus text format |
| `GET /healthz` | `{ "status": "ok", "epoch": "3", "nodeId": "…" }`, or `503` once the node was fenced |
| `POST /mcp` | [Model Context Protocol](mcp.md) endpoint (Streamable HTTP, JSON responses) |

## Errors

Every error has the same shape:

```json
{ "error": "aborted", "reason": "WRITE_WRITE_CONFLICT", "retryable": true, "message": "tx 1a2b aborted: …" }
```

| Status | `error` | When | What the client should do |
|---|---|---|---|
| 400 | `invalid_request` | Malformed JSON, missing field, key or value too large | Fix the request |
| 401 | `unauthorized` | Missing or wrong API key | Send `Authorization: Bearer …` |
| 404 | `tx_not_found` | Unknown transaction, or it expired | Begin a new transaction |
| 409 | `aborted` | The transaction aborted: conflict, wound, lock timeout, idle timeout | If `retryable`, begin again with `retryOf` and redo the step |
| 409 | `not_active` | The transaction already committed or aborted | Begin a new transaction |
| 413 | `too_large` | Request body above 4 MiB | Split the request |
| 422 | `unknown_effect` | Effect name not configured on the server | Configure it, or fix the name |
| 429 | `too_many_transactions` | Active-transaction limit reached | Back off and retry |
| 500 | `in_doubt` | The log flush failed during commit; outcome unknown until restart | Do not retry blindly; check after restart |
| 500 | `internal_error` | Unexpected server error | Report it |
| 503 | `fenced` | This server was replaced by a newer coordinator | Talk to the new one |

`reason` values for `aborted`: `WRITE_WRITE_CONFLICT`, `READ_WRITE_CONFLICT`, `WOUNDED`,
`LOCK_TIMEOUT` (all retryable), `USER_ABORT`, `IDLE_TIMEOUT`, `STEP_FAILED`, `INTERRUPTED`,
`INTERNAL_ERROR`, `FENCED` (not retryable).

## Webhook effects

Effects are configured on the server, never chosen by the caller, so an agent cannot make the server
call arbitrary URLs:

```bash
isolate-server --effect issue-refund=https://payments.internal/refund \
               --effect send-email=https://mailer.internal/send
# or: ISOLATE_EFFECTS="issue-refund=https://…,send-email=https://…"
```

After commit, the server sends each effect as:

```http
POST https://payments.internal/refund
Content-Type: application/json
Idempotency-Key: 1a2b:0
X-Isolate-Effect: issue-refund
X-Isolate-Signature: sha256=5d41402abc4b2a76b9719d911017c592…

{"effect":"issue-refund","idempotencyKey":"1a2b:0","txId":"1a2b","payload":"{\"amount\":7000}"}
```

- Any `2xx` response counts as delivered. Anything else, or a timeout (10 s), is retried with backoff
  until it succeeds, including across server restarts.
- Delivery is at-least-once. Deduplicate on `Idempotency-Key` to make it effectively-once.
- `X-Isolate-Signature` is an HMAC-SHA256 of the raw body with `ISOLATE_WEBHOOK_SECRET`, sent only when
  that secret is set. Verify it before trusting the call.
- Aborted transactions never send their effects.

## Limits

| Limit | Value |
|---|---|
| Key length | 1,024 bytes |
| Value size | 1 MiB |
| Request body | 4 MiB |
| Keys per read or write request | 1,000 |
| Active transactions | 10,000 (`--max-transactions`) |
| Idle timeout | 120 s default, 1 h max |
