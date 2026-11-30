# 03 · Low-Level Design

> The classes, data structures and algorithms behind the [HLD](02-hld.md). Every section names the
> source files so you can jump straight to the code.

---

## 1. Modules, packages and dependency direction

```
isolate/
├── isolate-core/                       zero runtime dependencies (Java 21)
│   └── dev.isolate
│       ├── Isolate                     Facade: the only class applications need
│       ├── IsolateBuilder              Builder: validates config, runs the takeover sequence
│       ├── AgentTransaction            thin handle over engine.TxState
│       ├── TransactionRunner           managed retry loop behind Isolate.run
│       ├── api/      value types, enums, exceptions        (leaf: depends on nothing)
│       ├── engine/   orchestration: TransactionEngine + one class per responsibility (internal)
│       ├── cc/       concurrency control: ValidationPolicy, LockingStrategy, LockManager, stripes, index
│       ├── clock/    HybridLogicalClock, CommitWatermark
│       ├── log/      TxLog SPI, InMemoryTxLog, FileTxLog (group commit), LogCodec, LogRecord
│       ├── resource/ ResourceAdapter SPI, InMemoryResourceAdapter, ResourceKey, Versioned
│       ├── saga/     SagaHandler / EffectHandler SPIs, StepContext, StepRecord
│       ├── lease/    LeaseManager SPI, InMemoryLeaseManager
│       └── metrics/  TxEventListener (observer), IsolateMetrics, LatencyHistogram
└── isolate-bench/                      anomaly + contention + overhead benchmark
```

```
            dev.isolate (facade)
                   │
                   ▼
            dev.isolate.engine ───────────────┐
                   │                          │
   ┌───────┬───────┼───────┬───────┬──────┐   │
   ▼       ▼       ▼       ▼       ▼      ▼   ▼
  cc     clock    log   resource  saga  lease metrics
   └───────┴───────┴───────┴───────┴──────┴───┘
                   │
                   ▼
             dev.isolate.api   (leaf)
```

**Rules:** arrows point one way only, with no package cycles. Subsystems never import `engine` or the
facade, so each is unit-testable alone. `engine` is public only so the facade can reach it; it is
documented as internal API.

---

## 2. Public API

```java
try (Isolate isolate = Isolate.builder()
        .nodeId("coordinator-1")
        .log(new FileTxLog(Path.of("data/isolate.log"), true))   // exclusive lock, group commit
        .leases(leaseManager)
        .adapter(new InMemoryResourceAdapter("tickets"))
        .saga("create-draft", draftHandler)          // reversible, runs during the tx
        .effect("send-email", emailHandler)          // irreversible, runs after commit
        .autoVacuumEvery(Duration.ofMinutes(1))
        .build()) {                                  // lease → fence log → recover

    String result = isolate.run(TxOptions.serializable("triage-agent"), tx -> {
        var ticket = tx.read(ResourceKey.of("tickets", "T-42")).orElseThrow();
        tx.recordTokens(1_800);                      // what the LLM call cost
        tx.eager("create-draft", "{\"draftId\":\"D-42\"}");
        tx.write(ResourceKey.of("tickets", "T-42"), "triaged");
        tx.afterCommit("send-email", "{\"to\":\"oncall\"}");
        return "ok";
    });                                              // commits, retries on conflict
}
```

| Call | Behaviour |
|---|---|
| `begin(options)` | New transaction; snapshot = safe watermark; fails fast if this coordinator was fenced |
| `tx.read(key)` | Own write → value already read (repeatable) → under a lock the **latest** version (current read) → else the snapshot version (`READ_COMMITTED`: latest safe version) |
| `tx.write / tx.delete` | Buffer only; nothing leaves the process before commit |
| `tx.eager(step, payload)` | Log intent → run handler with `StepContext(txId, seq, epoch)` → remember for compensation |
| `tx.afterCommit(effect, payload)` | Queue for the outbox (handler must be registered: fails fast) |
| `tx.commit()` | Validate → write record → flush → apply → deliver. Returns `CommitResult`; **never throws after the commit point** |
| `run(options, body)` | begin + body + commit, retrying retryable aborts; surfaces aborts the body swallowed |
| `vacuum()` | Drops versions no snapshot can see; prunes index and contention map |
| `close()` | Stops background work; the log and adapters are yours to close |

