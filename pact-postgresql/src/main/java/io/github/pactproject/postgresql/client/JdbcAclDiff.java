package io.github.pactproject.postgresql.client;

import io.github.pactproject.postgresql.compile.NameSelector;
import io.github.pactproject.postgresql.compile.PostgreSqlPolicy.Rule;
import io.github.pactproject.postgresql.model.*;
import io.github.pactproject.postgresql.policy.AclPolicy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;

import static io.github.pactproject.postgresql.model.GrantLevel.*;

/** Direct ACL comparison for database units. Ownership projections are keyed by catalog type and OID. */
final class JdbcAclDiff {
    private static final String SQL = readQuery();

    private static String readQuery() {
        try (var stream = JdbcAclDiff.class.getResourceAsStream("acl-diff.sql")) {
            if (stream == null) throw new IllegalStateException("Missing PostgreSQL ACL query");
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot read PostgreSQL ACL query", failure);
        }
    }

    record OwnerChange(GrantLevel level, long oid, String role) {}

    record Delta(List<String> revokes, List<String> grants, boolean uncertain) {
        boolean empty() { return revokes.isEmpty() && grants.isEmpty(); }
    }

    // Column order matches the typed parameters of the rules CTE. No identifier is interpolated.
    private final List<String[]> rows = new ArrayList<>();

    JdbcAclDiff(List<Rule> rules, JdbcPolicyCatalog.NativeDefaults defaults) {
        for (var rule : rules) {
            add(rule, rule.permissions(), rule.exact() ? "exact" : "allow");
            add(rule, rule.denyPermissions(), "deny");
        }
        for (var grant : defaults.grants()) {
            var type = grant.scope().type();
            addDefault(grant, type.privilegeLevel());
            if (type == DefaultPrivilegeType.ROUTINES) addDefault(grant, PROCEDURE);
        }
    }

    private void addDefault(DefaultPrivilegeGrant grant, GrantLevel level) {
        var scope = grant.scope();
        rows.add(new String[]{level.name(), level.name(), NameSelector.literalLike(scope.schema()), null,
                "%", null, scope.creator(), grant.role(), grant.privilege().name(), "default", null});
    }

    private void add(Rule rule, Map<GrantLevel, Set<Privilege>> permissions, String source) {
        var leaf = rule.leaf();
        var selector = leaf == DATABASE ? null : rule.selectors().get(leaf).name();
        for (var entry : permissions.entrySet()) {
            // An exact empty permission list still suppresses default-derived grants.
            var privileges = entry.getValue().stream().map(Privilege::name).toList();
            if (privileges.isEmpty() && source.equals("exact")) privileges = Collections.singletonList(null);
            for (var privilege : privileges) {
                rows.add(new String[]{leaf.name(), entry.getKey().name(),
                        SCHEMA.isAncestorOf(leaf) ? rule.selectors().get(SCHEMA).name().like() : null,
                        leaf == COLUMN ? rule.selectors().get(TABLE).name().like() : null,
                        selector == null ? "%" : selector.like(), selector == null ? null : selector.exact(),
                        rule.owner(), rule.principal(), privilege, source,
                        selector == null ? null : rule.selectors().get(leaf).arguments()});
            }
        }
    }

    Delta compare(Connection connection, String database, List<OwnerChange> changes) throws SQLException {
        var missing = new HashSet<Grant>();
        var revocations = new ArrayList<AclPolicy.Revocation>();
        boolean uncertain = false;
        try (var statement = connection.prepareStatement(SQL)) {
            for (int i = 0; i < 11; i++) {
                int column = i;
                var values = rows.stream().map(row -> row[column]).toArray(String[]::new);
                statement.setArray(i + 1, connection.createArrayOf("text", values));
            }
            statement.setArray(12, connection.createArrayOf("text", changes.stream().map(c -> c.level().name()).toArray()));
            statement.setArray(13, connection.createArrayOf("oid", changes.stream().map(OwnerChange::oid).toArray()));
            statement.setArray(14, connection.createArrayOf("text", changes.stream().map(OwnerChange::role).toArray()));
            try (var result = statement.executeQuery()) {
                while (result.next()) {
                    String action = result.getString(1);
                    if ("uncertain".equals(action)) {
                        uncertain = true;
                        continue;
                    }
                    if ("unsupported".equals(action)) throw new SQLException("PostgreSQL MAINTAIN requires PostgreSQL 17 or later");
                    var level = GrantLevel.valueOf(result.getString(2));
                    var target = JdbcPolicyCatalog.target(database, level, result.getString(3),
                            result.getString(4), result.getString(5));
                    var grant = new Grant(target, JdbcPolicyCatalog.required(result, 6),
                            Privilege.parse(level, result.getString(7)));
                    switch (action) {
                        case "grant" -> missing.add(grant);
                        case "revoke", "option" -> {
                            var grantor = JdbcPolicyCatalog.required(result, 8);
                            var entry = new AclGrant(grant, grantor, result.getBoolean(10), result.getBoolean(9), false);
                            revocations.add(new AclPolicy.Revocation(entry, "option".equals(action)));
                        }
                        default -> throw new SQLException("Unresolved PostgreSQL ACL entry");
                    }
                }
            }
        }
        revocations.sort(AclPolicy.revocationOrder());
        var grants = missing.stream().map(grant -> JdbcPostgreSqlClient.statement("GRANT", grant)).sorted().toList();
        return new Delta(JdbcPostgreSqlClient.revokeCommands(connection, revocations), grants, uncertain);
    }
}
