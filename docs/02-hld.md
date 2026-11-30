# 02 · High-Level Design

> Read this after the [requirements](01-requirements.md). It explains the big boxes, how a commit
> flows through them, and the trade-offs behind each choice. The [LLD](03-lld.md) zooms into classes
> and algorithms.

---

## 1. The problem in one picture

![Lost update and write skew](diagrams/anomalies.svg)

Two agents read the same data, think for a few seconds, and then write. Without coordination:

- **Lost update:** both read `count = 7`, both write `8`. One agent's work disappears.
- **Write skew:** two on-call agents each see "someone else is still on call" and both go off call.
  Each decision was valid alone; together they break the rule "at least one engineer on call".

Databases solved this with transactions. External systems that agents use (ticketing tools, CRMs,
config stores) mostly don't have them. Isolate adds that layer **on top of** those systems.

---

## 2. Design principles

1. **Buffer, validate, then apply.** Agents never write to external systems directly. Writes are
   buffered, validated at commit, and applied only after the decision is durable.
2. **The log is the truth.** A transaction is committed the moment its record is in the log. Every
   other step (applying writes, sending effects) can be replayed from it.
3. **Price aborts in tokens.** An abort throws away paid LLM work, so the concurrency policy is
   chosen by cost, not by habit.
4. **Fence everything.** Every write to the log and to resources carries the coordinator's epoch.
   Stale nodes are rejected at the destination, not trusted to stop themselves.
5. **Small core, plug-in edges.** The core has zero dependencies. Storage, external systems, saga
   handlers and effect handlers plug in through narrow interfaces.

---

## 3. Architecture

![Architecture](diagrams/architecture.svg)

| Component | Responsibility | Key requirement |
|---|---|---|
| **Agent SDK** (`Isolate`, `AgentTransaction`) | API agents call: `begin`, `read`, `write`, `eager`, `afterCommit`, `commit`, `run` | FR-1, FR-8 |
| **Transaction coordinator** | Owns transaction state, runs the commit pipeline, drives recovery | FR-2, FR-16, FR-17 |
| **Hybrid logical clock + watermark** | Issues snapshot and commit timestamps; tells readers which point in time is safe to read | FR-5 |
| **Concurrency control** | Commit validator, striped commit locks, wound-wait lock manager, contention tracker | FR-4…FR-7, FR-13…FR-15 |
| **Transaction log** | Durable, fenced, append-only write-ahead log (in-memory, or file with CRC32C, group commit on a dedicated flusher, exclusive lock) | FR-16, FR-18 |
| **Reconciler** | Background thread that finishes anything that failed in-line (apply, effects, compensation) | FR-11, FR-17 |
| **Resource adapters** | Versioned reads (`readAt(ts)`) and idempotent, fenced writes on external systems | FR-22, FR-18 |
| **Saga engine** | Logs intent, runs eager steps, compensates in reverse on abort | FR-9, FR-10 |
| **Outbox dispatcher** | Delivers irreversible effects after commit with idempotency keys | FR-11, FR-12 |
| **Lease manager** | Elects one active coordinator and hands out increasing epochs | FR-18 |
| **Metrics** | Commits, aborts by reason, tokens useful vs. wasted, latency percentiles | FR-20 |
| **Server** (`isolate-server`) | HTTP + JSON API and MCP endpoint over the same engine; sessions with idle timeout, webhook effects, Prometheus, API keys ([HTTP API](http-api.md), [MCP](mcp.md)) | FR-1, FR-11, FR-20 |
| **Clients** (`clients/python`, `clients/typescript`) | Thin HTTP clients with the managed retry loop (`run`) on the client side, since the agent's code runs there | FR-8 |
| **JDBC adapter** (`isolate-jdbc`) | Versioned, fenced, idempotent storage in any SQL database ([guide](jdbc.md)) | FR-18, FR-22 |

---

## 4. How a commit works

![Commit flow](diagrams/commit-flow.svg)

1. **Begin.** The coordinator gives the transaction a **snapshot timestamp**: the latest point in
   time where every commit is fully applied (the *safe watermark*).
2. **Work.** Reads come from resources **as of that snapshot**, so the agent sees one frozen,
   consistent picture even while it thinks for 30 seconds. Writes go into a private buffer.
