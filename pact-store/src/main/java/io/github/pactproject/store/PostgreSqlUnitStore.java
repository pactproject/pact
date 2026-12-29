package io.github.pactproject.store;

import io.github.pactproject.core.api.Checkpoint;
import io.github.pactproject.core.api.StoreException;
import io.github.pactproject.core.api.StoredState;
import io.github.pactproject.core.api.UnitStore;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Each call is a single auto-committed PostgreSQL statement. */
public final class PostgreSqlUnitStore implements UnitStore {
    private final DataSource dataSource;

    public PostgreSqlUnitStore(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource);
    }

    @Override public Map<String, Binding> bindings(String instance) throws StoreException {
        return query("SELECT backend_id, backend_type, scope_id FROM pact_store.backend WHERE instance_id = ?", rows -> {
            var result = new HashMap<String, Binding>();
            while (rows.next()) {
                result.put(rows.getString(1), new Binding(rows.getString(2), rows.getString(3)));
            }
            return Map.copyOf(result);
        }, instance);
    }

    @Override public void bind(String instance, String backend, Binding binding) throws StoreException {
        boolean inserted = query("""
                INSERT INTO pact_store.backend (instance_id, backend_id, backend_type, scope_id)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING RETURNING backend_id
                """, ResultSet::next, instance, backend, binding.type(), binding.scope());
        if (!inserted && !binding.equals(bindings(instance).get(backend))) {
            throw new StoreException("Backend scope conflict");
        }
    }

    @Override
    public Map<String, Checkpoint> load(String instanceId, String backendId) throws StoreException {
        return query("""
                SELECT unit_id, revision, backend_type, format_version, state
                FROM pact_store.unit_state
                WHERE instance_id = ? AND backend_id = ?
                """, rows -> {
            var result = new HashMap<String, Checkpoint>();
            while (rows.next()) {
                var checkpoint = new Checkpoint(rows.getLong("revision"),
                        new StoredState(rows.getString("backend_type"), rows.getInt("format_version"), rows.getString("state")));
                if (result.put(rows.getString("unit_id"), checkpoint) != null) {
                    throw new IllegalStateException("Duplicate checkpoint");
                }
            }
            return Map.copyOf(result);
        }, instanceId, backendId);
    }

    @Override public long put(String instanceId, String backendId, String unitId, long expectedRevision,
                              StoredState state) throws StoreException {
        if (expectedRevision == 0) {
            return mutate("""
                    INSERT INTO pact_store.unit_state
                        (instance_id, backend_id, unit_id, backend_type, format_version, state)
                    SELECT instance_id, backend_id, ?, backend_type, ?, CAST(? AS json)
                    FROM pact_store.backend WHERE instance_id = ? AND backend_id = ? AND backend_type = ?
                    ON CONFLICT (instance_id, backend_id, unit_id) DO NOTHING RETURNING revision
                    """, unitId, state.version(), state.json(), instanceId, backendId, state.backendType());
        }
        return mutate("""
                UPDATE pact_store.unit_state SET state = CAST(? AS json), revision = DEFAULT
                WHERE instance_id = ? AND backend_id = ? AND unit_id = ? AND revision = ?
                  AND backend_type = ? AND format_version = ? RETURNING revision
                """, state.json(), instanceId, backendId, unitId, expectedRevision, state.backendType(), state.version());
    }

    @Override
    public void release(String instanceId, String backendId, String unitId, long revision) throws StoreException {
        mutate("""
                DELETE FROM pact_store.unit_state
                WHERE instance_id = ? AND backend_id = ? AND unit_id = ? AND revision = ?
                RETURNING revision
                """, instanceId, backendId, unitId, revision);
    }

    private long mutate(String sql, Object... parameters) throws StoreException {
        Long revision = query(sql, rows -> rows.next() ? rows.getLong(1) : null, parameters);
        if (revision == null) {
            throw new StoreException("Checkpoint conflict: check revision, backend type and format version");
        }
        return revision;
    }

    @FunctionalInterface
    private interface Reader<T> {
        T read(ResultSet rows) throws SQLException;
    }

    private <T> T query(String sql, Reader<T> reader, Object... parameters) throws StoreException {
        try (var connection = dataSource.getConnection()) {
            if (!connection.getAutoCommit()) {
                throw new SQLException("Auto-commit required", "25000");
            }
            try (var statement = connection.prepareStatement(sql)) {
                for (int i = 0; i < parameters.length; i++) {
                    statement.setObject(i + 1, Objects.requireNonNull(parameters[i]));
                }
                try (var rows = statement.executeQuery()) {
                    return reader.read(rows);
                }
            }
        } catch (SQLException failure) {
            // PostgreSQL diagnostics and chained exceptions can include the entire payload.
            String code = failure.getSQLState();
            String suffix = code != null && code.matches("[A-Z0-9]{5}") ? " (SQLSTATE " + code + ")" : "";
            throw new StoreException("PostgreSQL checkpoint operation failed" + suffix);
        } catch (RuntimeException failure) {
            throw new StoreException("Invalid checkpoint or JDBC failure");
        }
    }
}
