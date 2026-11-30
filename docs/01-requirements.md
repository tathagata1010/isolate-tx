# 01 · Requirements

> **One sentence:** Isolate gives concurrent AI agents the same safety a database gives concurrent
> users: either all of an agent's changes happen or none do, and agents never silently trample each other.

This document fixes *what* Isolate must do (functional requirements) and *how well* it must do it
(non-functional requirements). Every later design decision in the [HLD](02-hld.md) and
[LLD](03-lld.md) traces back to an ID here.

---

## 1. Actors and vocabulary

| Term | Meaning |
|---|---|
| **Agent** | An LLM-driven worker that reads and changes data through tools. Slow (seconds per step), non-deterministic, and costs tokens. |
| **Agent transaction** | One unit of agent work: a series of reads, writes and side effects that should succeed or fail as a whole. |
| **Resource** | A record in an external system (a ticket, a config entry, a balance), addressed as `namespace/id`. |
| **Resource adapter** | A plug-in that teaches Isolate how to read and write versions of one external system. |
| **Saga step** | A side effect that must happen *during* the transaction and can be undone later (e.g. create a draft). |
| **Irreversible effect** | A side effect that can never be undone (send an email, charge a card). |
| **Coordinator** | The Isolate node that decides whether a transaction commits or aborts. |
| **Epoch** | A number that increases every time a new coordinator takes over. Used to reject stale "zombie" nodes. |

---

## 2. Functional requirements

### Transactions

| ID | Requirement | Priority |
|---|---|---|
| **FR-1** | An agent can **begin** a transaction, **read** and **write** resources, and **commit** or **abort** it. | Must |
| **FR-2** | Writes are **all-or-nothing**: after commit every write is visible; after abort none is. | Must |
| **FR-3** | An agent always **reads its own writes** inside its transaction. | Must |
| **FR-4** | Isolate supports three **isolation levels** per transaction: `READ_COMMITTED`, `SNAPSHOT`, `SERIALIZABLE`. | Must |
| **FR-5** | Under `SNAPSHOT`, a transaction reads one consistent point-in-time view and **lost updates are impossible**: if two transactions write the same resource, only the first to commit wins. | Must |
| **FR-6** | Under `SERIALIZABLE`, **write skew is impossible**: the result equals some one-at-a-time ordering of the committed transactions. | Must |
| **FR-7** | A conflicting transaction is **aborted with a typed reason** (`WRITE_WRITE_CONFLICT`, `READ_WRITE_CONFLICT`, `WOUNDED`, `LOCK_TIMEOUT`, `FENCED`, ...) and a flag saying whether retrying can help. | Must |
| **FR-8** | Isolate offers a **managed retry loop** (`run(...)`) with exponential backoff and jitter. A retried transaction keeps its original priority so it cannot starve. | Must |

### Side effects

| ID | Requirement | Priority |
|---|---|---|
| **FR-9** | An agent can execute **saga steps**: effects that run immediately and are **compensated in reverse order** if the transaction aborts. | Must |
| **FR-10** | Saga steps are **written to the log before they run**, so a crash mid-transaction still leads to compensation. | Must |
| **FR-11** | **Irreversible effects** never run before the commit decision. They go to a **transactional outbox** and are delivered after commit with a stable **idempotency key**. | Must |
| **FR-12** | An aborted transaction **never** delivers its irreversible effects. | Must |

### Concurrency control and cost

| ID | Requirement | Priority |
|---|---|---|
| **FR-13** | Each transaction can choose a **concurrency policy**: `OPTIMISTIC` (validate at commit), `PESSIMISTIC` (lock on first access, wound-wait), or `ADAPTIVE` (lock only hot resources). | Must |
| **FR-14** | Agents report **tokens spent**; Isolate tracks **useful vs. wasted tokens** (tokens burned by aborted attempts). | Must |
| **FR-15** | The `ADAPTIVE` policy decides per resource using **observed contention × tokens at stake**. | Should |

### Durability, recovery, and fencing

| ID | Requirement | Priority |
|---|---|---|
| **FR-16** | The **commit decision is durable** before Isolate reports success (write-ahead log). | Must |
| **FR-17** | After a crash, a new coordinator **recovers**: re-applies committed-but-unapplied writes, re-delivers undelivered effects, and compensates in-doubt transactions. | Must |
| **FR-18** | A coordinator that lost leadership (**zombie**) can **never** write to the log or to resources again (**fencing tokens**). | Must |
| **FR-19** | Old versions are **garbage-collected** once no running transaction can read them (vacuum). | Should |

