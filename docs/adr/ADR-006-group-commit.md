# ADR-006 · Group commit, with durability outside the commit stripes

**Status:** Accepted (revised after measurement) · **Requirements:** NFR-2, NFR-3, NFR-4

## Context
A durable commit needs one `fsync`, roughly 1–10 ms on an SSD. In the first version the coordinator
wrote and flushed the commit record while holding its commit stripes, and it also flushed every
bookkeeping record (`Applied`, `EffectDelivered`). Durable throughput was capped at about 650
commits/s with a 95 ms p99, and commits touching related keys queued behind each other's disk flushes.

## Options
| Option | Throughput | Latency | Complexity |
|---|---|---|---|
| Flush per record, under stripes (v1) | ~650/s | p99 95 ms | Low |
| Write under stripes, flush after; each committer forces | No better on Windows: a write blocks while a flush of the same file runs, so every flush covered one record (measured 1.0 commits/flush) | | Low |
| Leader/follower: the first waiter does the batch I/O | ~6,300/s (8 threads) | p99 ~2 ms | Medium, but **unsafe**: an interrupted agent thread doing the I/O closes the `FileChannel` for everyone (found in review) |
| **Memory buffer + dedicated flusher thread, no timer** (chosen) | ~5,900/s (8 threads), 18k appends/s (32) | p99 ~1.8 ms | Medium |
| Flusher with a timer (wait N µs to batch more) | Similar | Adds a fixed delay | Medium |

## Decision
- `TxLog` splits appending into `write` (ordered, in memory, returns an LSN) and `awaitDurable(lsn)`.
- The coordinator calls `write` under the stripes (fixes the order) and `awaitDurable` after releasing
  them. The commit point is the end of `awaitDurable`.
- `FileTxLog` buffers framed records in memory. One dedicated **flusher thread** drains the whole
  buffer whenever someone waits (one positional write, one `force`), then wakes the waiters. It is
  the only code that touches the channel after open, so interrupting an agent can never close the
  log. No file I/O happens under the lock, so writers keep filling the next batch.
- `sync()` flushes everything written; vacuum calls it before deleting old versions, because a lost
  lazy `Applied` record must never point recovery at versions that no longer exist.
- Bookkeeping records are written lazily (no flush of their own); losing one only causes an
  idempotent replay.

## Consequences
- ✅ Measured on the benchmark machine: 648 → 5,926 durable commits/s, p99 95 ms → 1.8 ms, 4
  commits per flush with 8 threads (16 per flush with 32).
- ✅ Stripes are held for microseconds, never across disk I/O.
- ⚠️ A transaction may validate against an index entry whose record is not yet durable. If the
  process crashes before the flush, both are lost together, which is consistent. If a flush *fails*,
  the log turns sticky-failed and the coordinator halts (fail-stop); the transaction is `IN_DOUBT`
  until recovery reads the log.
- ⚠️ Bookkeeping records can be lost in a crash, so recovery may re-apply, re-deliver (same
  idempotency key) or re-compensate. Every one of those operations is idempotent by contract.
