# ADR-007 · A durable commit never fails: background reconciliation

**Status:** Accepted · **Requirements:** FR-2, FR-11, FR-17

## Context
In the first version, if applying a committed write failed after a few in-line retries (a resource
briefly down), `commit()` threw an exception and the commit's timestamp stayed "in flight" until the
next restart. The production audit found two consequences:

1. The agent was told its **durable** commit failed, so it typically retried it and did the work twice.
2. The safe snapshot watermark froze for the life of the process. Every new snapshot sat below the
   stuck commit, so every later read-modify-write on those keys aborted forever (a livelock), and
   vacuum stopped.

## Options
| Option | Agent sees | System behaviour |
|---|---|---|
| Throw after the commit point (v1) | A false failure | Frozen watermark until restart |
| Block `commit()` until the resource is back | A hang | Threads pile up during outages |
| **Return a result with pending flags; finish in the background** (chosen) | The truth: committed, some work pending | Watermark advances as soon as the apply succeeds |

## Decision
- After the commit record is durable, `commit()` never throws. `CommitResult.applyPending` and
  `pendingEffects` report what is still being finished.
- `CommitFinalizer` tries in-line first (short `RetryPolicy.INLINE`). Anything left goes to the
  `Reconciler`: one background thread, exponential backoff, keeps going until it succeeds, the
  coordinator is fenced, or it is closed.
- The same finalizer runs during recovery, so startup also never fails because a resource is down.
- Failing compensations follow the same path; the `Aborted` record is written only when all succeed.

## Consequences
- ✅ No false failures, no double work, no permanent snapshot freeze.
- ✅ One code path for "finish a commit" (commit and recovery).
- ⚠️ While a resource is down, snapshots still cannot pass the unapplied commit (that is what keeps
  snapshot isolation correct). Readers keep working on slightly older data; `inFlightCommits()` and the
  `deferred` metric make the situation visible.
- ⚠️ Background work is lost if the process dies; recovery picks it up from the log.