### Operability

| ID | Requirement | Priority |
|---|---|---|
| **FR-20** | Isolate exposes **metrics**: commits, aborts by reason, retries, useful and wasted tokens, commit latency percentiles. | Must |
| **FR-21** | A **benchmark harness** reproduces lost-update and write-skew anomalies and compares isolation levels and policies. | Must |
| **FR-22** | Resource adapters are a **plug-in SPI** so any versioned system can be integrated. | Must |

---

## 3. Non-functional requirements

Targets for **phase 1** (single coordinator, in-process). Phase 2+ targets are in brackets.

| ID | Quality | Target | How we verify |
|---|---|---|---|
| **NFR-1** | **Safety** | 0 lost updates under `SNAPSHOT`+; 0 write-skew violations under `SERIALIZABLE`; 0 duplicate irreversible effects per idempotency key. | Anomaly benchmark + unit tests |
| **NFR-2** | **Commit overhead** | p99 coordinator overhead < 5 ms with an in-memory log; it must be negligible next to LLM latency (seconds). | Benchmark latency percentiles |
| **NFR-3** | **Throughput** | ≥ 5,000 commits/s on low contention, single node. [Phase 2: linear scale-out with shards.] | Benchmark |
| **NFR-4** | **Durability** | A commit that returned success survives process crash (file log with `fsync`). | Recovery tests, torn-write test |
| **NFR-5** | **Recovery time** | Recovery replays 1M log records in < 10 s. [Phase 2: snapshots + log truncation.] | Benchmark (planned) |
| **NFR-6** | **Availability** | Coordinator failover < 5 s once a lease expires. [Phase 2: Raft-replicated log.] | Chaos tests (planned) |
| **NFR-7** | **Cost efficiency** | `ADAPTIVE` wastes fewer tokens than `OPTIMISTIC` under high contention without the throughput collapse of `PESSIMISTIC` under low contention. | Contention benchmark |
| **NFR-8** | **Fairness** | No transaction starves: priority (age) survives retries; wound-wait is deadlock-free. | Wound-wait tests |
| **NFR-9** | **Concurrency** | 10,000+ concurrent agent transactions per node (most of them waiting on an LLM). | Virtual threads |
| **NFR-10** | **Portability** | Pure Java 21, zero runtime dependencies in the core. | Build |
| **NFR-11** | **Observability** | Every abort carries reason, conflicting key and tokens wasted. | Metrics API |
| **NFR-12** | **Testability** | Deterministic tests for every anomaly and failure path; clock injectable. | Unit tests |

---

## 4. Constraints and assumptions

- **C-1** Agents are slow (100 ms–60 s per step), so commits are rare compared with think time.
  This makes coordinator latency cheap and **aborts expensive** (an abort throws away paid tokens).
- **C-2** External systems often lack transactions. Adapters must provide *versioned reads* and
  *idempotent, fenced writes*, nothing more.
- **C-3** Compensations must be **idempotent** and must tolerate a step that never actually ran
  (the log records the intent *before* execution).
- **C-4** Irreversible-effect handlers must **deduplicate by idempotency key**: delivery is
  at-least-once, deduplication turns it into effectively-once.
- **C-5** Phase 1 runs one active coordinator at a time. Horizontal scale is a phase 2 concern but
  the design must not block it.

## 5. Out of scope (for now)

- **Range/predicate phantoms** (e.g. "count all open tickets"). Isolation is per key in phase 1.
- Multi-region active-active writes.
- Running the LLM itself. Isolate coordinates agents; it is not an agent framework.
- Authentication and multi-tenant quotas (planned with the gRPC server).

## 6. Traceability

| Requirement group | Designed in | Built in | Proven by |
|---|---|---|---|
| FR-1…FR-8 | HLD §4, LLD §4–§5 | `Isolate`, `AgentTransaction`, `CommitValidator` | `IsolationTest`, benchmark |
| FR-9…FR-12 | HLD §5, LLD §7 | saga + outbox in `Isolate` | `SagaAndOutboxTest` |
| FR-13…FR-15 | HLD §6, LLD §6 | `LockManager`, `ContentionTracker` | `WoundWaitTest`, contention benchmark |
| FR-16…FR-19 | HLD §7, LLD §8–§9 | `FileTxLog`, recovery, `InMemoryResourceAdapter` | `RecoveryTest`, `FencingTest`, `FileTxLogTest` |
| FR-20…FR-22 | HLD §8 | `IsolateMetrics`, `isolate-bench` | benchmark report |
