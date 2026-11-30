# ADR-001 · Commit protocol: buffered writes, log commit point, sagas and outbox

**Status:** Accepted · **Requirements:** FR-2, FR-9…FR-12, FR-16

## Context
Agents change external systems that usually have no transactions and no "prepare" step.
A commit must still be all-or-nothing, survive crashes, and never fire an irreversible effect for
work that is later rolled back.

## Options
| Option | Atomic? | Blocks on coordinator crash? | Needs adapter support |
|---|---|---|---|
| **A. Two-phase commit** | Yes | **Yes**: participants stay locked in "prepared" until the coordinator returns | `prepare` / `commit` / `rollback` on every system |
| **B. Pure sagas** | No (intermediate states are visible) | No | Compensation per step |
| **C. Buffered writes + log commit point + sagas + outbox** (chosen) | Yes for writes; sagas only for effects that must run early | No: the log decides, recovery finishes | Versioned read + idempotent fenced write |

## Decision
Option C. Writes are buffered and applied only after a `Committed` record is durable. Effects that
must run early are saga steps with write-ahead intent records. Irreversible effects go to an outbox.

## Consequences
- ✅ Works on almost any system that can store a version number.
- ✅ No blocking: any coordinator can finish a committed transaction from the log.
- ⚠️ Writes become visible slightly *after* commit (apply step); the watermark hides this from readers.
- ⚠️ Compensations and effect handlers must be idempotent.
- ⚠️ The log flush is on the critical path; group commit shares it between concurrent commits
  ([ADR-006](ADR-006-group-commit.md)).