`CommitResult(txId, commitTs, readOnly, applyPending, pendingEffects)`: `isComplete()` is false
while a write or an effect is still being retried in the background.

---

## 3. Core data structures

| Structure | Where | Type | Purpose | Cost |
|---|---|---|---|---|
| Write buffer | `TxState.writes` | `LinkedHashMap<ResourceKey,String>` (null = delete) | Read-your-writes, commit payload | O(1) |
| Read cache | `TxState.readCache` | `HashMap<ResourceKey,String>` | Repeatable reads inside a transaction | O(1) |
| Read bounds | `TxState.readBounds` | `HashMap<ResourceKey,Long>` | Newest commit already accounted for per read key (§5) | O(1) |
| Lock bounds | `TxState.lockBounds` | `HashMap<ResourceKey,Long>` | Newest commit when a key was locked for a blind write | O(1) |
| Version index | `KeyVersionIndex` | `ConcurrentHashMap<ResourceKey,Long>` | Latest commit ts per key, for validation | O(1) |
| Versions | `InMemoryResourceAdapter` | `ConcurrentSkipListMap<Long,Versioned>` per id | `readAt(ts)` = `floorEntry(ts)`, lock-free | O(log v) |
| In-flight commits | `CommitWatermark` | `TreeSet<Long>` under a monitor | Safe snapshot = `first() − 1` | O(log n) |
| Active snapshots | `SnapshotRegistry` | `TreeMap<Long,Integer>` multiset + `ReentrantLock` | Vacuum horizon | O(log n) |
| Commit stripes | `StripedCommitLocks` | `ReentrantLock[2^k]` | Serialize decide per key group | O(k log k) for k keys |
| Lock table | `LockManager` | `HashMap` + `Condition`, blocked set | Lazy wound-wait locks | O(1) per acquire |
| Contention | `ContentionTracker` | `ConcurrentHashMap<ResourceKey,Double>` | EWMA of conflicts; cold keys dropped | O(1) |
| Commit latency | `LatencyHistogram` | `AtomicLongArray`, log-linear buckets | Lock-free percentiles (±12.5%) | O(1) record |
| Log batch | `FileTxLog.pending` | `ByteArrayOutputStream` | Group-commit buffer | O(record) |

**Transaction id:** `epoch << 32 | counter` (`TxIdAllocator`). The allocator refuses to wrap after
2³² ids instead of silently reusing one.

**Timestamp:** `long` = 48 bits of wall-clock milliseconds + 16 bits logical counter (`HybridLogicalClock`).

---

## 4. Transaction state machine (`engine.TxStatus`)

![Transaction states](diagrams/tx-state-machine.svg)

```
ACTIVE ──commit()──▶ COMMITTING ──record durable──▶ COMMITTED ──apply + deliver (now or background)
   │                     ├── conflict / fenced ───▶ ABORTED
   └── abort / wound ───▶ ABORTED                    IN_DOUBT  (flush failed: recovery decides)
```

Transitions are checked (`TxStatus.canMoveTo`); an illegal one throws instead of corrupting state.
`COMMITTED` means the record is **durable**. From then on the transaction can never abort; failures
only delay visibility.

---

## 5. Commit algorithm (`TransactionEngine.commit`, `CommitProtocol`, `CommitFinalizer`)

