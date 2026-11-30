# Keeping agent data in your SQL database

`isolate-jdbc` stores one namespace of versioned resources in any JDBC database, so agent state lives
next to the rest of your data, gets your backups, and survives restarts. It has no runtime
dependencies; you bring the driver you already use.

```xml
<dependency>
  <groupId>io.github.tathagata1010</groupId>
  <artifactId>isolate-jdbc</artifactId>
  <version>0.1.0</version>
</dependency>
```

```java
DataSource ds = /* your pool, e.g. HikariCP */;
JdbcResourceAdapter tickets = new JdbcResourceAdapter(ds, "tickets");
tickets.createSchema("TEXT");               // or run the DDL below with Flyway / Liquibase

try (Isolate isolate = Isolate.builder()
        .log(new FileTxLog(Path.of("data/isolate.log"), true))
        .adapter(tickets)
        .build()) {
    isolate.run(TxOptions.serializable("triage-agent"), tx -> {
        String status = tx.read(ResourceKey.of("tickets", "T-42")).orElse("new");
        tx.write(ResourceKey.of("tickets", "T-42"), "triaged");
        return null;
    });
}
```

## Schema

PostgreSQL shown; use `LONGTEXT` on MySQL, `CLOB` on H2 and Oracle, `NVARCHAR(MAX)` on SQL Server.

```sql
CREATE TABLE isolate_versions (
  namespace  VARCHAR(255) NOT NULL,
  id         VARCHAR(512) NOT NULL,
  commit_ts  BIGINT       NOT NULL,
  tx_id      BIGINT       NOT NULL,
  val        TEXT,
  deleted    BOOLEAN      NOT NULL,
  PRIMARY KEY (namespace, id, commit_ts)
);

CREATE TABLE isolate_fence (
  namespace  VARCHAR(255) NOT NULL PRIMARY KEY,
  epoch      BIGINT       NOT NULL
);
```

Change the `isolate_` prefix with `new JdbcResourceAdapter(ds, "tickets", "agents_")`.

## How it keeps the guarantees

| Guarantee | How |
|---|---|
| Snapshot reads | Newest row with `commit_ts <= snapshot`, deletions included as tombstones. Uses `setMaxRows(1)`, not `LIMIT`, so the SQL is the same on every database |
| Fencing | Each apply runs in one database transaction that first runs `UPDATE isolate_fence SET epoch = ? WHERE namespace = ? AND epoch <= ?`. Zero rows means a newer coordinator already wrote: the stale one gets `FencedException` and its write is rolled back |
| Idempotent replay | After a crash the coordinator re-applies committed writes; a row with the same `(id, commit_ts)` from the same transaction is skipped |
| Vacuum | Old versions no snapshot can read are deleted in two portable statements (MySQL forbids a correlated `DELETE` on the same table) |

## Trade-offs

- **Applies are serialized per namespace** by the fence row lock. That is what makes fencing a single
  conditional write. If one namespace becomes the bottleneck, split it (`tickets-eu`, `tickets-us`).
- **Reads hit the database.** Each first read of a key in a transaction is one indexed query.
- **Don't write to these tables yourself.** Changes that bypass Isolate are invisible to conflict
  detection. Read them freely (reporting, BI): the newest non-deleted row per `(namespace, id)` is the
  current value.

Tested on H2 in CI (`JdbcResourceAdapterTest`, including an 8-agent lost-update run and a coordinator
restart). The SQL is written for PostgreSQL, MySQL 8, MariaDB, SQL Server and Oracle, but those are not
in CI yet.
