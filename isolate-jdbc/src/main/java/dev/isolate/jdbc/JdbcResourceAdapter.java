package dev.isolate.jdbc;

import dev.isolate.api.FencedException;
import dev.isolate.resource.ResourceAdapter;
import dev.isolate.resource.ResourceKey;
import dev.isolate.resource.Versioned;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Keeps one namespace of versioned resources in a SQL database, so agent state survives restarts and
 * lives next to the rest of your data. Works with any JDBC database; tested on H2 and written in
 * portable SQL for PostgreSQL, MySQL 8, MariaDB, SQL Server and Oracle.
 *
 * <p>Two tables (names are prefixed, default {@code isolate_}):
 * <pre>
 *   isolate_versions (namespace, id, commit_ts, tx_id, val, deleted)   PRIMARY KEY (namespace, id, commit_ts)
 *   isolate_fence    (namespace, epoch)                                 PRIMARY KEY (namespace)
 * </pre>
 * Create them with {@link #createSchema()} or with your migration tool (DDL in docs/jdbc.md).
 *
 * <p>How it meets the {@link ResourceAdapter} contract:
 * <ul>
 *   <li><b>Versioned reads:</b> newest row with {@code commit_ts <= snapshot}, tombstones included. Uses
 *       {@code setMaxRows(1)} instead of {@code LIMIT}/{@code FETCH FIRST}, which differ between databases.</li>
 *   <li><b>Fenced writes:</b> each apply runs in one database transaction that first runs
 *       {@code UPDATE isolate_fence SET epoch = ? WHERE namespace = ? AND epoch <= ?}. Zero rows updated
 *       means a newer coordinator already wrote here, so the stale one gets a {@link FencedException}.
 *       The row lock also serializes applies per namespace, like a conditional write.</li>
 *   <li><b>Idempotent writes:</b> a replayed {@code (id, commit_ts)} from the same transaction is found
 *       and skipped; one from a different transaction is a bug and fails loudly.</li>
 * </ul>
 */
public final class JdbcResourceAdapter implements ResourceAdapter {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,40}");

    private final DataSource dataSource;
    private final String namespace;
    private final String versions;
    private final String fence;

    /**
     * @param dataSource  connection source (use a pool such as HikariCP in production)
     * @param namespace   the namespace this adapter serves, e.g. {@code tickets}
     * @param tablePrefix prefix for the two tables, e.g. {@code isolate_}
     */
    public JdbcResourceAdapter(DataSource dataSource, String namespace, String tablePrefix) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.namespace = ResourceKey.of(namespace, "_").namespace(); // reuse namespace validation
        if (!IDENTIFIER.matcher(Objects.requireNonNull(tablePrefix, "tablePrefix")).matches()) {
            throw new IllegalArgumentException("tablePrefix must be a plain SQL identifier, got: " + tablePrefix);
        }
        this.versions = tablePrefix + "versions";
        this.fence = tablePrefix + "fence";
    }

    public JdbcResourceAdapter(DataSource dataSource, String namespace) {
        this(dataSource, namespace, "isolate_");
    }

    @Override
    public String namespace() {
        return namespace;
    }

    /**
     * Creates the two tables if they do not exist.
     *
     * @param valueType the column type for values: {@code TEXT} (PostgreSQL), {@code LONGTEXT} (MySQL),
     *                  {@code CLOB} (H2, Oracle), {@code NVARCHAR(MAX)} (SQL Server)
     */
    public void createSchema(String valueType) {
        if (!Pattern.matches("[A-Za-z_ ()0-9]{1,40}", valueType)) {
            throw new IllegalArgumentException("unexpected value type: " + valueType);
        }
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS " + versions + " ("
                    + "namespace VARCHAR(255) NOT NULL, id VARCHAR(512) NOT NULL, commit_ts BIGINT NOT NULL, "
                    + "tx_id BIGINT NOT NULL, val " + valueType + ", deleted BOOLEAN NOT NULL, "
                    + "PRIMARY KEY (namespace, id, commit_ts))");
            s.execute("CREATE TABLE IF NOT EXISTS " + fence + " ("
                    + "namespace VARCHAR(255) NOT NULL PRIMARY KEY, epoch BIGINT NOT NULL)");
        } catch (SQLException e) {
            throw new IllegalStateException("could not create Isolate tables", e);
        }
    }

    @Override
    public Optional<Versioned> readAt(String id, long snapshotTs) {
        String sql = "SELECT commit_ts, tx_id, val, deleted FROM " + versions
                + " WHERE namespace = ? AND id = ? AND commit_ts <= ? ORDER BY commit_ts DESC";
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setMaxRows(1);
            ps.setString(1, namespace);
            ps.setString(2, id);
            ps.setLong(3, snapshotTs);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                String value = rs.getBoolean(4) ? null : rs.getString(3);
                return Optional.of(new Versioned(value, rs.getLong(1), rs.getLong(2)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("read of " + namespace + "/" + id + " failed", e);
        }
    }

    @Override
    public void apply(String id, String value, long commitTs, long txId, long epoch) {
        try (Connection c = dataSource.getConnection()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                checkFence(c, epoch);
                insertVersion(c, id, value, commitTs, txId);
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            // Transient by contract: the engine retries, in the background if needed.
            throw new IllegalStateException("apply of " + namespace + "/" + id + " failed", e);
        }
    }

    /** Raises the namespace's epoch, or fails if a newer coordinator already wrote here. */
    private void checkFence(Connection c, long epoch) throws SQLException {
        try (PreparedStatement up = c.prepareStatement(
                "UPDATE " + fence + " SET epoch = ? WHERE namespace = ? AND epoch <= ?")) {
            up.setLong(1, epoch);
            up.setString(2, namespace);
            up.setLong(3, epoch);
            if (up.executeUpdate() == 1) {
                return;
            }
        }
        Long current = currentEpoch(c);
        if (current == null) { // first write ever to this namespace
            try (PreparedStatement ins = c.prepareStatement("INSERT INTO " + fence + " (namespace, epoch) VALUES (?, ?)")) {
                ins.setString(1, namespace);
                ins.setLong(2, epoch);
                ins.executeUpdate();
                return;
            }
            // A concurrent first insert fails with a duplicate key; the whole apply is rolled back and the
            // engine retries it, and the retry takes the UPDATE path above.
        }
        throw new FencedException("jdbc adapter " + namespace, epoch, current);
    }

    private Long currentEpoch(Connection c) throws SQLException {
        try (PreparedStatement q = c.prepareStatement("SELECT epoch FROM " + fence + " WHERE namespace = ?")) {
            q.setString(1, namespace);
            try (ResultSet rs = q.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    /**
     * Check-then-insert is safe here: the fence row locked by {@link #checkFence} serializes every apply
     * to this namespace. Checking first (instead of catching a duplicate key) matters on PostgreSQL, where
     * a failed statement poisons the rest of the transaction.
     */
    private void insertVersion(Connection c, String id, String value, long commitTs, long txId) throws SQLException {
        Optional<Versioned> existing = readAtExactly(c, id, commitTs);
        if (existing.isPresent()) {
            if (existing.get().writerTxId() == txId) {
                return; // the same transaction replayed after a crash: idempotent
            }
            throw new IllegalStateException("two transactions wrote " + namespace + "/" + id + " at one timestamp");
        }
        String sql = "INSERT INTO " + versions + " (namespace, id, commit_ts, tx_id, val, deleted) VALUES (?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, namespace);
            ps.setString(2, id);
            ps.setLong(3, commitTs);
            ps.setLong(4, txId);
            ps.setString(5, value);
            ps.setBoolean(6, value == null);
            ps.executeUpdate();
        }
    }

    private Optional<Versioned> readAtExactly(Connection c, String id, long commitTs) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT tx_id, val, deleted FROM " + versions
                + " WHERE namespace = ? AND id = ? AND commit_ts = ?")) {
            ps.setString(1, namespace);
            ps.setString(2, id);
            ps.setLong(3, commitTs);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next()
                        ? Optional.of(new Versioned(rs.getBoolean(3) ? null : rs.getString(2), commitTs, rs.getLong(1)))
                        : Optional.empty();
            }
        }
    }

    /**
     * Deletes versions no snapshot at or after {@code horizonTs} can read: for each id, everything older
     * than its newest version at or below the horizon. Two portable statements instead of one correlated
     * DELETE, which MySQL does not allow on the same table.
     */
    @Override
    public void vacuum(long horizonTs) {
        String find = "SELECT id, MAX(commit_ts) FROM " + versions
                + " WHERE namespace = ? AND commit_ts <= ? GROUP BY id";
        String delete = "DELETE FROM " + versions + " WHERE namespace = ? AND id = ? AND commit_ts < ?";
        try (Connection c = dataSource.getConnection()) {
            List<Object[]> keep = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(find)) {
                ps.setString(1, namespace);
                ps.setLong(2, horizonTs);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        keep.add(new Object[]{rs.getString(1), rs.getLong(2)});
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(delete)) {
                for (Object[] k : keep) {
                    ps.setString(1, namespace);
                    ps.setString(2, (String) k[0]);
                    ps.setLong(3, (Long) k[1]);
                    ps.addBatch();
                }
                if (!keep.isEmpty()) {
                    ps.executeBatch();
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("vacuum of " + namespace + " failed", e);
        }
    }
}
