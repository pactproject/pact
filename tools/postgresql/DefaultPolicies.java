package io.github.pactproject.postgresql.client;

import io.github.pactproject.postgresql.model.*;
import java.sql.*;
import java.util.*;

import static io.github.pactproject.postgresql.client.Declarations.Subject;

/** Only an existing per-schema pg_default_acl can authorize a rule in defaults.yaml. */
final class DefaultPolicies {
    record CatalogRow(String creator, String schema, String type, String acl) {}
    record Suggestion(DefaultPrivilegeScope scope, String role, Set<String> permissions, int objectCount) {}
    private record Recipient(DefaultPrivilegeScope scope, String role) {}
    private record Policy(String schema, String creator, String role) {}
    private record Rule(String schema, String creator, Map<String, Set<String>> categories) {}

    private final Map<GrantTarget, JdbcPolicyCatalog.ObjectRow> objects;
    private final Map<DefaultPrivilegeScope, List<GrantTarget>> members = new HashMap<>();
    private final Map<DefaultPrivilegeScope, Map<String, Set<String>>> defaults = new HashMap<>();
    private final Set<DefaultPrivilegeScope> existing = new HashSet<>();
    private final List<CatalogRow> catalog = new ArrayList<>();
    private final Set<DefaultPrivilegeScope> blocked = new HashSet<>();
    private final Set<AclDefaultPrivilege> actual;

