package io.github.pactproject.postgresql.client;

import io.github.pactproject.postgresql.compile.NameSelector;
import io.github.pactproject.postgresql.model.GrantLevel;
import io.github.pactproject.postgresql.model.GrantTarget;
import io.github.pactproject.postgresql.model.RoutineSignature;

import java.util.*;

import static io.github.pactproject.postgresql.client.Selectors.literal;
import static io.github.pactproject.postgresql.model.GrantLevel.*;

/** A group has one parent, one object kind and one exact set of privileges for a role. */
final class Declarations {
    private record Parent(GrantLevel kind, String schema, String table) {
        static Parent of(GrantTarget t) {
            var k = t.level();
            return new Parent(k, k == SCHEMA ? null : t.schema(), k == COLUMN ? t.table() : null);
        }

        boolean supportsMasks() {
            return kind == TABLE || kind == SCHEMA || kind == SEQUENCE;
        }

        Map<String, Object> target(String database, List<String> selectors) {
            var target = new LinkedHashMap<String, Object>();
            target.put("database", database);
            if (schema != null) target.put("schema", literal(schema));
            if (table != null) target.put("table", literal(table));
            if (kind != DATABASE) target.put(kind.key(), selectors.size() == 1 ? selectors.getFirst() : selectors);
            return target;
        }
    }

    record Subject(GrantTarget object, String role) {}
    private record Group(Parent parent, String role, Set<String> privileges) {}
    private record Rule(Parent parent, List<String> selectors, Set<String> privileges) {}

    private final Map<Parent, Set<String>> catalog = new HashMap<>();
    private final Map<Subject, Set<String>> grants = new HashMap<>();

    Declarations(Set<GrantTarget> objects, Set<AclGrant> acl) {
        for (var object : objects) {
            var parent = Parent.of(object);
            if (parent.supportsMasks()) {
                catalog.computeIfAbsent(parent, key -> new HashSet<>()).add(name(object));
            }
        }
        for (var row : acl) {
            if (row.granteeIsOwner()) continue;
            var grant = row.grant();
            if (!objects.contains(grant.target())) throw new IllegalArgumentException("Unresolved grant target");
            var subject = new Subject(grant.target(), grant.role());
            grants.computeIfAbsent(subject, key -> new TreeSet<>()).add(grant.privilege().name());
        }
    }

    record Draft(List<Map<String, Object>> resources, List<Map<String, Object>> masks) {}

    List<Map<String, Object>> resources(String backend, String database, boolean patterns) {
        return draft(backend, database, patterns, grants).resources();
    }

    Draft withDefaults(String backend, String database, DefaultPolicies.Plan plan, boolean patterns) {
        var residual = new HashMap<>(grants);
        var exact = plan.extractExceptions(residual);
        // Never recommend extending a manual PUBLIC grant to future objects.
        residual.entrySet().removeIf(entry -> {
            if (!"PUBLIC".equals(entry.getKey().role())) return false;
            exact.put(entry.getKey(), entry.getValue());
            return true;
        });
        // A mask adds privileges. Only an exact selector can override a native default.
        var compact = draft(backend, database, patterns, residual);
        var result = new ArrayList<>(compact.resources());
        result.addAll(draft(backend, database, false, exact).resources());
        result.addAll(plan.resources(backend, database));
        return new Draft(result, compact.masks());
    }

    private Draft draft(String backend, String database, boolean patterns, Map<Subject, Set<String>> direct) {
        var groups = new HashMap<Group, SortedSet<String>>();
        direct.forEach((subject, permissions) -> {
            var group = new Group(Parent.of(subject.object()), subject.role(), permissions);
            groups.computeIfAbsent(group, key -> new TreeSet<>()).add(name(subject.object()));
        });
        var rules = new HashMap<Rule, SortedSet<String>>();
        groups.forEach((group, names) -> {
            var parent = group.parent();
            // Routine names have already been escaped separately from the argument type list.
            List<String> selectors = switch (parent.kind()) {
                case FUNCTION, PROCEDURE, DATABASE -> List.copyOf(names);
                default -> patterns && parent.supportsMasks()
                        ? Selectors.compact(names, catalog.get(parent))
                        : names.stream().map(Selectors::literal).toList();
            };
            var rule = new Rule(parent, selectors, group.privileges());
            rules.computeIfAbsent(rule, key -> new TreeSet<>()).add(group.role());
        });
        var result = new ArrayList<Map<String, Object>>();
        var masks = new ArrayList<Map<String, Object>>();
        rules.forEach((rule, roles) -> {
            var access = new LinkedHashMap<String, Object>();
            access.put("users", List.copyOf(roles));
            access.put("permissions", Map.of(rule.parent().kind().key(), List.copyOf(rule.privileges())));
            var resource = new LinkedHashMap<String, Object>();
            resource.put(backend, rule.parent().target(database, rule.selectors()));
            resource.put("access", List.of(access));
            result.add(resource);
            if (patterns && rule.parent().supportsMasks()) {
                var wildcards = rule.selectors().stream().filter(s -> NameSelector.parse(s).exact() == null).toList();
                if (!wildcards.isEmpty()) {
                    masks.add(Map.of(backend, rule.parent().target(database, wildcards), "access", List.of(access)));
                }
            }
        });
        result.sort(Comparator.comparing(Object::toString));
        masks.sort(Comparator.comparing(Object::toString));
        return new Draft(result, masks);
    }

    private static String name(GrantTarget t) {
        return switch (t.level()) {
            case DATABASE -> t.database();
            case SCHEMA -> t.schema();
            case TABLE -> t.table();
            case COLUMN -> t.column();
            case SEQUENCE -> t.sequence();
            case FUNCTION -> signature(t.function());
            case PROCEDURE -> signature(t.procedure());
            case FOREIGN_DATA_WRAPPER -> t.foreignDataWrapper();
            case FOREIGN_SERVER -> t.foreignServer();
        };
    }

    private static String signature(RoutineSignature routine) {
        return JdbcPostgreSqlClient.quoteIdentifier(literal(routine.name())) + "(" + routine.arguments() + ")";
    }
}
