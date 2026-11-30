# Isolate benchmark results

Generated 2026-11-29 on Java 21.0.10+8-LTS-217, 28 cores, Windows 11. Single coordinator, in-process adapters, simulated LLM latency scaled down to milliseconds.
Numbers vary between runs and machines; the **shape** of the results is what matters.

## 1. Lost update: 16 agents x 25 increments of one shared counter

Each transaction reads the counter, "thinks" (1 to 3 ms, 800 to 2,000 tokens), and writes counter + 1.

| Isolation + policy | Expected | Final value | Lost updates | Aborts (retried) | Wasted tokens | Throughput (tx/s) |
|---|---:|---:|---:|---:|---:|---:|
| `READ_COMMITTED` + `OPTIMISTIC` | 400 | 26 | **374** | 0 | 0.0% | 1090 |
| `SNAPSHOT` + `OPTIMISTIC` | 400 | 400 | **0** | 776 | 65.9% | 66 |
| `SERIALIZABLE` + `OPTIMISTIC` | 400 | 400 | **0** | 774 | 66.1% | 67 |
| `SNAPSHOT` + `PESSIMISTIC` | 400 | 400 | **0** | 0 | 0.0% | 70 |
| `SNAPSHOT` + `ADAPTIVE` | 400 | 400 | **0** | 272 | 41.5% | 69 |

## 2. Write skew: on-call roster, 200 rounds

Alice and Bob are on call. In each round, both of their agents check "is the other one still on call?" and, if so, take themselves off. The rule: at least one engineer stays on call.

| Isolation | Rounds | Rule violated (nobody on call) | Aborts (retried) | Wasted tokens |
|---|---:|---:|---:|---:|
| `READ_COMMITTED` | 200 | **200** | 0 | 0.0% |
| `SNAPSHOT` | 200 | **200** | 0 | 0.0% |
| `SERIALIZABLE` | 200 | **0** | 200 | 33.4% |

## 3. Concurrency policy under contention (`SERIALIZABLE`)

32 agents x 20 transactions. 80% touch one of 4 hot keys, 20% one of 1000 cold keys. Each transaction reads a key, thinks (2 to 6 ms, 2,000 to 6,000 tokens), and writes it.

| Policy | Committed | Aborts | Wasted tokens | Useful tokens | Throughput (tx/s) | p50 tx latency | p99 tx latency |
|---|---:|---:|---:|---:|---:|---:|---:|
| `OPTIMISTIC` | 640 | 1148 | **64.1%** (4,572,988) | 2,562,564 | 263 | 31.5 ms | 872.4 ms |
| `PESSIMISTIC` | 640 | 0 | **0.0%** (0) | 2,564,654 | 277 | 21.0 ms | 872.4 ms |
| `ADAPTIVE` | 640 | 161 | **21.1%** (669,950) | 2,507,615 | 285 | 33.6 ms | 604.0 ms |

## 4. Coordinator overhead (no think time, low contention)

8 threads commit small transactions (read 1 key, write 1 key) on random keys out of 1,000,000. This measures Isolate itself, not the agents.

| Log | Transactions | Throughput (commits/s) | Commit p50 | Commit p99 | Commits per disk flush |
|---|---:|---:|---:|---:|---:|
| in-memory | 200,000 | 454,343 | 0.006 ms | 0.041 ms | n/a |
| file, no fsync | 80,000 | 138,350 | 0.049 ms | 0.164 ms | n/a |
| file, fsync (group commit) | 8,000 | 5,926 | 1.442 ms | 1.835 ms | 4.0 |

Takeaway: the coordinator adds well under a millisecond per commit, which disappears next to LLM calls that take seconds. With durable `fsync`, group commit lets concurrent commits share one disk flush.

