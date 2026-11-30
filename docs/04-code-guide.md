# 04 · Code Guide: what every piece does, and what it buys you

> The [HLD](02-hld.md) explains the *design* and the [LLD](03-lld.md) the *algorithms*. This guide
> is for reading the **code**: where to start, how one transaction moves through the classes, and for
> every class the **real outcome**, meaning what would go wrong in production without it.

---

## 1. How to read this codebase in 30 minutes

Read in this order. Each step builds on the previous one.

| # | Read | Time | You will understand |
|---|---|---|---|
| 1 | [`Isolate`](../isolate-core/src/main/java/dev/isolate/Isolate.java) | 3 min | Everything an application can do |
| 2 | [`AgentTransaction`](../isolate-core/src/main/java/dev/isolate/AgentTransaction.java) | 3 min | What an agent calls (read, write, eager, afterCommit, commit) |
| 3 | [`TransactionEngine`](../isolate-core/src/main/java/dev/isolate/engine/TransactionEngine.java) | 8 min | How each call is carried out, as short recipes |
| 4 | [`CommitProtocol`](../isolate-core/src/main/java/dev/isolate/engine/CommitProtocol.java) + [`ValidationPolicy`](../isolate-core/src/main/java/dev/isolate/cc/ValidationPolicy.java) | 6 min | The heart: how conflicts are detected |
| 5 | [`CommitFinalizer`](../isolate-core/src/main/java/dev/isolate/engine/CommitFinalizer.java) | 4 min | What happens after "committed" |
| 6 | [`RecoveryManager`](../isolate-core/src/main/java/dev/isolate/engine/RecoveryManager.java) | 4 min | How a crash is repaired |
| 7 | Any test in [`IsolationTest`](../isolate-core/src/test/java/dev/isolate/IsolationTest.java) | 2 min | Executable examples of every guarantee |

Leave `FileTxLog`, `LockManager` and `LogCodec` for later: they are self-contained and you can trust
their contracts without reading them.

**Ground rules that make the code predictable:**
- A class does one job. Its Javadoc's first sentence says which.
- Dependencies point one way: `facade → engine → subsystems → api`. A subsystem never calls back up.
- "Internal" classes are package-private. If something is `public` inside `engine`, it is only so
  the facade can reach it.
- Every comment explains **why**, not what. If a line looks odd, the comment above it names the bug or
  benchmark that forced it.

---

## 2. The map

```
dev.isolate              what applications touch        Isolate · IsolateBuilder · AgentTransaction · TransactionRunner
 ├─ api                  shared vocabulary (leaf)        TxOptions · CommitResult · AbortReason · exceptions
 ├─ engine               the coordinator                 TransactionEngine + one class per job
 ├─ cc                   "who may touch what, when"      ValidationPolicy · LockingStrategy · LockManager · stripes · index
 ├─ clock                time                            HybridLogicalClock · CommitWatermark
 ├─ log                  the memory that survives crashes TxLog · FileTxLog · InMemoryTxLog · LogCodec · LogRecord
 ├─ resource             the outside world               ResourceAdapter · InMemoryResourceAdapter · ResourceKey
 ├─ saga                 side effects                    SagaHandler · EffectHandler · StepContext
 ├─ lease                leadership                      LeaseManager · InMemoryLeaseManager
 └─ metrics              observability                   TxEventListener · IsolateMetrics · LatencyHistogram
```

---

## 3. Follow one transaction through the code

**Scenario:** a triage agent reads ticket T-42, reserves an on-call slot, marks the ticket "triaged"
and emails the on-call engineer.

```java
isolate.run(TxOptions.snapshot("triage"), tx -> {
    String t = tx.read(ResourceKey.of("tickets", "T-42")).orElseThrow();   // ①
    tx.eager("reserve-slot", "{\"slot\":\"S-9\"}");                          // ②
    tx.write(ResourceKey.of("tickets", "T-42"), "triaged");                  // ③
    tx.afterCommit("notify", "{\"to\":\"oncall\"}");                          // ④
    return null;
});                                                                          // ⑤
```

