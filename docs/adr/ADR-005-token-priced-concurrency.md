# ADR-005 · Concurrency policy priced in tokens

**Status:** Accepted (revised after the first benchmark run) · **Requirements:** FR-13…FR-15, NFR-7

## Context
In a database, an abort wastes microseconds of CPU. For an agent, an abort wastes every token the
LLM spent on that attempt, often thousands. The classic optimistic-vs-pessimistic trade-off still
holds, but the cost of losing is now measured in money.

## Options
| Option | Expected waste |
|---|---|
| Always optimistic | `P(conflict) × tokens per attempt`: explodes on hot keys |
| Always pessimistic | Waiting time on every key, even uncontended ones |
| **Adaptive** (chosen, opt-in) | Lock only where `contention(key) × tokens at stake ≥ threshold` |

## Decision
Each transaction picks `OPTIMISTIC`, `PESSIMISTIC` or `ADAPTIVE`.
- Contention per key is an **exponentially weighted moving average** of conflict outcomes
  (`ewma = 0.8 × ewma + 0.2 × outcome`).
- Tokens at stake = `max(tokens spent so far, expected tokens declared by the caller)`.
- Locks use **lazy wound-wait**: an older requester waits for a *busy* younger holder and wounds it
  only if that holder is *blocked* on another lock (the only way a deadlock can form).
- **Reads under a lock are current reads** (the newest committed version), and validation compares
  against the version actually read.
- Commit-time validation always runs, so a wrong policy decision costs performance, never correctness.

## What the benchmark taught us
The first implementation used textbook wound-wait and snapshot reads under locks. Under contention
(32 agents, 4 hot keys) `PESSIMISTIC` wasted **89%** of tokens with a **25 s** p99, worse than doing
nothing. Two causes:
1. Wound-wait aborted holders right after they paid for their LLM call.
2. An agent that waited for a lock still read its old snapshot, computed on stale data, and aborted
   at commit anyway.

After the two fixes above:

| Policy | Wasted tokens | Throughput | p99 latency |
|---|---:|---:|---:|
| `OPTIMISTIC` | 66% | 231 tx/s | 938 ms |
| `PESSIMISTIC` | **0%** | 247 tx/s | 983 ms |
| `ADAPTIVE` | 16% | **290 tx/s** | **686 ms** |

## Consequences
- ✅ Measurable: the benchmark reports wasted tokens per policy.
- ✅ `ADAPTIVE` gives the best throughput and tail latency; `PESSIMISTIC` gives zero waste.
- ⚠️ Current reads mean a locked transaction can see data newer than its snapshot for that key.
  `SERIALIZABLE` still holds because every read is validated at commit; `SNAPSHOT` callers should
  know locked keys are read "fresh".
- ⚠️ Deadlocks are broken within one poll interval (5 ms) rather than prevented up front.
- ⚠️ The threshold maps "waiting" to "tokens"; the default (300) is a starting point to tune.