```text
commit(tx):
  ensure ACTIVE and not wounded
  policy := ValidationPolicy.of(isolation, tx.tookCurrentReads)
  if tx is read-only:                                   # no writes, effects or saga steps
      fence.check()                                     # a zombie's snapshot is never reported valid
      if tx took current reads: validate reads under stripes (no log I/O)
      return CommitResult.readOnly(snapshotTs)

  ── CommitProtocol.decide (holds stripes only here) ─────────────────────────────
  lock stripes of policy.keysToLock(reads, writes), ascending   # SNAPSHOT: write keys only
    conflict := policy.validate(readBounds, writeBounds, index)
    if conflict: return Conflicted
    commitTs := watermark.allocate()                    # HLC tick + mark in flight, atomically
    lsn := log.write(Committed(txId, epoch, commitTs, writes, effects))   # buffered, ordered
    index[k] := commitTs for every written k
  unlock
  ── after the stripes ───────────────────────────────────────────────────────────
  log.awaitDurable(lsn)          ◀── COMMIT POINT (group commit: one flush for many committers)
  status := COMMITTED
  CommitFinalizer.finish:  apply writes (idempotent, fenced) → watermark.complete(commitTs)
                           → deliver effects;  anything failing moves to the Reconciler
  release locks + snapshot; return CommitResult(applyPending?, pendingEffects)
```

**Bounds.** Every touched key has a bound: the newest commit the transaction already took into
account for it.

| How the key was accessed | Bound |
|---|---|
| Snapshot read (no lock) | `snapshotTs` |
| Current read under a lock | `max(snapshotTs, commitTs of the version read)`, deletions included |
| Blind write under a lock | `max(snapshotTs, index[k] at lock time)` |
| Blind write, no lock | `snapshotTs` |

**Validation policy (Strategy, `cc.ValidationPolicy`).**

| Policy | Used for | Keys striped | Checks |
|---|---|---|---|
| `NONE` | `READ_COMMITTED` | writes | none (last writer wins) |
| `WRITES` | `SNAPSHOT` | writes | `index[k] > writeBound[k]` → `WRITE_WRITE_CONFLICT` |
| `READS_AND_WRITES` | `SERIALIZABLE`, or `SNAPSHOT` after a current read | reads + writes | also `index[k] > readBound[k]` → `READ_WRITE_CONFLICT` |

A transaction that took a current read has no single snapshot behind it. Without validating its
reads it could see half of a concurrent commit, a state that never existed.

**Why it is serializable.** Under `READS_AND_WRITES`, every read is still current when the commit
timestamp is taken (the stripes stop anyone committing in between). The transaction behaves as if it
ran instantly at `commitTs`, so commit order is a serial order.

**Why durability is outside the stripes.** Order is fixed by `write` under the stripes, and durability
is a prefix property: a later record is never durable before an earlier one. So the flush can be
shared by many commits and nobody holds a stripe while the disk works. A concurrent transaction may
validate against an index entry whose record is not yet durable. If the process then crashes, both are
lost together, which is consistent. If the flush fails, the coordinator halts (fail-stop) and the
transaction is `IN_DOUBT` until recovery.

---

## 6. Concurrency policies (`AccessController`, `cc.LockingStrategy`, `cc.LockManager`)

`LockingStrategy` is a sealed interface with three records (`Optimistic`, `Pessimistic`,
`Adaptive`). `AccessController` holds one per `ConcurrencyPolicy` in an `EnumMap` and asks it before
every first access to a key.

### 6.1 Lazy wound-wait

Classic wound-wait aborts a younger lock holder the moment an older transaction asks for its lock,
usually right after the holder paid for an LLM call. **The first benchmark run measured 89% of all
tokens wasted this way.** Isolate wounds only a younger holder that is itself **blocked**: only
blocked transactions can form a deadlock.

```text
acquire(tx, key, timeout):
  loop:
    if tx.wounded: return WOUNDED
    holder := owners[key]
    if holder is none or tx: owners[key] := tx; return ACQUIRED
    if tx.age < holder.age and holder ∈ blocked: holder.wound(); signal all
    blocked += tx; await (5 ms slices) until released or timeout → TIMEOUT; blocked -= tx
```

- **Deadlock-free:** a waits-for cycle contains an edge from older to younger; everyone in a cycle is
  blocked, so the older one wounds the younger within one poll.