| Step | Class → method | What actually happens | Real outcome |
|---|---|---|---|
| start | `TransactionRunner.run` | Picks an age (priority) once, calls `engine.begin` | Retries later keep this age, so the agent can't starve |
| start | `TransactionEngine.begin` → `EpochFence.check` | "Am I still the leader?" | A replaced coordinator refuses new work instead of serving stale data |
| start | `SnapshotRegistry.register` → `CommitWatermark.safeSnapshot` | Picks the latest moment where every commit is fully visible | The agent sees one frozen, consistent world, even if it thinks for 30 s |
| start | `TxIdAllocator.next` | `epoch << 32 \| counter` | Ids unique across restarts, so email idempotency keys never collide |
| ① | `TransactionEngine.read` | Checks own writes, then the read cache, then `AccessController` (lock or not), then `ResourceAdapter.readAt(snapshot)` | Reads are consistent and **repeatable**; the bound recorded here is what validation checks later |
| ② | `SagaCoordinator.execute` | Logs `StepIntent` (flushed) **then** calls the handler with `StepContext(epoch)` | If the process dies right after reserving, recovery knows to release the slot |
| ③ | `TransactionEngine.write` | Puts the value in `TxState.writes` only | **Nothing** reaches the ticket system yet, so an abort needs no undo |
| ④ | `TransactionEngine.afterCommit` | Checks the handler exists, queues an `EffectIntent` | The email can never go out for work that gets rolled back |
| ⑤ commit | `TransactionEngine.commit` → `ValidationPolicy.of` | Chooses which checks this isolation level needs | Pays only for the guarantees asked for |
| ⑤ commit | `CommitProtocol.decide` | Locks stripes → validates bounds against `KeyVersionIndex` → takes a timestamp → `log.write(Committed)` → updates the index | Two agents updating T-42 at once: exactly one wins, the other gets `WRITE_WRITE_CONFLICT` |
| ⑤ durable | `FencedLog.awaitDurable` → `FileTxLog` group commit | One disk flush shared with other concurrent commits | **This is the commit point.** About 10× more durable commits per second than flushing each one |
| ⑤ finish | `CommitFinalizer.finish` | Applies "triaged" to the ticket system → `watermark.complete` → releases locks → `OutboxDispatcher.deliver` sends the email with key `txId:0` | The email goes out only after the change is visible, and a slow mail server never blocks other agents |
| ⑤ if down | `Reconciler.submit` | Ticket API down? The commit still returns (`applyPending = true`); the apply keeps retrying in the background | The agent is never told a durable commit failed, so it never does the work twice |
| end | `TransactionEngine.release` | Frees locks and the snapshot exactly once | No leaked locks blocking other agents; vacuum can reclaim old versions |
| conflict? | `TransactionRunner` | On a retryable abort: back off with jitter, run the body again | The agent code stays a plain lambda; retries are automatic |

---

## 4. Class reference: what each class does and what it buys you

Lines = code lines without comments. Difficulty is how hard the class is to read: 🟢 easy, 🟡 moderate, 🔴 dense.

### 4.1 Facade (`dev.isolate`)

| Class | Lines | Does | Real outcome |
|---|---:|---|---|
| `Isolate` 🟢 | 64 | Public entry point: `begin`, `run`, `vacuum`, metrics, `close` | Users learn one class; internals can change freely behind it |
| `IsolateBuilder` 🟢 | 139 | Validates every setting; runs the takeover: lease above the log's highest epoch → write `EpochStarted` → recover | A bad config fails at startup, not at the 10,000th commit. A restarted process can never reuse an old epoch and corrupt idempotency keys |
| `AgentTransaction` 🟢 | 82 | Thin handle; null-checks, then delegates to the engine | Agent code reads like plain code: read, write, commit |
| `TransactionRunner` 🟢 | 67 | Retry loop: backoff with jitter, stable age, always aborts a leaked attempt, surfaces swallowed aborts | No leaked locks when agent code throws. A body that hid a conflict is retried instead of silently losing its writes |
| `TxBody` 🟢 | 4 | The lambda type for `run` | |

### 4.2 Vocabulary (`api`)

| Class | Does | Real outcome |
|---|---|---|
| `TxOptions` 🟢 | Immutable per-transaction settings with presets and `with*` | Invalid settings (zero attempts, blank agent) are rejected at creation |
| `CommitResult` 🟢 | Commit outcome incl. `applyPending` / `pendingEffects` | Callers know when a change is visible and an email sent, not just "committed" |
| `RecoveryReport` 🟢 | What startup recovery fixed | Operators see what a crash left behind |
| `AbortReason` 🟢 | Why an abort happened + whether retrying helps | Retry logic is data-driven, not string matching |
| `TxAbortedException`, `FencedException`, `IsolateException` 🟢 | Typed failures carrying txId, tokens wasted, epochs | Errors are actionable and measurable |
| `IsolationLevel`, `ConcurrencyPolicy` 🟢 | The two knobs agents choose | |

### 4.3 Coordinator (`engine`)

