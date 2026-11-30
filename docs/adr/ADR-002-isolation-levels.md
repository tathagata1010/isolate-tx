# ADR-002 · Isolation levels: SNAPSHOT by default, SERIALIZABLE on request

**Status:** Accepted · **Requirements:** FR-4…FR-6

## Context
Stronger isolation means more aborts. For agents, every abort throws away paid tokens. Different
agent tasks need different guarantees: a counter needs protection from lost updates, an on-call
roster needs protection from write skew, a reporting agent needs neither.

## Options
| Level | Prevents | Validation at commit | Abort rate |
|---|---|---|---|
| `READ_COMMITTED` | Dirty reads only | None (last writer wins) | Zero |
| `SNAPSHOT` | + lost updates, non-repeatable reads | Write set vs. newer commits (first committer wins) | Low |
| `SERIALIZABLE` | + write skew | Read set **and** write set vs. newer commits (backward OCC) | Higher |

## Decision
Per-transaction choice, default `SNAPSHOT`. `SERIALIZABLE` is implemented as backward optimistic
validation over the read set: if anything the transaction read has a newer committed version, the
transaction aborts. That makes every committed update transaction equivalent to running atomically
at its commit timestamp, so the history is serializable in commit order. Read-only transactions
commit for free because they read one consistent snapshot.

## Consequences
- ✅ Callers pay for strength only where they need it. The benchmark shows the cost.
- ⚠️ `SERIALIZABLE` here is stricter than PostgreSQL's SSI (it aborts on any read-write conflict,
  not only dangerous structures). Simpler and provably correct; may abort more. SSI is a future option.
- ⚠️ Per-key only: predicate/range phantoms are out of scope in phase 1.
