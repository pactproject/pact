package io.github.pactproject.postgresql.client;

import io.github.pactproject.api.Identity;
import io.github.pactproject.postgresql.model.*;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Exact, read-only references; no grants, passwords or accounts are changed here. */
final class JdbcReferences {
    private JdbcReferences() { }

    static final class MissingRole extends SQLException {
        final String role;

        MissingRole(String role) {
            super("PostgreSQL reference does not exist: role '" + role + "'");
            this.role = role;
        }
    }

    static void identities(Connection connection, Set<Identity> identities) throws SQLException {
        identityLogins(connection, identities, false);
    }

    static Map<String, Boolean> identityLogins(Connection connection, Set<Identity> identities, boolean preview)
            throws SQLException {
        Map<String, Boolean> logins = new HashMap<>();
        for (Identity identity : identities.stream().sorted(java.util.Comparator.comparing(Identity::principal)).toList()) {
            if (!preview && identity.passwordSource() != null && identity.password() == null) {
                throw new SQLException("Password Secret was not resolved for PostgreSQL role '" + identity.principal() + "'");
            }
            try (var query = connection.prepareStatement("SELECT oid, rolcanlogin FROM pg_catalog.pg_roles WHERE rolname = ?")) {
                query.setString(1, identity.principal());
                try (var rows = query.executeQuery()) {
                    if (!rows.next()) {
                        if (identity.ensure()) continue;
                        throw new SQLException("PostgreSQL role does not exist: " + identity.principal());
                    }
                    long oid = rows.getLong(1);
                    if (rows.wasNull() || oid <= 0) throw new SQLException("Malformed PostgreSQL role identity");
                    boolean login = rows.getBoolean(2);
                    if (rows.wasNull()) throw new SQLException("Malformed PostgreSQL role LOGIN attribute");
                    if (identity.passwordSource() != null && !login) {
                        throw new SQLException("PostgreSQL role must have LOGIN before setting a password: " + identity.principal());
                    }
                    if (rows.next()) throw new SQLException("Ambiguous PostgreSQL role: " + identity.principal());
                    logins.put(identity.principal(), login);
                }
            }
        }
        return Map.copyOf(logins);
    }

    static void grants(Connection connection, String database, Set<Grant> grants,
            Set<DefaultPrivilegeGrant> defaults, Set<String> ensuredRoles) throws SQLException {
        Set<GrantTarget> targets = new HashSet<>();
        Set<String> grantees = new HashSet<>(), creators = new HashSet<>();
        for (Grant grant : grants) {
            if (!database.equals(grant.database())) continue;
            targets.add(grant.target());
            grantees.add(grant.role());
        }
        for (DefaultPrivilegeGrant grant : defaults) {
            if (!database.equals(grant.scope().database())) continue;
            targets.add(new GrantTarget(database, grant.scope().schema(), null, null));
            grantees.add(grant.role());
            creators.add(grant.scope().creator());
        }
        for (GrantTarget target : targets) target(connection, target);
        for (String role : grantees) if (!"PUBLIC".equals(role)) role(connection, role, ensuredRoles);
        for (String creator : creators) role(connection, creator, ensuredRoles);
    }

    static void role(Connection connection, String role, Set<String> ensured) throws SQLException {
        if (ensured.contains(role)) return;
        requireOne(connection, "SELECT oid FROM pg_catalog.pg_roles WHERE rolname = ?",
                "role '" + role + "'", role);
    }

    static void requireRoles(Connection connection, Set<String> referenced, Set<String> ensured) throws SQLException {
        var required = new java.util.TreeSet<>(referenced);
        required.removeAll(ensured);
        if (required.isEmpty()) return;

        Set<String> found = new HashSet<>();
        var names = connection.createArrayOf("text", required.toArray(String[]::new));
        try (var query = connection.prepareStatement("""
                SELECT oid, rolname FROM pg_catalog.pg_roles
                WHERE rolname::text COLLATE pg_catalog."C" = ANY (?)
                """)) {
            query.setArray(1, names);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    String role = JdbcPolicyCatalog.required(rows, 2);
                    if (!required.contains(role)) throw new SQLException("Unexpected PostgreSQL role: " + role);
                    JdbcPolicyCatalog.oid(rows, 1);
                    if (!found.add(role)) throw new SQLException("Ambiguous PostgreSQL role: " + role);
                }
            }
        } finally {
            names.free();
        }
        for (String role : required) {
            if (!found.contains(role)) throw new MissingRole(role);
        }
    }

    private static void target(Connection connection, GrantTarget target) throws SQLException {
        switch (target.level()) {
            case DATABASE -> requireOne(connection, "SELECT oid FROM pg_catalog.pg_database WHERE datname = ?",
                    target.toString(), target.database());
            case SCHEMA -> requireOne(connection, "SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = ?",
                    target.toString(), target.schema());
            case TABLE, SEQUENCE -> requireOne(connection,
                    "SELECT c.oid FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace "
                            + "WHERE n.nspname=? AND c.relname=? AND "
                            + (target.level() == GrantLevel.TABLE ? "c.relkind IN ('r','p','v','m','f')" : "c.relkind='S'"),
                    target.toString(), target.schema(), target.level() == GrantLevel.TABLE ? target.table() : target.sequence());
            case COLUMN -> requireOne(connection,
                    "SELECT c.oid FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace "
                            + "JOIN pg_catalog.pg_attribute a ON a.attrelid=c.oid WHERE n.nspname=? AND c.relname=? "
                            + "AND c.relkind IN ('r','p','v','m','f') AND a.attname=? AND a.attnum>0 AND NOT a.attisdropped",
                    target.toString(), target.schema(), target.table(), target.column());
            case FOREIGN_DATA_WRAPPER -> requireOne(connection, "SELECT oid FROM pg_catalog.pg_foreign_data_wrapper WHERE fdwname=?", target.toString(), target.foreignDataWrapper());
            case FOREIGN_SERVER -> requireOne(connection, "SELECT oid FROM pg_catalog.pg_foreign_server WHERE srvname=?", target.toString(), target.foreignServer());
            case FUNCTION, PROCEDURE -> {
                RoutineSignature signature = target.level() == GrantLevel.FUNCTION ? target.function() : target.procedure();
                String reference = JdbcPostgreSqlClient.quoteIdentifier(target.schema()) + "."
                        + JdbcPostgreSqlClient.quoteIdentifier(signature.name()) + "(" + signature.arguments() + ")";
                requireOne(connection, "SELECT oid FROM pg_catalog.pg_proc WHERE oid=pg_catalog.to_regprocedure(?) AND "
                                + (target.level() == GrantLevel.FUNCTION ? "prokind IN ('f','w')" : "prokind='p'"),
                        target.toString(), reference);
            }
        }
    }

    private static void requireOne(Connection connection, String sql, String description, String... values) throws SQLException {
        try (var query = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) query.setString(i + 1, values[i]);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("PostgreSQL reference does not exist: " + description);
                long oid = rows.getLong(1);
                if (rows.wasNull() || oid <= 0) throw new SQLException("Malformed PostgreSQL reference: " + description);
                if (rows.next()) throw new SQLException("Ambiguous PostgreSQL reference: " + description);
            }
        }
    }
}
