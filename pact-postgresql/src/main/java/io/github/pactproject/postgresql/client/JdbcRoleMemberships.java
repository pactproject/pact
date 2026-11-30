package io.github.pactproject.postgresql.client;

import io.github.pactproject.api.Identity;
import io.github.pactproject.api.RoleMembership;
import io.github.pactproject.postgresql.PostgreSqlConfig;
import io.github.pactproject.postgresql.PostgreSqlReconciliationMode;
import io.github.pactproject.postgresql.sync.RoleMembershipDiff;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.github.pactproject.postgresql.client.JdbcPostgreSqlClient.quoteIdentifier;

/** Reads and applies cluster role membership through the configured database connection. */
final class JdbcRoleMemberships {
    private static final Logger log = LoggerFactory.getLogger(JdbcRoleMemberships.class);

    private JdbcRoleMemberships() { }

    static RoleMembershipDiff.Plan plan(Connection connection, PostgreSqlConfig config,
            Set<Identity> identities, boolean beforeEnsure) throws SQLException {
        var desired = new HashMap<String, Set<RoleMembership>>();
        for (var identity : identities) {
            identity.roleMemberships().ifPresent(memberships -> desired.put(identity.principal(), memberships));
        }
        if (desired.isEmpty()) return new RoleMembershipDiff.Plan(List.of(), List.of());
        if (config.reconciliationMode() != PostgreSqlReconciliationMode.AUTHORITATIVE) {
            throw new SQLException("PostgreSQL roleMemberships requires authoritative reconciliation");
        }
        if (connection.getMetaData().getDatabaseMajorVersion() < 16) {
            throw new SQLException("PostgreSQL roleMemberships requires PostgreSQL 16 or later");
        }

        Map<Long, String> roles = roles(connection);
        var names = new HashSet<>(roles.values());
        for (var identity : identities) {
            if (identity.roleMemberships().isEmpty()) continue;
            String member = identity.principal();
            if (!names.contains(member) && !(beforeEnsure && identity.ensure())) {
                throw new SQLException("PostgreSQL member role does not exist: " + member);
            }
            for (var membership : desired.get(member)) {
                if (!names.contains(membership.role())) {
                    throw new SQLException("PostgreSQL target role does not exist: " + membership.role());
                }
                if ("pg_database_owner".equals(member) || "pg_database_owner".equals(membership.role())) {
                    throw new SQLException("PostgreSQL pg_database_owner only has implicit membership");
                }
            }
        }
        try {
            return RoleMembershipDiff.plan(memberships(connection, roles), desired, config.roleMembershipAllowlist());
        } catch (IllegalArgumentException e) {
            throw new SQLException(e.getMessage(), e);
        }
    }

    static void apply(Connection connection, PostgreSqlConfig config, Set<Identity> identities,
            RoleMembershipDiff.Plan plan) throws SQLException {
        if (plan.isEmpty()) return;
        log.debug("action=reconcile_role_memberships planned_grants={} planned_revokes={}",
                plan.grants().size(), plan.revokes().size());
        try (var statement = connection.createStatement()) {
            for (var row : plan.revokes()) {
                log.debug("action=revoke_role_membership result=started role={} member={} grantor={}",
                        row.role(), row.member(), row.grantor());
                statement.execute("REVOKE " + quoteIdentifier(row.role()) + " FROM " + quoteIdentifier(row.member())
                        + " GRANTED BY " + quoteIdentifier(row.grantor()) + " RESTRICT");
                log.debug("action=revoke_role_membership result=executed role={} member={} grantor={}",
                        row.role(), row.member(), row.grantor());
            }
            for (var grant : plan.grants()) {
                var membership = grant.membership();
                log.debug("action=grant_role_membership result=started role={} member={} inherit={} set={}",
                        membership.role(), grant.member(), membership.inherit(), membership.set());
                statement.execute("GRANT " + quoteIdentifier(membership.role()) + " TO " + quoteIdentifier(grant.member())
                        + " WITH ADMIN FALSE, INHERIT " + membership.inherit() + ", SET " + membership.set());
                log.debug("action=grant_role_membership result=executed role={} member={}", membership.role(), grant.member());
            }
        }
        // PostgreSQL can accept an ineffective REVOKE with a warning.
        if (!plan(connection, config, identities, false).isEmpty()) {
            throw new SQLException("PostgreSQL role membership verification found unapplied changes");
        }
    }

    private static Map<Long, String> roles(Connection connection) throws SQLException {
        var roles = new HashMap<Long, String>();
        var names = new HashSet<String>();
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT oid, rolname FROM pg_catalog.pg_roles")) {
            while (rows.next()) {
                long oid = rows.getLong(1);
                String name = rows.getString(2);
                if (oid <= 0 || name == null || name.isEmpty() || roles.putIfAbsent(oid, name) != null || !names.add(name)) {
                    throw new SQLException("Malformed or duplicate row in PostgreSQL role catalog");
                }
            }
        }
        if (roles.isEmpty()) throw new SQLException("PostgreSQL role catalog is empty");
        return roles;
    }

    private static Set<RoleMembershipDiff.Existing> memberships(Connection connection, Map<Long, String> roles)
            throws SQLException {
        record Row(long role, long member, long grantor) { }
        var keys = new HashSet<Row>();
        var memberships = new HashSet<RoleMembershipDiff.Existing>();
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT roleid, member, grantor, admin_option, inherit_option, set_option
                     FROM pg_catalog.pg_auth_members
                     """)) {
            while (rows.next()) {
                var key = new Row(rows.getLong(1), rows.getLong(2), rows.getLong(3));
                String role = roles.get(key.role());
                String member = roles.get(key.member());
                String grantor = roles.get(key.grantor());
                if (role == null || member == null || grantor == null || !keys.add(key)) {
                    throw new SQLException("Unknown role reference or duplicate row in PostgreSQL membership catalog");
                }
                memberships.add(new RoleMembershipDiff.Existing(role, member, grantor,
                        requiredBoolean(rows, 4), requiredBoolean(rows, 5), requiredBoolean(rows, 6)));
            }
        }
        return memberships;
    }

    private static boolean requiredBoolean(ResultSet rows, int index) throws SQLException {
        boolean value = rows.getBoolean(index);
        if (rows.wasNull()) throw new SQLException("Missing grant option in PostgreSQL membership catalog");
        return value;
    }
}
