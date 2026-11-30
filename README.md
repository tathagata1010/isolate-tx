<div align="center">

# Isolate

### Database-grade transactions for AI agents

*When many agents work on the same data, Isolate makes sure they never silently overwrite each other,
never leave work half-done, and never send an email for work that was rolled back.*

![Java 21](https://img.shields.io/badge/Java-21-orange?logo=openjdk)
![Dependencies](https://img.shields.io/badge/runtime%20dependencies-0-brightgreen)
![Tests](https://img.shields.io/badge/tests-84%20passing-brightgreen)
![Status](https://img.shields.io/badge/phase-1%20of%205-blue)

[The problem](#-the-problem-in-30-seconds) ·
[Results](#-results) ·
[How it works](#-how-it-works-in-60-seconds) ·
[The hard parts](#-the-hard-parts) ·
[Quick start](#-quick-start) ·
[Docs](#-documentation-map)

</div>

---

## 🧩 The problem in 30 seconds

Imagine two coworkers editing the same spreadsheet cell **offline**. Both open it when it says `7`,
both add one, both save `8`. One person's work silently disappears.

AI agents do this all the time. They read data, **think for several seconds** (an LLM call), then
write. Meanwhile another agent did the same thing.

![Lost update and write skew](docs/diagrams/anomalies.svg)

- **Lost update:** two agents approve requests; the counter goes up once instead of twice.
- **Write skew:** two on-call agents each see "the other engineer is still on call" and both sign off.
  Nobody is on call. Each decision was fine alone; together they break the rule.

Databases solved this in the 1970s with **transactions**. But agents act on ticketing tools, CRMs and
config stores that usually **don't have transactions**. Agent frameworks just ignore the problem.

**Isolate is that missing transaction layer**, built on top of systems that don't have one.

---

## ✅ What you get

| Guarantee | In plain words | How |
|---|---|---|
| **Atomicity** | All of an agent's changes happen, or none do | Buffered writes + a single commit point in a write-ahead log |
| **Isolation** | Agents don't trample each other (3 levels to choose from) | Multi-version snapshots + commit-time validation |
| **Safe side effects** | Reversible actions get undone on failure; irreversible ones (email, payment) wait until commit | Sagas + transactional outbox |
| **Crash safety** | A crash never loses a commit or leaves work half-applied | Redo log + idempotent replay |
| **Split-brain safety** | A frozen "zombie" coordinator can't corrupt anything after a new one takes over | Epoch fencing at the log and at every resource |
| **Cost awareness** | Retries are priced in **tokens**, the real cost of agent work | Token accounting + an adaptive concurrency policy |

---

## 📊 Results

Measured with the included benchmark (simulated LLM agents, single coordinator). Full report:
[`docs/benchmark-results.md`](docs/benchmark-results.md).

**1. Lost updates.** 16 agents each increment a shared counter 25 times (400 expected).

| Mode | Final value | Lost updates | Wasted tokens |
|---|---:|---:|---:|
| No isolation (`READ_COMMITTED`), what agent frameworks do today | 26 | **374 of 400** 😱 | 0% |
| `SNAPSHOT` + optimistic | 400 | **0** | 66% |
| `SNAPSHOT` + pessimistic | 400 | **0** | **0%** |

**2. Write skew.** 200 rounds of the on-call scenario.

| Mode | Rounds where nobody was on call |
|---|---:|
| `READ_COMMITTED` | **200 / 200** |
| `SNAPSHOT` | **200 / 200** (snapshot isolation alone can't stop write skew) |
| `SERIALIZABLE` | **0 / 200** ✅ |

**3. What safety costs.** 32 agents, 80% of work on 4 hot keys, `SERIALIZABLE`.

| Policy | Wasted tokens | Throughput | p99 latency |
|---|---:|---:|---:|
| `OPTIMISTIC` | 64% | 263 tx/s | 872 ms |
| `PESSIMISTIC` | **0%** | 277 tx/s | 872 ms |
| `ADAPTIVE` | 21% | **285 tx/s** | **604 ms** |

**4. Overhead and durability.** 8 committing threads, one node.

| Log | Commits/s | p50 | p99 | Commits per disk flush |
|---|---:|---:|---:|---:|
| In-memory | 454,343 | 6 µs | 41 µs | n/a |
| File, durable `fsync` (group commit) | **5,926** | 1.4 ms | **1.8 ms** | 4.0 |

Next to an LLM call that takes seconds, Isolate's overhead is noise. Group commit lets concurrent
commits share one disk flush: durable throughput went from 648 to about 5,900 commits/s, and p99 from
95 ms to under 2 ms ([ADR-006](docs/adr/ADR-006-group-commit.md)).

> 💡 **The most interesting result came from a failure.** The first version used textbook
> wound-wait locking. Under contention it wasted **89%** of all tokens with a **25-second** p99, worse
> than no locking at all. [Why, and how it was fixed](#4-concurrency-priced-in-tokens).

---

## ⚙️ How it works in 60 seconds

![Life of a commit](docs/diagrams/commit-flow.svg)

1. **Begin.** The agent gets a *snapshot*: a frozen, consistent view of all data at one instant.
2. **Work.** Reads come from that snapshot, even while the agent thinks for 30 seconds. Writes go into
   a private buffer. Nothing touches the real systems yet.
3. **Validate.** At commit, Isolate checks: *did anyone commit a newer version of something I wrote
   (or read)?* If so, abort and retry. No silent overwrites.
4. **Decide.** Write one `Committed` record to the log. **That instant is the commit.**
5. **Apply.** Push the writes to the real systems, then send the queued emails and webhooks.

If the process dies after step 4, the next coordinator reads the log and finishes step 5.

```java
String result = isolate.run(TxOptions.serializable("triage-agent"), tx -> {
    String ticket = tx.read(ResourceKey.of("tickets", "T-42")).orElseThrow();

    String decision = llm.decide(ticket);                    // your agent thinks
    tx.recordTokens(1_800);                                  // what that cost

    tx.eager("reserve-slot", "{\"slot\":\"S-9\"}");          // reversible, undone on abort
    tx.write(ResourceKey.of("tickets", "T-42"), decision);   // buffered until commit
    tx.afterCommit("notify", "{\"to\":\"oncall\"}");         // irreversible, sent only after commit
    return decision;
});                                                          // commits, or retries on conflict
```

---

## 🏗️ Architecture

![Architecture](docs/diagrams/architecture.svg)

| Component | Job |
|---|---|
| **Agent SDK** | `begin`, `read`, `write`, `eager`, `afterCommit`, `commit`, and `run()` with retries |
| **Hybrid logical clock + watermark** | Timestamps that never go backwards; tells readers which point in time is safe |
| **Concurrency control** | Validator, striped commit locks, lazy wound-wait lock manager, contention tracker |
| **Transaction log** | Append-only, checksummed, `fsync`ed, fenced write-ahead log |
| **Resource adapters** | Plug-ins for external systems: versioned reads, idempotent fenced writes |
| **Saga engine + outbox** | Undo reversible actions on abort; deliver irreversible ones after commit |
| **Lease manager** | One active coordinator; a new *epoch* each time leadership changes |

---

## 🧠 The hard parts

Each of these is a real distributed-systems problem. The [HLD](docs/02-hld.md) and
[LLD](docs/03-lld.md) go deeper; here is the short version.

### 1. Reading a consistent snapshot while commits are still landing

**Simple version:** you can't take a photo of a room while furniture is being moved in. Isolate waits
until the movers are done with everything up to a point in time, then lets you photograph *that*
point.

**Engineering version:** commits are decided first and applied to adapters after. A reader that picked
"now" as its snapshot could miss a decided-but-unapplied commit and break snapshot isolation. Isolate
tracks in-flight commits and hands out `lowest in-flight − 1` as the *safe watermark*, the same idea
as closed timestamps in Spanner and CockroachDB. Issuing a commit timestamp and registering it as in
flight happen atomically, so no reader can slip in between.

### 2. One instant that decides everything

**Simple version:** a wedding is official when the certificate is signed, not when the guests go
home.

**Engineering version:** the `Committed` log record contains every write and every queued effect
(a redo log). Once it is durable, the transaction *cannot* abort; everything after is replayable.
Validation runs against an in-memory `key → latest commit` index updated inside the critical
section, because adapters only learn about writes later. Commits lock **hash stripes** in sorted
order, so disjoint commits run in parallel and committers can't deadlock.

### 3. The zombie coordinator

**Simple version:** an employee goes on a long holiday, gets replaced, then comes back and keeps
signing contracts. The fix: every contract must carry the *current* stamp, and the old stamp is
rejected at the door.

![Failover and fencing](docs/diagrams/failover-fencing.svg)

**Engineering version:** a coordinator can freeze (long GC pause, VM migration) and wake up believing
it still leads. Every log record and every adapter write carries the coordinator's **epoch**. The log
and adapters reject anything older than the highest epoch they have seen. A new leader appends an
`EpochStarted` record **before** reading the log, so the zombie is fenced before recovery even begins.
Safety never depends on the zombie noticing it was replaced.

### 4. Concurrency, priced in tokens

**Simple version:** in a database an abort costs microseconds. For an agent it throws away every token
it paid for. So "should I lock or just retry?" becomes a money question.

![Concurrency policies](docs/diagrams/concurrency-policy.svg)

**Engineering version:** three policies per transaction: optimistic, pessimistic, and **adaptive**,
which locks a key only when `contention(key) × tokens at stake ≥ threshold` (contention is a moving
average of recent conflicts).

The benchmark exposed two flaws in the textbook approach:

1. **Wound-wait aborted agents right after they paid for their LLM call.** Fix: **lazy wound-wait**.
   Wait for a busy lock holder; wound a younger holder only if it is itself blocked, because only
   blocked transactions can form a deadlock. Still provably deadlock-free.
2. **An agent that waited for a lock still read its old snapshot**, computed on stale data, and
   aborted anyway. Fix: reads under a lock are **current reads** (like `SELECT … FOR UPDATE`), and
   validation compares against the version actually read.

Result: `PESSIMISTIC` went from **89% → 0%** wasted tokens and **25 s → <1 s** p99.
Full story in [ADR-005](docs/adr/ADR-005-token-priced-concurrency.md).

### 5. Side effects that can't be rolled back

**Simple version:** you can cancel a hotel reservation; you can't un-send an email. So cancellable
things happen now (and get cancelled on failure), and un-cancellable things wait until the deal is
final.

**Engineering version:** saga steps log their **intent before executing**, so a crash between "do it"
and "write it down" can't orphan a side effect. Compensations are idempotent and run in reverse.
Irreversible effects sit in a **transactional outbox** inside the commit record and are delivered
after commit with an idempotency key `txId:seq`. Delivery is at-least-once; dedup by key makes it
effectively-once.

### 6. Crashes in the middle of writing

The file log frames every record as `length | CRC32C | payload`. On open it scans forward and
**truncates** at the first torn or corrupt record, which can only be the last, unacknowledged one.
Recovery then re-applies committed-but-unapplied writes, re-delivers undelivered effects, and
compensates transactions that died mid-flight.

---

## 🔍 How it was hardened

Every guarantee here was attacked, not assumed. The process, in the order it happened:

1. **Benchmark first.** The textbook locking scheme wasted 89% of tokens; fixed with lazy wound-wait
   and current reads ([ADR-005](docs/adr/ADR-005-token-priced-concurrency.md)).
2. **Production audit.** Five parallel reviewers (concurrency, design, performance, operations,
   tests) read the code; every finding was checked by up to three independent skeptics trying to
   refute it. **55 findings survived** and drove the refactor. Examples:
   - an oversized record silently truncated every later commit on restart;
   - a failed apply froze every new snapshot for the life of the process;
   - restarting with the default lease reused epoch 1, breaking fencing.
3. **Refactor.** The 600-line coordinator split into single-purpose classes with explicit patterns
   (see the [code guide](docs/04-code-guide.md) and LLD §13).
4. **Measure the refactor.** Two regressions only showed up in numbers:
   - Group commit batched exactly 1 commit per flush on Windows: a write blocks while the file is
     being flushed. Fixed with a dedicated flusher, now 4–16 per flush.
   - Retries collided more often: `LockSupport.parkNanos` returned early on a stale permit and
     skipped the backoff. Fixed with `Thread.sleep`, which halved aborts.
5. **Adversarial review of the refactor.** 16 more findings, each fixed with a regression test in
   [`ReviewRegressionTest`](isolate-core/src/test/java/dev/isolate/ReviewRegressionTest.java). For
   example, an interrupted agent thread could close the log file for everyone, and a lost lazy
   record plus vacuum could make a snapshot read return "absent".

---

## 🚀 Quick start

Requires **JDK 21+** and **Maven 3.9+**.

```bash
# build and run all 84 tests
mvn install

# run the anomaly and contention benchmark (about 1 minute)
mvn -q -pl isolate-bench exec:java -Dexec.args="docs/benchmark-results.md"

# regenerate the diagrams (SVG + editable .excalidraw)
python tools/diagrams/generate.py
```

**Editing diagrams:** every `docs/diagrams/*.excalidraw` file opens at
[excalidraw.com](https://excalidraw.com) (☰ menu → *Open*). The generator in `tools/diagrams/` is the
source of truth, so prefer editing it and regenerating.

---

## 🗂️ Project layout

```
isolate/
├── isolate-core/                 the engine: zero runtime dependencies
│   └── src/main/java/dev/isolate/
│       ├── Isolate, IsolateBuilder, AgentTransaction, TransactionRunner   the public surface
│       ├── api/                  value types, enums, exceptions (leaf package)
│       ├── engine/               coordinator: one class per job (commit, finalize, saga, recovery...)
│       ├── cc/                   validation + locking strategies, lazy wound-wait, stripes, index
│       ├── clock/                hybrid logical clock, safe-snapshot watermark
│       ├── log/                  write-ahead log: in-memory and file (group commit, CRC32C, repair)
│       ├── resource/             adapter SPI + multi-version in-memory reference adapter
│       ├── saga/  lease/  metrics/
├── isolate-bench/                anomaly + contention benchmark with simulated LLM agents
├── docs/
│   ├── 01-requirements.md        functional + non-functional requirements
│   ├── 02-hld.md                 high-level design
│   ├── 03-lld.md                 low-level design: data structures, algorithms, formats, patterns
│   ├── 04-code-guide.md          how to read the code; what each class buys you
│   ├── adr/                      7 architecture decision records
│   ├── diagrams/                 .svg (rendered) + .excalidraw (editable)
│   └── benchmark-results.md
└── tools/diagrams/generate.py    diagram generator
```

---

## 📚 Documentation map

| If you want to know... | Read |
|---|---|
| What it must do and how well | [Requirements (FR / NFR)](docs/01-requirements.md) |
| The big picture and trade-offs | [High-level design](docs/02-hld.md) |
| Classes, algorithms, file formats | [Low-level design](docs/03-lld.md) |
| How to read the code, and what each class buys you | [Code guide](docs/04-code-guide.md) |
| Why 2PC wasn't used | [ADR-001 Commit protocol](docs/adr/ADR-001-commit-protocol.md) |
| Why `SNAPSHOT` is the default | [ADR-002 Isolation levels](docs/adr/ADR-002-isolation-levels.md) |
| Why fencing before Raft | [ADR-003 Coordinator HA](docs/adr/ADR-003-coordinator-ha.md) |
| Why hybrid logical clocks | [ADR-004 Timestamps](docs/adr/ADR-004-hybrid-logical-clocks.md) |
| How locking was redesigned after benchmarking | [ADR-005 Token-priced concurrency](docs/adr/ADR-005-token-priced-concurrency.md) |
| How durable commits got 10× faster | [ADR-006 Group commit](docs/adr/ADR-006-group-commit.md) |
| Why a durable commit never reports failure | [ADR-007 Background reconciliation](docs/adr/ADR-007-background-reconciliation.md) |

---

## 🛣️ Roadmap

- [x] **Phase 1: single-node core.** MVCC, three isolation levels, sagas, outbox, file WAL with
      group commit, fencing, recovery, background reconciliation, lazy wound-wait, adaptive policy,
      benchmark, two adversarial reviews
- [ ] **Phase 2: replication and sharding.** Raft-replicated log per shard, coordinators sharded by
      resource key
- [ ] **Phase 3: cross-shard transactions.** Transaction record on a home shard, parallel commits
- [ ] **Phase 4: production surface.** gRPC server, tenant quotas and token budgets, OpenTelemetry,
      PostgreSQL adapter
- [ ] **Phase 5: semantic conflicts.** An LLM judge for writes that touch different keys but
      contradict each other
- [ ] **Proof:** TLA+ spec of commit and failover; deterministic simulation testing; Jepsen-style
      fault injection

## ⚠️ Honest limitations (phase 1)

- One active coordinator. Failover safety is real (fencing); automatic failover arrives with Raft.
- Isolation is **per key**: range and predicate phantoms ("count all open tickets") aren't covered yet.
- `SERIALIZABLE` uses read validation, which is simpler but aborts more often than PostgreSQL's SSI.
- Benchmarks use simulated LLM latency scaled to milliseconds and in-process adapters.

## ❓ FAQ

<details>
<summary><b>Why not just put everything in PostgreSQL?</b></summary>

If all your agent's data lives in one database, use its transactions. Isolate is for agents that act
on **several external systems** (a ticketing API, a CRM, a config store) that don't share a
transaction manager.
</details>

<details>
<summary><b>Isn't this what Temporal / durable execution does?</b></summary>

Durable execution makes **one** workflow survive crashes. It doesn't stop **two** workflows from
overwriting each other's data. Isolate is about isolation *between* concurrent agents. The two are
complementary.
</details>

<details>
<summary><b>Why not two-phase commit?</b></summary>

Most external systems can't "prepare" a change, and 2PC blocks every participant if the coordinator
dies at the wrong moment. Isolate decides in its own log and treats external systems as replayable
targets. See [ADR-001](docs/adr/ADR-001-commit-protocol.md).
</details>

<details>
<summary><b>What do I need to write to plug in my system?</b></summary>

A `ResourceAdapter` with two calls: `readAt(id, timestamp)` (newest version at or before a time) and
`apply(id, value, commitTs, txId, epoch)` (an idempotent write that rejects stale epochs). Most stores
can do this with a version column and a conditional update. See LLD §10.
</details>

---

<div align="center">
<sub>Built with Java 21 virtual threads, zero runtime dependencies, and a healthy fear of lost updates.</sub>
</div>