3. **Validate.** At commit, the coordinator locks the stripes for the touched keys (in sorted order,
   so it can't deadlock) and asks: *did anyone commit a newer version of something I wrote?*
   (`SNAPSHOT`) *...or of something I read?* (`SERIALIZABLE`). If yes, abort.
4. **Decide.** It takes a **commit timestamp**, appends a `Committed` record (all writes and pending
   effects) to the log. **This append is the commit point.** It then updates the in-memory version
   index and releases the stripe locks.
5. **Apply.** Writes go to adapters with the transaction id (idempotency) and the epoch (fencing).
6. **Deliver.** Irreversible effects leave the outbox, each with key `txId:seq`.
7. **Close.** An `Applied` record lands in the log and the watermark advances, so new snapshots
   can see this transaction.

If the process dies between 4 and 7, recovery finishes the job from the log.

### Why validation uses an in-memory index, not the adapters

Adapters only learn about a write in step 5, after the locks are released. Validating against them
would race. The coordinator keeps a `key → latest commit timestamp` index updated **inside** the
critical section, so validation is exact and costs one hash lookup per key.

### Remote agents: where the retry loop lives

Over HTTP, the agent's code runs in the client, so the managed retry loop (`run`) lives in the Python
and TypeScript clients. The server keeps each attempt as a session and adds what a remote caller needs:
an **idle timeout** (a crashed agent must not hold locks forever) and **`retryOf`**, which carries the
wound-wait age into the next attempt so remote retries stay starvation-free. The server's built-in
store is a materialized view of the log: committed writes are replayed into it at startup, before
recovery runs.

### Why readers use a watermark, not "now"

If a reader took `now` as its snapshot while an earlier commit was still being applied, it could
miss that commit and break snapshot isolation. The watermark (`lowest in-flight commit − 1`)
guarantees that everything at or below a snapshot is already visible. This is the same idea as
"closed timestamps" in Spanner and CockroachDB.

---

## 5. Side effects: sagas and the outbox

| Effect type | Example | When it runs | On abort |
|---|---|---|---|
| **Buffered write** | Update ticket status | After commit, via adapter | Discarded, never applied |
| **Saga step** (reversible) | Create a draft, reserve a slot | Immediately, during the transaction | Compensated in reverse order |
| **Irreversible effect** | Send email, charge card | After commit, via outbox | Never sent |

Saga steps are **logged before they execute** (write-ahead intent). If we logged *after*, a crash
between "run" and "log" would leave an orphaned side effect nobody knows to undo. The price is that
compensations must tolerate steps that never ran, so they are idempotent by contract.

---

## 6. Concurrency policy: priced in tokens

![Token-priced concurrency](diagrams/concurrency-policy.svg)

| Policy | How | Wins when | Loses when |
|---|---|---|---|
| `OPTIMISTIC` | Work freely, validate at commit | Contention is low | Contention is high: many aborts, lots of tokens burned |
| `PESSIMISTIC` | Lock each key on first access (lazy wound-wait), read the latest version | Contention is high | Contention is low: agents wait for nothing |
| `ADAPTIVE` | Lock a key only if `contention(key) × tokens at stake ≥ threshold` | Mixed workloads | Contention shifts faster than the estimate adapts |

**Lazy wound-wait** keeps locking deadlock-free without burning paid work. Classic wound-wait aborts
a younger lock holder as soon as an older transaction wants its lock, usually right after the holder
paid for an LLM call (the first benchmark run measured 89% of tokens wasted that way). Isolate only
wounds a younger holder that is itself **blocked** on another lock, which is the only way a deadlock
can form. Busy holders are simply waited for. Age survives retries, so nobody starves.

**Reads under a lock are current reads** (like `SELECT … FOR UPDATE`): an agent that waited for a lock
reads the newest version, not its old snapshot, so it doesn't compute on stale data and abort anyway.

**Measured** (32 agents, 4 hot keys, `SERIALIZABLE`; see [benchmark results](benchmark-results.md)):

| Policy | Wasted tokens | Throughput | p99 latency |
|---|---:|---:|---:|
| `OPTIMISTIC` | 66% | 231 tx/s | 938 ms |
| `PESSIMISTIC` | **0%** | 247 tx/s | 983 ms |
| `ADAPTIVE` | 16% | **290 tx/s** | **686 ms** |

---

## 7. Failure handling

![Failover and fencing](diagrams/failover-fencing.svg)

| Failure | What happens | Mechanism |
|---|---|---|
| Crash before the commit record | Transaction never happened; saga steps compensated on recovery | Write-ahead intent records |
| Crash after commit record, before apply | Recovery re-applies writes | Idempotent `apply(txId)` |
| Crash after apply, before effects | Recovery re-delivers effects | `EffectDelivered` records + idempotency keys |
| Torn write at the end of the log file | Partial record detected and truncated on open | Length + CRC32C framing |
| Old coordinator wakes up after a long GC pause | Its log appends and resource writes are rejected | Epoch fencing at the log and at adapters |
| New coordinator starts while a zombie is still appending | The new leader appends an `EpochStarted` marker **before** reading the log, so the zombie is fenced before recovery begins | Leader epoch marker (like Kafka's leader epoch, Raft's no-op entry) |
| Adapter unavailable during apply | Commit still succeeds (`applyPending`); the Reconciler retries in the background; snapshots stay just below the commit until it is visible | Safety without false failures ([ADR-007](adr/ADR-007-background-reconciliation.md)) |
| Two processes open the same log file | The second fails fast | Exclusive OS file lock |
| Damage in the middle of the log file | Startup refuses with the byte offset instead of silently dropping later commits | `LogCorruptedException` |
| An agent thread is interrupted mid-commit | Only that agent's call is affected; the log keeps working | Only the dedicated flusher touches the file |

---

## 8. Key trade-offs (summary)

Full reasoning lives in the [ADRs](adr/).

| Decision | Chosen | Alternative | Why |
|---|---|---|---|
| [ADR-001](adr/ADR-001-commit-protocol.md) Commit protocol | Buffered writes + log commit point + sagas + outbox | Two-phase commit (2PC) on every adapter | Most external systems can't "prepare". 2PC also blocks if the coordinator dies mid-protocol. |
| [ADR-002](adr/ADR-002-isolation-levels.md) Default isolation | `SNAPSHOT`, opt-in `SERIALIZABLE` | `SERIALIZABLE` by default | Serializable validates reads too: more aborts and more wasted tokens. Let callers pay only when they need it. |
| [ADR-003](adr/ADR-003-coordinator-ha.md) Coordinator HA | Lease + epoch fencing (phase 1) | Raft from day one | Fencing gives safety now; Raft adds availability later behind the same `TxLog` interface. |
| [ADR-004](adr/ADR-004-hybrid-logical-clocks.md) Timestamps | Hybrid logical clock | Central timestamp oracle, TrueTime | No extra hop, monotonic under clock skew, ready for multiple coordinators. |
| [ADR-005](adr/ADR-005-token-priced-concurrency.md) Concurrency policy | Per-transaction choice incl. `ADAPTIVE` | One global policy | Aborts cost money; the right policy depends on contention and stakes. |

---

## 9. Scaling roadmap

| Phase | Shape | Adds |
|---|---|---|
| **1 (built)** | One coordinator, pluggable log | Everything above |
| **2** | Coordinators **sharded by resource key**, each with a **Raft-replicated log** | Horizontal scale, automatic failover. Single-shard transactions stay one round trip. |
| **3** | **Cross-shard transactions** via a transaction record on a home shard (CockroachDB-style parallel commits) | Multi-shard atomicity without blocking 2PC |
| **4 (partly built)** | HTTP + MCP server, Python and TypeScript clients, JDBC adapter, Prometheus (built); tenant quotas, token budgets, OpenTelemetry, log compaction (next) | Production operability and reach |
| **5** | Semantic conflict detection (LLM judge on ambiguous writes) | Catches conflicts that touch different keys but contradict each other |

**Sharding trade-off:** sharding by **resource** keeps validation local (all versions of a key live
on one shard) but creates hot shards for popular keys. Sharding by **transaction** balances load but
makes every validation remote. Isolate picks resource sharding because validation is on the
critical path and hot keys can be split or rate-limited.

---

## 10. Deployment view (phase 2 target)

```
             ┌──────────── Kubernetes ─────────────┐
 agents ──▶  │  isolate-gateway (gRPC, auth, quota)  │
             │        │ routes by key hash           │
             │  ┌─────┴─────┬───────────┐            │
             │  shard-0     shard-1     shard-N      │  each shard = 3 coordinator pods
             │  (Raft x3)   (Raft x3)   (Raft x3)    │  one leader, two followers
             │        │ adapters (fenced writes)     │
             └────────┼──────────────────────────────┘
                      ▼
          external systems: ticketing, CRM, config store ...
```