- **Starvation-free:** `TransactionRunner` assigns the age once; retries reuse it.
- `ReentrantLock` + `Condition`, never `synchronized`, so virtual threads don't pin carriers on JDK 21.

### 6.2 Adaptive decision (`ContentionTracker`)

```text
onConflict(key):  ewma := 0.8 · ewma + 0.2
onSuccess(key):   ewma := 0.8 · ewma            (dropped below 0.001)
shouldLock(key, tokensAtStake) := ewma · max(tokensSpent, expectedTokens) ≥ threshold (300)
```

---

## 7. Sagas, outbox and background reconciliation

```text
SagaCoordinator.execute(tx, step, payload):
  handler := registry.require(step)            # unknown name: IllegalArgumentException, tx intact
  fence.check()                                # narrows the zombie window
  log.append(StepIntent(txId, epoch, seq, step, payload))   # durable BEFORE running
  result := handler.execute(payload, StepContext(txId, seq, epoch))   # epoch = fencing token
  on failure: record step with result=null (it may have half-run), abort STEP_FAILED

SagaCoordinator.compensateAndClose(txId, steps):
  compensate each step last-first (Retrier: a few in-line attempts each)
  all ok   → write Aborted (lazily)
  some fail→ Reconciler retries the failed ones; Aborted is written once all succeed

OutboxDispatcher.deliver(record, delivered):
  for each effect not yet delivered:
     handler.deliver("txIdHex:seq", payload)   # idempotency key; at-least-once delivery
     write EffectDelivered (lazily)
```

**`Reconciler`** is one daemon thread with a scheduled executor. A task is retried with exponential
backoff until it succeeds, the coordinator halts (the next leader recovers it from the log), or
`close()`. With a finite `backgroundRetry`, an effect or compensation that runs out is dropped (and
logged); an **apply** that runs out halts the coordinator instead, because an unfinished apply would
hold every new snapshot back. A `FencedException` from any resource or handler halts the coordinator.

**Vacuum flushes first.** `Applied` records are lazy. If one were lost after vacuum removed the old
versions of its commit, recovery would hold snapshots just below that commit and they would find
nothing to read. `VacuumService` therefore calls `log.sync()` before deleting anything.

**Locks are released before effects are sent.** `CommitFinalizer` runs a release hook right after the
apply, so a slow email handler never blocks other agents waiting for the same keys.

**Listeners are isolated.** Every `TxEventListener` call is wrapped; a throwing tracer is logged and
can never break a commit. It covers applies to unreachable resources, undelivered effects, failing compensations and
periodic vacuum. **`Retrier`** is the single in-line retry loop. It never retries `FencedException`,
restores interrupts, and never swallows `Error`.

---

## 8. Transaction log

### 8.1 Record types (`LogRecord`)

| Record | Fields | Written when | Flushed? |
|---|---|---|---|
| `EpochStarted` | epoch, nodeId | A coordinator takes over (fences the log) | yes |
| `StepIntent` | txId, epoch, seq, step, payload | Before a saga step runs | yes |
| `Committed` | txId, epoch, commitTs, agentId, writes[], effects[] | Commit point (redo record) | yes |
| `Applied` | txId, epoch | All writes reached resources | lazily |
| `EffectDelivered` | txId, epoch, seq | One effect delivered | lazily |
| `Aborted` | txId, epoch, reason | Every saga step compensated | lazily |

Losing a lazily written record only causes an idempotent replay: re-apply, re-deliver with the same
key, or re-compensate. Writing them lazily keeps each commit at **one** flush. Transactions without
saga steps write nothing before commit, so read-only work costs zero log I/O.

### 8.2 File format and group commit (`FileTxLog`)

```
┌──────────┬─────────────┬────────────────────┐
│ len: i32 │ crc32c: i32 │ payload: len bytes │  repeated
└──────────┴─────────────┴────────────────────┘
payload = type: u8 | txId: i64 | epoch: i64 | fields   (strings: i32 len + UTF-8; -1 = null)
```

