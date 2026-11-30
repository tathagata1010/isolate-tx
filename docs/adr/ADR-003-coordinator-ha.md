# ADR-003 · Coordinator high availability: lease + epoch fencing now, Raft later

**Status:** Accepted · **Requirements:** FR-17, FR-18, NFR-6

## Context
Exactly one coordinator may decide commits for a set of keys. Process pauses (GC, VM migration)
can make an old leader believe it is still in charge. Two deciders would break every guarantee.

## Options
| Option | Safety | Availability | Operational cost |
|---|---|---|---|
| **Lease + epoch fencing** (chosen for phase 1) | Safe if *destinations* check the epoch | Failover after lease expiry | Low |
| **Raft-replicated log** | Safe by consensus | Automatic, sub-second failover, survives disk loss | High: 3+ nodes, membership changes, snapshots |
| Lease without fencing | **Unsafe**: a paused leader can wake up and write | - | Low |

## Decision
Phase 1 uses a lease manager that hands out a strictly increasing **epoch**. Every log append and
every adapter write carries it; the log and adapters reject anything older than the highest epoch
they have seen. A new leader appends an `EpochStarted` record **before** it reads the log, so a
zombie is fenced before recovery starts.

Raft arrives in phase 2 as another `TxLog` implementation. The coordinator code does not change.

## Consequences
- ✅ Safety does not depend on clocks or on the zombie noticing it lost the lease.
- ⚠️ Availability depends on lease TTL until Raft lands.
- ⚠️ Adapters must support a conditional "epoch ≥ last seen" write. Most stores can do this with a
  version column or a conditional update.