| Class | Lines | Does | Real outcome |
|---|---:|---|---|
| `TransactionEngine` 🟡 | 298 | Composition root + one short recipe per operation (begin, read, write, step, commit, abort) | The whole flow is in one readable file; the algorithms live in the classes below |
| `TxState` 🟢 | 124 | Everything about one transaction: status, writes, read cache, bounds, steps, effects, tokens | One place to inspect a transaction while debugging |
| `TxStatus` 🟢 | 18 | Lifecycle with checked transitions | "Abort a committed transaction" becomes an immediate error, not silent corruption |
| `CommitProtocol` 🟡 | 54 | Critical section: validate → timestamp → write record → index. Returns a sealed `CommitDecision` | Lost updates and write skew are rejected; stripes are held for microseconds only |
| `CommitDecision` 🟢 | 9 | `Committed` / `Conflicted` / `Fenced` | The compiler forces every outcome to be handled |
| `CommitFinalizer` 🟡 | 85 | After the commit point: apply → make visible → deliver; hands leftovers to the Reconciler | Commit and recovery share one path, so they can't drift apart. Emails never announce invisible changes |
| `OutboxDispatcher` 🟢 | 59 | Delivers irreversible effects with key `txId:seq`, records each delivery | Emails, payments and webhooks happen once (with downstream dedup), and never for aborted work |
| `SagaCoordinator` 🟡 | 92 | Logs intent, runs step with epoch; compensates last-first; retries failed compensations | A reservation is never left dangling after an abort or a crash |
| `RecoveryManager` 🟡 | 78 | At startup: rebuild index, advance clock, hold back snapshots, finish commits, compensate in-doubt work | A crash at any point ends in a consistent state, and startup doesn't fail because one API is down |
| `LogReplay` 🟢 | 44 | Pure function: log records → one history per transaction | Recovery decisions are unit-testable without disks or threads |
| `Reconciler` 🟡 | 107 | One background thread; retries tasks with backoff until success, halt or close; a critical apply that runs out halts the node; runs auto-vacuum (only after recovery) | A 5-minute outage of one resource doesn't freeze the system or fail commits |
| `AccessController` 🟢 | 40 | Asks the policy's `LockingStrategy`, then takes the lock | Locking behaviour per policy without `if` chains |
| `EpochFence` 🟢 | 53 | "Am I still the leader?": epoch, halted flag, lease check | A frozen-then-resumed node can't keep acting; every path asks the same object |
| `FencedLog` 🟢 | 49 | Decorator over `TxLog`: reports fencing and flush failures to the fence; lazy bookkeeping writes | Fencing detection lives in one place; one flush per commit |
| `SnapshotRegistry` 🟢 | 47 | Running snapshots as a counted multiset; vacuum horizon | Vacuum never deletes a version a running agent still needs |
| `VacuumService` 🟢 | 29 | Flushes the log, then drops old versions, prunes index, cools contention stats | Memory tracks live data, not history; a crash can never leave a snapshot with nothing to read |
| `TxIdAllocator` 🟢 | 27 | Epoch-prefixed ids; refuses to wrap | Idempotency keys stay unique forever |
| `Retrier` + `RetryPolicy` 🟢 | 69 | The one in-line retry loop; never retries fencing; keeps interrupts | Transient failures heal; permanent ones stop fast |
| `Registry<T>` 🟢 | 29 | Name → plug-in lookup with one error message | "No handler for 'fax'" is the same clear error everywhere |
| `EngineSettings` 🟢 | 25 | Validated tuning values | Nonsense values (NaN threshold, 0 stripes) can't reach the engine |

### 4.4 Concurrency control (`cc`)

| Class | Lines | Does | Real outcome |
|---|---:|---|---|
| `ValidationPolicy` 🟢 | 69 | Strategy enum: which keys to lock and what to check, per isolation level | `SNAPSHOT` stops lost updates; `SERIALIZABLE` stops write skew; `READ_COMMITTED` costs nothing |
| `LockingStrategy` 🟢 | 31 | Sealed: optimistic, pessimistic, adaptive | Swap how cautious an agent is with one option |
| `LockManager` 🔴 | 102 | Exclusive key locks with **lazy wound-wait** | Under contention, wasted tokens dropped from 89% to 0% (pessimistic) with no deadlocks |
| `ContentionTracker` 🟢 | 46 | Moving average of conflicts per key | ADAPTIVE locks only hot, expensive keys: best throughput and tail latency in the benchmark |
| `StripedCommitLocks` 🟢 | 67 | Hash keys to stripes; lock in sorted order | Unrelated commits run in parallel; related ones can't deadlock |
| `KeyVersionIndex` 🟢 | 19 | Key → latest commit timestamp | Validation is one hash lookup per key |
| `Conflict` 🟢 | 9 | Which key, which kind, which timestamp | Abort messages say exactly what clashed |