```text
write(record):                       # under `lock`, memory only
  fence check; size check (≤ 16 MiB); frame into `pending`; end += len; return end (= LSN)

awaitDurable(lsn):                   # caller side; uninterruptible, keeps the caller's interrupt flag
  under lock: requested := max(requested, lsn); wake flusher
              wait until durable ≥ lsn (or the log failed / closed)

flusher thread (the ONLY code that touches the channel after open):
  loop: under lock wait until requested > durable; take the whole pending batch
        outside lock: one positional write, one force()
        under lock: durable := batch end (or sticky failure); wake all waiters
```

File I/O never happens under the lock, so writers keep filling the next batch while a flush runs.
Two earlier designs failed under measurement or review:
1. *Each committer forces after writing:* on Windows a write blocks while the same file is being
   flushed, so every flush covered exactly one record (measured 1.0 commits per flush).
2. *The first waiter becomes the leader and does the I/O:* batched well, but `FileChannel` is
   interruptible. An interrupted agent thread doing the I/O would close the channel for everyone.

The dedicated flusher fixes both: 4 commits per flush with 8 threads, 16 with 32, about 10× the
durable throughput, and no agent thread ever touches the channel. `readAll` (startup only) scans on
a private thread for the same reason. `sync()` flushes everything written so far, and vacuum calls it
before deleting versions (§7).

| Guarantee | Mechanism |
|---|---|
| One writer process | `FileChannel.tryLock()` held for the log's lifetime; a second opener fails fast |
| Torn tail repaired | On open, a damaged **last** record (short, zero-filled, bad CRC at EOF) is truncated |
| Corruption never hidden | Damage **followed by more data** throws `LogCorruptedException` (offset included) |
| No impossible records | `MAX_RECORD_BYTES` enforced on write (before buffering) and on read |
| Untrusted input | Decoder bounds every length and count by the remaining bytes |
| Failed flush | Sticky failure; every later call fails; the coordinator halts (fail-stop) |

---

## 9. Takeover and recovery (`IsolateBuilder.build`, `RecoveryManager`)

```text
build():
  validate configuration (EngineSettings, ≥ 1 adapter, unique names); build only once
  epoch := leases.acquire(nodeId, minEpoch = log.highestEpoch())
  require epoch > log.highestEpoch()          # a lease manager that lost state can't reuse an epoch
  log.append(EpochStarted(epoch))             # fence zombies BEFORE reading
  engine := new TransactionEngine(...); report := engine.start()   # recover, THEN start auto-vacuum

recover():
  histories := LogReplay.group(log.readAll())     # pure function, unit-tested
  for committed-but-unapplied: watermark.registerInFlight(commitTs)   # FIRST: no snapshot passes them
  clock.observe(max commitTs); rebuild version index     # timestamps continue above the log
  for each committed tx: CommitFinalizer.finish(record, applied?, delivered)  # same path as commit
  for each in-doubt tx (steps, no commit, no abort): compensate (result unknown → null)
  anything that cannot finish now continues in the background (startup never fails for it)
```

---

## 10. Resource adapter SPI

```java
public interface ResourceAdapter {
    String namespace();
    Optional<Versioned> readAt(String id, long snapshotTs);   // newest version ≤ ts, tombstones included
    void apply(String id, String value, long commitTs, long txId, long epoch); // idempotent + fenced
    default void vacuum(long horizonTs) {}
}
```

Contract for a real system (a SQL table, a REST API with ETags):
1. Store `(id, commit_ts, value, writer_tx)`, or at least the latest version and its `commit_ts`.
2. `apply` is a conditional write: reject if `epoch < last_epoch`; no-op if `writer_tx` already wrote
   this `commit_ts`. Any other exception counts as transient and is retried.
3. `readAt` returns deletions as a `Versioned` with `value == null`; the coordinator needs their
   timestamps to validate correctly.

---

## 11. Error model

