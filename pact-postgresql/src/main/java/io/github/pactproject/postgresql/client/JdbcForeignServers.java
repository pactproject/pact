package io.github.pactproject.postgresql.client;

import io.github.pactproject.postgresql.api.ForeignServerWriteProgress;
import io.github.pactproject.postgresql.model.ForeignServerScope;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;

/** Exact foreign-server USAGE ACL operations. User mappings are outside PACT's scope. */
final class JdbcForeignServers {
    private JdbcForeignServers() { }

    static void validate(Connection connection, Set<ForeignServerScope> usages,
            Set<ForeignServerScope> scope, Set<String> ensuredRoles,
            ForeignServerWriteProgress progress) throws SQLException {
        String database = currentDatabase(connection);
        for (ForeignServerScope target : scope.stream().filter(value -> database.equals(value.database())).toList()) {
            boolean required = usages.contains(target);
            observeReferences(connection, target, progress, ensuredRoles.contains(target.role()), required);
        }
    }

    static void synchronize(Connection connection, String database, Set<ForeignServerScope> transitionScope,
            Set<ForeignServerScope> desiredUsages, ForeignServerWriteProgress progress) throws SQLException {
        for (ForeignServerScope scope : transitionScope.stream().filter(value -> database.equals(value.database()))
                .sorted(java.util.Comparator.comparing(ForeignServerScope::foreignServer)
                        .thenComparing(ForeignServerScope::role)).toList()) {
            boolean desired = desiredUsages.contains(scope);
            if (!observeReferences(connection, scope, progress, false, desired)) continue;
            synchronizeUsage(connection, scope, desired);
            progress.scopeAttempted(scope);
        }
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
                CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(s.srvacl,
                    pg_catalog.acldefault('F', s.srvowner))) acl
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

    private static String currentDatabase(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT current_database()")) {
            if (!rows.next()) throw new SQLException("PostgreSQL did not return the current database name");
            String database = rows.getString(1);
            if (database == null || database.isBlank() || rows.next()) throw new SQLException("Malformed PostgreSQL current database name");
            return database;
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) { statement.execute(sql); }
    }
}