### 4.5 Time (`clock`)

| Class | Does | Real outcome |
|---|---|---|
| `HybridLogicalClock` 🟢 | Timestamps that never go backwards, even if NTP steps the clock back | Version order stays correct across clock jumps; timestamps are still readable as wall time |
| `CommitWatermark` 🟢 | Tracks decided-but-unapplied commits; hands out the safe snapshot | Readers never see half of a commit |

### 4.6 Log (`log`)

| Class | Lines | Does | Real outcome |
|---|---:|---|---|
| `TxLog` 🟢 | SPI | `write` (ordered) + `awaitDurable` (flush) | Lets group commit exist; phase 2 plugs Raft in here |
| `FileTxLog` 🔴 | 374 | Exclusive file lock, group commit on a dedicated flusher thread, CRC-framed records, torn-tail repair, corruption detection | Durable at ~5,900 commits/s (8 threads). Interrupting an agent can't close the log; a second process can't interleave writes; mid-file damage stops startup instead of silently dropping commits |
| `InMemoryTxLog` 🟢 | 31 | Same contract in memory | Fast tests; simulates a log that outlives a crashed coordinator |
| `LogCodec` 🟡 | 147 | Binary encoding; every length bounded by the bytes left | A corrupt or hostile file can't trigger a giant allocation |
| `LogRecord`, `EffectIntent` 🟢 | 28 | The six record types | The log reads like a story: started, intended, committed, applied, delivered, aborted |
| `LogCorruptedException` 🟢 | — | Damage with its byte offset | Operators know exactly where to look |

### 4.7 Outside world (`resource`, `saga`, `lease`)

| Class | Does | Real outcome |
|---|---|---|
| `ResourceAdapter` 🟢 | SPI: versioned `readAt`, idempotent fenced `apply` | Any system with a version column can join a transaction |
| `InMemoryResourceAdapter` 🟢 | Reference implementation with multi-versioning | Tests and the benchmark; shows exactly what a real adapter must do |
| `ResourceKey`, `Versioned`, `WriteIntent` 🟢 | Value types | |
| `SagaHandler`, `EffectHandler` 🟢 | SPIs for reversible and irreversible effects | Clear contract: idempotent, fencing-aware |
| `StepContext`, `StepRecord` 🟢 | Step identity + epoch; a started step | Downstream systems can reject a zombie's late calls |
| `LeaseManager`, `InMemoryLeaseManager` 🟢 | Leader election with an epoch floor | Swap in etcd/Postgres later without touching the engine |

### 4.8 Observability (`metrics`)

| Class | Does | Real outcome |
|---|---|---|
| `TxEventListener` 🟢 | Observer interface with no-op defaults | Add tracing or audit without editing the engine |
| `IsolateMetrics` 🟢 | Counters: commits, aborts by reason, tokens useful vs. wasted, deferred work, fencings | The "wasted tokens" number is how you prove the business value |
| `LatencyHistogram` 🟡 | Lock-free log-linear histogram | p99 on every commit with no lock and no sorting |

---

## 5. "What happens when…": the classes that act

| Situation | Who handles it | Outcome |
|---|---|---|
| Two agents update the same ticket | `CommitProtocol` + `ValidationPolicy.WRITES` | First committer wins, second retries via `TransactionRunner` |
| Two on-call agents both sign off | `ValidationPolicy.READS_AND_WRITES` | One aborts with `READ_WRITE_CONFLICT`; the rule holds |
| One key is extremely hot | `ContentionTracker` → `LockingStrategy.Adaptive` → `LockManager` | Agents queue instead of burning tokens on doomed attempts |
| Two agents lock each other's keys | `LockManager` (lazy wound-wait) | The younger, blocked one is wounded within ~5 ms; no deadlock |
| Ticket API is down at commit | `CommitFinalizer` → `Reconciler` | Commit succeeds with `applyPending`; apply retries until the API is back |
| Email service fails | `OutboxDispatcher` → `Reconciler` | Commit succeeds with `pendingEffects`; re-delivered with the same key |
| Process killed mid-commit | `FileTxLog` (torn tail) → `RecoveryManager` | Unacknowledged commit vanishes cleanly; acknowledged ones are finished |
| Process killed after a reservation, before commit | `StepIntent` + `RecoveryManager` + `SagaCoordinator` | The reservation is released at the next startup |
| Node freezes, another takes over, the old one wakes up | `IsolateBuilder` (epoch) + `EpochFence` + `FencedLog` + adapters | Every write from the old node is rejected at the log and at the resources |
| Disk flush fails | `FileTxLog` (sticky failure) + `EpochFence.failStop` | Coordinator stops; the transaction is `IN_DOUBT`; recovery decides |
| Memory grows with history | `VacuumService` (manual or `autoVacuumEvery`) | Old versions, index entries and contention stats are pruned |