| Exception | Retryable | Meaning |
|---|---|---|
| `TxAbortedException(WRITE_WRITE_CONFLICT)` | yes | Someone committed a newer version of a key you wrote |
| `TxAbortedException(READ_WRITE_CONFLICT)` | yes | Someone changed a key you read |
| `TxAbortedException(WOUNDED)` | yes | Wounded to break a potential deadlock |
| `TxAbortedException(LOCK_TIMEOUT)` | yes | Waited longer than `lockTimeout` |
| `TxAbortedException(FENCED)` | no | This coordinator was replaced |
| `TxAbortedException(STEP_FAILED)` | no | A saga step failed (cause attached); earlier steps compensated |
| `TxAbortedException(USER_ABORT)` | no | Aborted by the agent, closed without commit, or the body threw |
| `TxAbortedException(INTERRUPTED)` | no | The agent's thread was interrupted while waiting for a lock |
| `TxAbortedException(INTERNAL_ERROR)` | no | Unexpected failure before the commit point; nothing committed |
| `FencedException` | no | From `begin` on a replaced coordinator, or from a log/adapter on a stale epoch |
| `IsolateException` "commit outcome unknown" | no | Log flush failed; coordinator halted; recovery decides (`IN_DOUBT`) |
| `LogCorruptedException` | no | Mid-file damage at a given offset; operator decision needed |
| `FileTxLog.RecordTooLargeException` | no | Transaction too big for one log record; nothing written |

After the commit point, `commit()` does not throw. Pending work shows up in `CommitResult` and in
the metrics (`deferred`).

---

## 12. Threading model

- A transaction is driven by **one thread at a time** (typically one virtual thread per agent). Only
  its `wounded` flag is written by others (volatile).
- The engine is thread-safe: concurrent maps, striped commit locks, short critical sections in the
  watermark and snapshot registry, `ReentrantLock` + `Condition` in the lock manager and the log.
- No engine lock is held during a log flush, a resource call or a handler call.
- Background work runs on one `isolate-reconciler-<node>` daemon thread.
- Backoff uses `Thread.sleep`, not `LockSupport.parkNanos`: a stale unpark permit made `parkNanos`
  return at once, silently skipping the backoff (measured: about 10 points more wasted tokens).

---

## 13. Design patterns and principles

| Pattern / principle | Where | Why |
|---|---|---|
| **Facade** | `Isolate` | One small public surface over a dozen collaborators |
| **Builder** | `IsolateBuilder` | Validated, immutable configuration; bootstrap sequence in one place |
| **Strategy** | `ValidationPolicy`, `LockingStrategy` | Isolation and locking rules swap without `if` chains in the engine |
| **State (guarded enum)** | `TxStatus` | Illegal transitions fail loudly |
| **Decorator** | `FencedLog` over `TxLog` | Fencing and fail-stop detection in one place instead of every call site |
| **Observer** | `TxEventListener`, `IsolateMetrics` | Metrics, tracing and audit plug in without touching the engine |
| **Adapter / SPI** | `ResourceAdapter`, `TxLog`, `LeaseManager`, handlers | Infrastructure is swappable; the core has zero dependencies |
| **Sealed result types** | `CommitDecision`, `LockingStrategy` | Exhaustive `switch`, no forgotten case |
| **Command + retry** | `Retrier.Action`, `Reconciler` | Uniform, classified retries in-line and in the background |
| **Registry** | `Registry<T>` | One lookup and one error message for every plug-in kind |
| **Group commit (dedicated flusher)** | `FileTxLog` | Many committers share one disk flush; agent threads never touch the channel |
| **SRP** | one class per job in `engine` | `TransactionEngine` only orchestrates; algorithms live in collaborators |
| **DIP** | engine depends on SPIs, not implementations | In-memory and file logs, any lease manager or adapter |
| **Acyclic dependencies** | package graph in §1 | Subsystems testable alone; `api` is a leaf |
| **Fail fast / fail stop** | builder validation, `EpochFence`, sticky log failure | Errors surface at the earliest safe point; no silent corruption |
