# ADR-004 · Timestamps: hybrid logical clocks

**Status:** Accepted · **Requirements:** FR-5, C-5

## Context
Snapshot reads and commit ordering need timestamps that only move forward, even when the wall clock
jumps backwards, and that still look like real time for debugging.

## Options
| Option | Pros | Cons |
|---|---|---|
| Central timestamp oracle (Percolator, TiDB) | Simple, total order | Extra network hop per transaction, single point of failure |
| TrueTime-style bounded clocks (Spanner) | External consistency | Needs special hardware or commit wait |
| Pure logical counter | Simple | Meaningless to humans, no relation to real time |
| **Hybrid logical clock** (chosen) | Monotonic, close to wall time, no extra hop, merges across nodes | Logical part can overflow under extreme bursts (handled by carrying into the physical part) |

## Decision
A 64-bit HLC: 48 bits of milliseconds, 16 bits logical counter. `now()` returns
`max(last + 1, wallClock << 16)`. `observe(remote)` merges timestamps from other nodes.

## Consequences
- ✅ Timestamps are readable (`toString` shows wall time + counter).
- ✅ Ready for phase 2 where shards exchange timestamps.
- ⚠️ Not externally consistent across shards without extra care (phase 3 concern).