---

## 6. Is it easy to understand? An honest rating

**Mostly yes.** 54 of the 66 source files are under 70 code lines, each does one thing, and the
dependency graph has no cycles. The flow of a transaction reads top to bottom in `TransactionEngine`.

Three places are inherently dense, because the problems they solve are hard, not because the code is
clever:

| Where | Why it is hard | How to approach it |
|---|---|---|
| `LockManager` | Deadlock prevention across threads | Read the class comment's "why it is deadlock-free" argument first, then `WoundWaitTest` |
| `FileTxLog` | Group commit + crash repair + corruption detection | Treat as a black box with the guarantees table in its Javadoc; read `FileTxLogTest` to see each one |
| Read/write **bounds** in `TransactionEngine.read/write` | Which timestamp validation compares against | Read LLD §5's bounds table; then `currentReadOfADeletedKeyDoesNotCauseAFalseConflict` |

---

## 7. How to change things safely

| You want to… | Touch | Don't touch |
|---|---|---|
| Connect a real system (Postgres, REST) | New `ResourceAdapter`; follow LLD §10 | The engine |
| Add a new isolation rule | A new `ValidationPolicy` constant + `of(...)` | `CommitProtocol` |
| Add a locking style | A new `LockingStrategy` record + `forPolicy` | `TransactionEngine` |
| Export metrics to Prometheus / OpenTelemetry | A `TxEventListener` registered via `builder.listener(...)` | `IsolateMetrics` |
| Replicate the log (Raft) | A new `TxLog` implementation | Anything above `log` |
| Use etcd for leadership | A new `LeaseManager` honouring `minEpoch` | The builder's takeover sequence |

Before merging, run `mvn verify` (105 Java tests) plus both client suites and the benchmark; the benchmark is how two of the
biggest bugs in this project were found. [`ReviewRegressionTest`](../isolate-core/src/test/java/dev/isolate/ReviewRegressionTest.java)
holds one test per finding of the adversarial review: read it to see which failure modes were closed.

---

## 8. The server and clients

These sit outside the engine and only use its public API (`Isolate`, `AgentTransaction`), so you can
read them without knowing the internals.

| Class / file | Real outcome |
|---|---|
| `isolate-server/.../ServerMain` | Parses flags and env vars, starts the server, prints the banner, handles `mcp` and `version` |
| `IsolateServer` | Composition root: opens the log, replays it into `KvStore`, builds the coordinator, starts HTTP. Closing drains background work |
| `KvStore` | The built-in store: an in-memory multi-version map rebuilt from the log's `Committed` records at startup |
| `TxService` | Turns stateless requests into engine transactions: sessions by id, one request at a time per transaction, idle reaper, `retryOf`, error mapping. **Start here** |
| `HttpApi` | Routing, auth (constant-time key check), 4 MiB body limit, JSON rendering. No transaction logic |
| `McpHandler` | JSON-RPC 2.0 for MCP: `initialize`, `tools/list`, `tools/call`; tool descriptions written for the model |
| `McpStdioBridge` | Forwards stdio MCP messages to `/mcp`, so stdio clients share the one coordinator |
| `WebhookEffect` | Sends a post-commit effect as a signed POST; non-2xx throws so the outbox retries |
| `PrometheusMetrics` | Text exposition of the engine's metrics |
| `Json`, `Requests`, `ApiError`, `ServerConfig` | Small helpers: a strict JSON codec, typed field access, stable error codes, configuration |
| `isolate-jdbc/.../JdbcResourceAdapter` | Stores versions in SQL; fencing via a conditional `UPDATE` on a per-namespace row |
| `clients/python/src/isolate_tx/_client.py` | `Isolate`, `Transaction`, `run` (retry loop with jitter and `retryOf`) |
| `clients/typescript/src/isolate.ts`, `transaction.ts` | The same in TypeScript, plus `isolateTool` in `tool.ts` |

Tests to read first: `ServerTest` (each test is one user-visible behavior over real HTTP),
`JdbcResourceAdapterTest`, and the clients' `test_run.py` / `client.test.mjs`.
