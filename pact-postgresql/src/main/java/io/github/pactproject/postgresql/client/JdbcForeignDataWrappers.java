package io.github.pactproject.postgresql.client;

import io.github.pactproject.postgresql.api.ForeignServerWriteProgress;
import io.github.pactproject.postgresql.model.ForeignDataWrapperScope;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;

/** Exact foreign-data-wrapper USAGE ACL operations. */
final class JdbcForeignDataWrappers {
    private JdbcForeignDataWrappers() { }

    static void validate(Connection connection, Set<ForeignDataWrapperScope> usages,
            Set<ForeignDataWrapperScope> scope, Set<String> ensuredRoles,
            ForeignServerWriteProgress progress) throws SQLException {
        String database = currentDatabase(connection);
        for (ForeignDataWrapperScope target : scope.stream().filter(value -> database.equals(value.database())).toList()) {
            observeReferences(connection, target, progress, ensuredRoles.contains(target.role()), usages.contains(target));
        }
    }

    static void synchronize(Connection connection, String database, Set<ForeignDataWrapperScope> scope,
            Set<ForeignDataWrapperScope> usages, ForeignServerWriteProgress progress) throws SQLException {
        for (ForeignDataWrapperScope target : scope.stream().filter(value -> database.equals(value.database()))
                .sorted(java.util.Comparator.comparing(ForeignDataWrapperScope::foreignDataWrapper)
                        .thenComparing(ForeignDataWrapperScope::role)).toList()) {
            boolean desired = usages.contains(target);
            if (!observeReferences(connection, target, progress, false, desired)) continue;
            progress.wrapperScopeAttempted(target);
            synchronizeUsage(connection, target, desired);
        }
    }

    private static boolean observeReferences(Connection connection, ForeignDataWrapperScope scope,
            ForeignServerWriteProgress progress, boolean ensureRole, boolean required) throws SQLException {
        String sql = """
                SELECT f.oid, r.oid
                FROM (VALUES (1)) AS seed(i)
                LEFT JOIN pg_catalog.pg_foreign_data_wrapper f ON f.fdwname::text = ?
                LEFT JOIN pg_catalog.pg_roles r ON r.rolname::text = ?
                """;
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, scope.foreignDataWrapper());
            query.setString(2, scope.role());
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Incomplete PostgreSQL foreign-data-wrapper catalog");
                long wrapperOid = rows.getLong(1);
                long roleOid = rows.getLong(2);
                if (rows.next()) throw new SQLException("Ambiguous PostgreSQL foreign-data-wrapper reference: " + scope);
                if (required && (wrapperOid == 0 || roleOid == 0 && !ensureRole)) {
                    throw new SQLException("Missing PostgreSQL foreign-data wrapper or local role: " + scope);
                }
                progress.wrapperReferenceObserved(scope, wrapperOid, roleOid, ensureRole, required);
                return wrapperOid != 0 && roleOid != 0;
            }
        }
    }

    private static void synchronizeUsage(Connection connection, ForeignDataWrapperScope scope, boolean desired)
            throws SQLException {
        if (isWrapperOwner(connection, scope)) return;
        String wrapper = JdbcPostgreSqlClient.quoteIdentifier(scope.foreignDataWrapper());
        String role = JdbcPostgreSqlClient.quoteIdentifier(scope.role());
        Map<String, Boolean> grantors = usageGrantors(connection, scope);
        for (var entry : grantors.entrySet()) {
            if (desired && !entry.getValue()) continue;
            execute(connection, "SET LOCAL ROLE " + JdbcPostgreSqlClient.quoteIdentifier(entry.getKey()));
            String privilege = desired ? "GRANT OPTION FOR USAGE" : "USAGE";
            execute(connection, "REVOKE " + privilege + " ON FOREIGN DATA WRAPPER " + wrapper + " FROM " + role + " RESTRICT");
            execute(connection, "RESET ROLE");
        }
        if (desired && grantors.isEmpty()) {
            execute(connection, "GRANT USAGE ON FOREIGN DATA WRAPPER " + wrapper + " TO " + role);
        }
        var actual = usageGrantors(connection, scope);
        if (desired == actual.isEmpty() || actual.containsValue(true)) {
            throw new SQLException("PostgreSQL foreign-data-wrapper USAGE verification failed for " + scope);
        }
    }

    private static Map<String, Boolean> usageGrantors(Connection connection, ForeignDataWrapperScope scope) throws SQLException {
        String sql = """
                SELECT grantor.rolname, acl.is_grantable
                FROM pg_catalog.pg_foreign_data_wrapper f
                CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(f.fdwacl,
                    pg_catalog.acldefault('F', f.fdwowner))) acl
                JOIN pg_catalog.pg_roles grantor ON grantor.oid = acl.grantor
                JOIN pg_catalog.pg_roles grantee ON grantee.oid = acl.grantee
                WHERE f.fdwname = ? AND grantee.rolname = ? AND acl.privilege_type = 'USAGE'
                """;
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, scope.foreignDataWrapper());
            query.setString(2, scope.role());
            try (var rows = query.executeQuery()) {
                Map<String, Boolean> result = new java.util.TreeMap<>();
                while (rows.next()) {
                    String grantor = rows.getString(1);
                    boolean grantable = rows.getBoolean(2);
                    if (rows.wasNull() || grantor == null || result.put(grantor, grantable) != null) {
                        throw new SQLException("Malformed PostgreSQL foreign-data-wrapper ACL catalog");
                    }
                }
                return result;
            }
        }
    }

    private static boolean isWrapperOwner(Connection connection, ForeignDataWrapperScope scope) throws SQLException {
        String sql = "SELECT f.fdwowner = r.oid FROM pg_catalog.pg_foreign_data_wrapper AS f "
                + "JOIN pg_catalog.pg_roles AS r ON r.rolname = ? WHERE f.fdwname = ?";
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, scope.role()); query.setString(2, scope.foreignDataWrapper());
            try (var rows = query.executeQuery()) {
                if (!rows.next()) return false;
                boolean owner = rows.getBoolean(1);
                if (rows.wasNull() || rows.next()) throw new SQLException("Malformed PostgreSQL foreign-data-wrapper owner catalog");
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
