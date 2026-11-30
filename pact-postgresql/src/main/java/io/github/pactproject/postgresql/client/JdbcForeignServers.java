package io.github.pactproject.postgresql.client;

import io.github.pactproject.postgresql.model.ForeignServerMapping;
import io.github.pactproject.postgresql.model.ForeignServerScope;
import io.github.pactproject.postgresql.api.ForeignServerWriteProgress;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.Map;
import java.util.Set;

/** Exact foreign-server operations; declared previous/recovery state is the ownership record. */
final class JdbcForeignServers {
    private static final Logger log = LoggerFactory.getLogger(JdbcForeignServers.class);

    private JdbcForeignServers() { }

    static void validate(Connection connection, Set<ForeignServerMapping> mappings,
            Set<ForeignServerScope> usages, Set<ForeignServerScope> scope, Set<String> ensuredRoles,
            Set<ForeignServerMapping> knownOwnedMappings, ForeignServerWriteProgress progress) throws SQLException {
        String database = currentDatabase(connection);
        Set<ForeignServerMapping> knownHere = knownOwnedMappings.stream()
                .filter(value -> database.equals(value.database()))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        for (ForeignServerScope target : scope.stream().filter(value -> database.equals(value.database())).toList()) {
            boolean required = mappings.stream().anyMatch(m -> ForeignServerScope.of(m).equals(target))
                    || usages.contains(target);
            observeReferences(connection, target, progress, ensuredRoles.contains(target.role()), required);
        }
        for (ForeignServerMapping mapping : mappings) {
            Mapping actual = mapping(connection, mapping.foreignServer(), mapping.role());
            if (actual != null && !containsPair(knownHere, ForeignServerScope.of(mapping))) {
                throw new SQLException("PostgreSQL user mapping already exists outside the previously declared PACT scope: "
                        + mapping.database() + "/" + mapping.foreignServer() + "/" + mapping.role());
            }
            if (actual != null) validateKnownOptions(actual, knownHere, ForeignServerScope.of(mapping));
        }
        for (ForeignServerMapping owned : knownHere) {
            if (mappings.stream().anyMatch(value -> ForeignServerScope.of(value).equals(ForeignServerScope.of(owned)))) continue;
            Mapping actual = mapping(connection, owned.foreignServer(), owned.role());
            if (actual != null) validateKnownOptions(actual, knownHere, ForeignServerScope.of(owned));
        }

    }

    static Set<ForeignServerMapping> synchronize(Connection connection, String database, Set<ForeignServerScope> transitionScope,
            Set<ForeignServerMapping> desiredMappings, Set<ForeignServerScope> desiredUsages,
            Set<ForeignServerMapping> knownOwnedMappings, ForeignServerWriteProgress progress) throws SQLException {
        Set<ForeignServerMapping> knownHere = knownOwnedMappings.stream()
                .filter(value -> database.equals(value.database()))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        Map<ForeignServerScope, ForeignServerMapping> mappings = new HashMap<>();
        for (ForeignServerMapping mapping : desiredMappings) {
            if (!database.equals(mapping.database())) continue;
            ForeignServerScope key = ForeignServerScope.of(mapping);
            if (mappings.putIfAbsent(key, mapping) != null) {
                throw new SQLException("Duplicate desired PostgreSQL user mapping in " + key);
            }
        }
        Set<ForeignServerScope> usages = desiredUsages.stream().filter(value -> database.equals(value.database()))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());