    DefaultPolicies(Connection connection, String database, Map<GrantTarget, JdbcPolicyCatalog.ObjectRow> objects)
            throws SQLException {
        this.objects = objects;
        objects.forEach((target, row) -> {
            var scope = scope(target);
            if (scope != null) members.computeIfAbsent(scope, ignored -> new ArrayList<>()).add(target);
        });
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("""
                SELECT r.rolname, n.nspname, d.defaclobjtype, d.defaclacl::text, d.defaclnamespace
                FROM pg_catalog.pg_default_acl d
                LEFT JOIN pg_catalog.pg_roles r ON r.oid=d.defaclrole
                LEFT JOIN pg_catalog.pg_namespace n ON n.oid=d.defaclnamespace
                ORDER BY d.oid
                """)) {
            while (rows.next()) {
                var creator = JdbcPolicyCatalog.required(rows, 1);
                var schema = rows.getString(2);
                if (schema == null && rows.getLong(5) != 0) throw new SQLException("Unresolved default ACL schema");
                var type = rows.getString(3);
                catalog.add(new CatalogRow(creator, schema, type, rows.getString(4)));
                if (schema == null || !objects.containsKey(new GrantTarget(database, schema, null, null))) continue;
                for (var category : DefaultPrivilegeType.values()) {
                    if (category.catalogType().equals(type)) {
                        existing.add(new DefaultPrivilegeScope(database, schema, creator, category));
                    }
                }
            }
        }
        actual = JdbcPostgreSqlClient.loadAclDefaultPrivileges(connection, existing);
        for (var entry : actual) {
            if (entry.granteeIsOwner()) continue;
            var grant = entry.grant();
            if (entry.grantable()) blocked.add(grant.scope());
            defaults.computeIfAbsent(grant.scope(), ignored -> new TreeMap<>())
                    .computeIfAbsent(grant.role(), ignored -> new TreeSet<>()).add(grant.privilege().name());
        }
        // One declaration adopts the entire creator/schema/category. Never omit just one recipient.
        blocked.forEach(defaults::remove);
    }

    private DefaultPrivilegeScope scope(GrantTarget target) {
        return switch (target.level()) {
            case TABLE, SEQUENCE, FUNCTION, PROCEDURE -> new DefaultPrivilegeScope(target.database(),
                    target.schema(), objects.get(target).owner(), DefaultPrivilegeType.forLevel(target.level()));
            default -> null;
        };
    }

    List<CatalogRow> catalog() { return catalog; }
    Set<DefaultPrivilegeScope> blocked() { return blocked; }
    Set<DefaultPrivilegeScope> scopes() { return defaults.keySet(); }

    /** A draft never mutates the catalog or the rules for other variants. */
    final class Plan {
        private final Map<DefaultPrivilegeScope, Map<String, Set<String>>> selected = new HashMap<>(defaults);
        private final List<String> additions;

        Plan(List<Suggestion> suggestions) {
            var sql = new ArrayList<String>();
            for (var hint : suggestions) {
                var scope = hint.scope();
                if (existing.contains(scope)) throw new IllegalArgumentException("Already configured default ACL");
                selected.computeIfAbsent(scope, ignored -> new TreeMap<>()).put(hint.role(), hint.permissions());
                for (String permission : hint.permissions()) {
                    var grant = new DefaultPrivilegeGrant(scope, hint.role(), Privilege.valueOf(permission));
                    sql.add(JdbcPostgreSqlClient.defaultPrivilegeStatement("GRANT", grant, false));
                }
            }
            additions = sql.stream().sorted().toList();
        }

        List<String> additions() { return additions; }

        void verify(JdbcPolicyCatalog.NativeDefaults compiled) throws SQLException {
            if (!compiled.scopes().equals(selected.keySet())) throw new SQLException("Default ACL scope mismatch");
            var managed = new HashSet<AclDefaultPrivilege>();
            for (var entry : actual) {
                if (selected.containsKey(entry.grant().scope())) managed.add(entry);
            }
            var sql = JdbcPolicySql.defaults(compiled.grants(), managed);
            if (!sql.stream().sorted().toList().equals(additions)) {
                throw new SQLException("Unexpected native default ACL change");
            }
        }

        Map<Subject, Set<String>> extractExceptions(Map<Subject, Set<String>> direct) {
            var exceptions = new HashMap<Subject, Set<String>>();
            selected.forEach((scope, recipients) -> {
                for (var target : members.getOrDefault(scope, List.of())) {
                    recipients.forEach((role, permissions) -> {
                        var subject = new Subject(target, role);
                        // Exact permissions replace the whole derived set, including when it must be empty.
                        var current = direct.remove(subject);
                        if (!permissions.equals(current)) exceptions.put(subject, current == null ? Set.of() : current);
                    });
                }
            });
            return exceptions;
        }

        List<Map<String, Object>> resources(String backend, String database) {
            var policies = new HashMap<Policy, Map<String, Set<String>>>();
            selected.forEach((scope, recipients) -> recipients.forEach((role, permissions) -> {
                var key = new Policy(scope.schema(), scope.creator(), role);
                policies.computeIfAbsent(key, ignored -> new TreeMap<>())
                        .put(scope.type().privilegeLevel().key(), permissions);
            }));
            var grouped = new HashMap<Rule, SortedSet<String>>();
            policies.forEach((policy, categories) ->
                    grouped.computeIfAbsent(new Rule(policy.schema(), policy.creator(), categories),
                            ignored -> new TreeSet<>()).add(policy.role()));
            var bySchema = new TreeMap<String, List<Map<String, Object>>>();
            grouped.forEach((rule, roles) -> {
                var owner = objects.get(new GrantTarget(database, rule.schema(), null, null)).owner();
                if ("pg_database_owner".equals(owner)) owner = objects.get(new GrantTarget(database, null, null, null)).owner();
                var fields = new LinkedHashMap<String, Object>();
                if (!owner.equals(rule.creator())) fields.put("creator", rule.creator());
                var permissions = new TreeMap<String, List<String>>();
                rule.categories().forEach((key, values) -> permissions.put(key, List.copyOf(values)));
                fields.put("permissions", permissions);
                var entry = new LinkedHashMap<String, Object>();
                entry.put("users", List.copyOf(roles));
                entry.put("defaultPrivileges", fields);
                bySchema.computeIfAbsent(rule.schema(), ignored -> new ArrayList<>()).add(entry);
            });
            var result = new ArrayList<Map<String, Object>>();
            bySchema.forEach((schema, access) -> {
                access.sort(Comparator.comparing(Object::toString));
                var resource = new LinkedHashMap<String, Object>();
                resource.put(backend, Map.of("database", database, "schema", Selectors.literal(schema)));
                resource.put("access", access);
                result.add(resource);
            });
            return result;
        }
    }

    List<Suggestion> suggestions(Set<AclGrant> acl) {
        var counts = new HashMap<DefaultPrivilegeGrant, Set<GrantTarget>>();
        for (var entry : acl) {
            var grant = entry.grant();
            if (entry.granteeIsOwner() || "PUBLIC".equals(grant.role())) continue;
            var scope = scope(grant.target());
            if (scope == null || existing.contains(scope) || members.get(scope).size() < 3) continue;
            var key = new DefaultPrivilegeGrant(scope, grant.role(), grant.privilege());
            counts.computeIfAbsent(key, ignored -> new HashSet<>()).add(grant.target());
        }
        var uniform = new HashMap<Recipient, Set<String>>();
        counts.forEach((grant, targets) -> {
            var scope = grant.scope();
            if (targets.size() != members.get(scope).size()) return;
            if (catalog.stream().anyMatch(row -> row.schema() == null && scope.creator().equals(row.creator())
                    && scope.type().catalogType().equals(row.type()))) return;
            var key = new Recipient(scope, grant.role());
            uniform.computeIfAbsent(key, ignored -> new TreeSet<>()).add(grant.privilege().name());
        });
        return uniform.entrySet().stream().map(entry -> new Suggestion(entry.getKey().scope(),
                entry.getKey().role(), entry.getValue(), members.get(entry.getKey().scope()).size()))
                .sorted(Comparator.comparing(Suggestion::toString)).toList();
    }
}