        Set<ForeignServerMapping> pending = new HashSet<>();
        for (ForeignServerScope key : transitionScope.stream().filter(value -> database.equals(value.database()))
                .sorted(java.util.Comparator.comparing(ForeignServerScope::foreignServer)
                        .thenComparing(ForeignServerScope::role)).toList()) {
            ForeignServerMapping wanted = mappings.get(key);
            boolean usage = usages.contains(key);
            if (!observeReferences(connection, key, progress, false, wanted != null || usage)) continue;
            Mapping actual = wanted != null || containsPair(knownHere, key)
                    ? mapping(connection, key.foreignServer(), key.role()) : null;
            if (wanted == null) {
                if (actual != null && containsPair(knownHere, key)) {
                    validateKnownOptions(actual, knownHere, key);
                    knownHere.stream().filter(value -> ForeignServerScope.of(value).equals(key))
                            .forEach(pending::add);
                    execute(connection, "DROP USER MAPPING IF EXISTS FOR " + JdbcPostgreSqlClient.quoteIdentifier(key.role())
                            + " SERVER " + JdbcPostgreSqlClient.quoteIdentifier(key.foreignServer()));
                }
            } else {
                if (actual != null && !containsPair(knownHere, key)) {
                    throw new SQLException("PostgreSQL user mapping ownership changed before apply: " + key);
                }
                if (actual != null) validateKnownOptions(actual, knownHere, key);
                if (actual == null) {
                    pending.add(wanted);
                    execute(connection, "CREATE USER MAPPING FOR " + JdbcPostgreSqlClient.quoteIdentifier(key.role())
                            + " SERVER " + JdbcPostgreSqlClient.quoteIdentifier(key.foreignServer())
                            + " OPTIONS (user " + JdbcPostgreSqlClient.quoteLiteral(wanted.remoteUser()) + ")");
                } else if (!wanted.remoteUser().equals(actual.user())) {
                    pending.add(wanted);
                    execute(connection, "ALTER USER MAPPING FOR " + JdbcPostgreSqlClient.quoteIdentifier(key.role())
                            + " SERVER " + JdbcPostgreSqlClient.quoteIdentifier(key.foreignServer())
                            + " OPTIONS (SET user " + JdbcPostgreSqlClient.quoteLiteral(wanted.remoteUser()) + ")");
                }
            }
            synchronizeUsage(connection, key, usage);
        }
        return Set.copyOf(pending);
    }

    private static boolean observeReferences(Connection connection, ForeignServerScope scope,
            ForeignServerWriteProgress progress, boolean ensureRole, boolean required) throws SQLException {
        String sql = """
                SELECT s.oid, w.fdwname, r.oid
                FROM (VALUES (1)) AS seed(i)
                LEFT JOIN pg_catalog.pg_foreign_server s ON s.srvname::text = ?
                LEFT JOIN pg_catalog.pg_foreign_data_wrapper w ON w.oid = s.srvfdw
                LEFT JOIN pg_catalog.pg_roles r ON r.rolname::text = ?
                """;
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, scope.foreignServer());
            query.setString(2, scope.role());
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Incomplete PostgreSQL foreign-server catalog");
                long serverOid = rows.getLong(1);
                String wrapper = rows.getString(2);
                long roleOid = rows.getLong(3);
                if (rows.next()) throw new SQLException("Ambiguous PostgreSQL foreign-server reference: " + scope);
                if (serverOid != 0 && !"dblink_fdw".equals(wrapper)) {
                    throw new SQLException("Expected dblink_fdw on foreign server " + scope.foreignServer());
                }
                if (required && (serverOid == 0 || roleOid == 0 && !ensureRole)) {
                    throw new SQLException("Missing PostgreSQL foreign server or local role: " + scope);
                }
                progress.referenceObserved(scope, serverOid, roleOid, ensureRole, required);
                return serverOid != 0 && roleOid != 0;
            }
        }
    }

    private static void synchronizeUsage(Connection connection, ForeignServerScope scope, boolean desired)
            throws SQLException {
        if (isServerOwner(connection, scope)) return;
        String server = JdbcPostgreSqlClient.quoteIdentifier(scope.foreignServer());
        String role = JdbcPostgreSqlClient.quoteIdentifier(scope.role());
        Map<String, Boolean> grantors = usageGrantors(connection, scope);
        for (var entry : grantors.entrySet()) {
            if (desired && !entry.getValue()) continue;
            execute(connection, "SET LOCAL ROLE " + JdbcPostgreSqlClient.quoteIdentifier(entry.getKey()));
            String privilege = desired ? "GRANT OPTION FOR USAGE" : "USAGE";
            execute(connection, "REVOKE " + privilege + " ON FOREIGN SERVER " + server + " FROM " + role + " RESTRICT");
            execute(connection, "RESET ROLE");
        }
        if (desired && grantors.isEmpty()) {
            execute(connection, "GRANT USAGE ON FOREIGN SERVER " + server + " TO " + role);
        }
        var actual = usageGrantors(connection, scope);
        if (desired == actual.isEmpty() || actual.containsValue(true)) {
            throw new SQLException("PostgreSQL foreign-server USAGE verification failed for " + scope);
        }
    }

    private static Map<String, Boolean> usageGrantors(Connection connection, ForeignServerScope scope) throws SQLException {
        String sql = """
                SELECT grantor.rolname, acl.is_grantable
                FROM pg_catalog.pg_foreign_server s
                CROSS JOIN LATERAL pg_catalog.aclexplode(s.srvacl) acl
                JOIN pg_catalog.pg_roles grantor ON grantor.oid = acl.grantor
                JOIN pg_catalog.pg_roles grantee ON grantee.oid = acl.grantee
                WHERE s.srvname = ? AND grantee.rolname = ? AND acl.privilege_type = 'USAGE'
                """;
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, scope.foreignServer());
            query.setString(2, scope.role());
            try (var rows = query.executeQuery()) {
                Map<String, Boolean> result = new java.util.TreeMap<>();
                while (rows.next()) {
                    String grantor = rows.getString(1);
                    boolean grantable = rows.getBoolean(2);
                    if (rows.wasNull() || grantor == null || result.put(grantor, grantable) != null) {
                        throw new SQLException("Malformed PostgreSQL foreign-server ACL catalog");
                    }
                }
                return result;
            }
        }
    }

    private static boolean isServerOwner(Connection connection, ForeignServerScope scope) throws SQLException {
        String sql = "SELECT s.srvowner = r.oid FROM pg_catalog.pg_foreign_server AS s "
                + "JOIN pg_catalog.pg_roles AS r ON r.rolname = ? WHERE s.srvname = ?";
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, scope.role()); query.setString(2, scope.foreignServer());
            try (var rows = query.executeQuery()) {
                if (!rows.next()) return false;
                boolean owner = rows.getBoolean(1);
                if (rows.wasNull() || rows.next()) throw new SQLException("Malformed PostgreSQL foreign-server owner catalog");
                return owner;
            }
        }
    }

    private static Mapping mapping(Connection connection, String server, String role) throws SQLException {
        String sql = "SELECT m.oid, cardinality(COALESCE(m.umoptions, ARRAY[]::text[])), "
                + "(SELECT substring(opts.option FROM position('=' IN opts.option) + 1) "
                + "FROM unnest(m.umoptions) AS opts(option) WHERE split_part(opts.option, '=', 1) = 'user' LIMIT 1), "
                + "EXISTS (SELECT 1 FROM unnest(m.umoptions) AS opts(option) WHERE split_part(opts.option, '=', 1) <> 'user') "
                + "FROM pg_catalog.pg_user_mapping AS m "
                + "JOIN pg_catalog.pg_foreign_server AS s ON s.oid = m.umserver "
                + "JOIN pg_catalog.pg_roles AS r ON r.oid = m.umuser "
                + "WHERE s.srvname = ? AND r.rolname = ?";
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, server); query.setString(2, role);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) return null;
                long oid = rows.getLong(1);
                if (rows.wasNull() || oid <= 0) throw new SQLException("Malformed PostgreSQL user mapping catalog");
                int optionCount = rows.getInt(2);
                if (rows.wasNull() || optionCount < 0) throw new SQLException("Malformed PostgreSQL user mapping option count");
                String user = rows.getString(3);

                boolean otherOptions = rows.getBoolean(4);
                if (rows.wasNull()) throw new SQLException("Malformed PostgreSQL user mapping option state");
                if (rows.next()) throw new SQLException("Ambiguous PostgreSQL user mapping for " + server + "/" + role);
                return new Mapping(optionCount, user, otherOptions);
            }
        }
    }

    private static String currentDatabase(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT current_database()")) {
            if (!rows.next()) throw new SQLException("PostgreSQL did not return the current database name");
            String database = rows.getString(1);
            if (database == null || database.isBlank() || rows.next()) throw new SQLException("Malformed PostgreSQL current database name");
            return database;
        }
    }

    private static boolean containsPair(Set<ForeignServerMapping> mappings, ForeignServerScope target) {
        return mappings.stream().anyMatch(value -> ForeignServerScope.of(value).equals(target));
    }

    private static void validateKnownOptions(Mapping actual, Set<ForeignServerMapping> known,
            ForeignServerScope target) throws SQLException {
        if (actual.optionCount() != 1 || actual.otherOptions() || known.stream()
                .filter(value -> ForeignServerScope.of(value).equals(target))
                .noneMatch(value -> value.remoteUser().equals(actual.user()))) {
            throw new SQLException("PostgreSQL user mapping has options outside its declared remoteUser; refusing to retain or remove unmanaged options");
        }
    }
    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
            log.debug("database={} action=foreign_server_sql sql={}", connection.getCatalog(), sql);
        }
    }
    private record Mapping(int optionCount, String user, boolean otherOptions) { }
}
