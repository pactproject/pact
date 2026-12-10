package io.github.pactproject.postgresql.compile;

import io.github.pactproject.api.*;
import io.github.pactproject.api.value.*;
import io.github.pactproject.postgresql.model.GrantLevel;
import io.github.pactproject.postgresql.model.Privilege;
import io.github.pactproject.postgresql.model.RoutineSignature;

import java.util.*;

public record PostgreSqlPolicy(Map<String, List<Rule>> databases) {
    public PostgreSqlPolicy {
        databases = Map.copyOf(databases);
    }

    public static PostgreSqlPolicy compile(PactState state, String backendId, Set<String> limit) {
        Map<String, List<Rule>> databases = new TreeMap<>();
        for (Resource resource : state.resourceScopes()) {
            String database = resource.target().get("database");
            if (limit != null && (database == null || !limit.contains(database))) continue;
            validateResource(resource, backendId);
            selectors(resource);
            databases.computeIfAbsent(database, key -> new ArrayList<>());
        }
        for (Access access : state.accesses()) {
            Resource resource = access.resource();
            String database = resource.target().get("database");
            if (limit != null && (database == null || !limit.contains(database))) continue;
            validateResource(resource, backendId);
            validateName(access.principal(), "role");
            databases.computeIfAbsent(database, key -> new ArrayList<>()).add(compileRule(access));
        }
        databases.replaceAll((database, rules) -> List.copyOf(rules));
        return new PostgreSqlPolicy(databases);
    }

    private static void validateResource(Resource resource, String backendId) {
        if (!backendId.equals(resource.backendId())) {
            throw new IllegalArgumentException("PostgreSQL resource addresses a different backend");
        }
        String database = resource.target().get("database");
        validateName(database, "database");
        if (database.equals("template0") || database.equals("template1")) {
            throw new IllegalArgumentException("PostgreSQL template databases are outside reconciliation scope");
        }
    }

    private static Map<GrantLevel, Selector> selectors(Resource resource) {
        Map<GrantLevel, Selector> selectors = new EnumMap<>(GrantLevel.class);
        for (var entry : resource.target().entrySet()) {
            if (entry.getKey().equals("database")) continue;
            if (entry.getKey().equals("owner")) {
                validateName(entry.getValue(), "owner");
                continue;
            }
            GrantLevel level = level(entry.getKey());
            selectors.put(level, Selector.parse(level, entry.getValue()));
        }
        for (GrantLevel level : selectors.keySet()) {
            if (level.parent() != GrantLevel.DATABASE && !selectors.containsKey(level.parent())) {
                throw new IllegalArgumentException("PostgreSQL " + level.key() + " selector requires " + level.parent().key());
            }
        }
        return selectors;
    }

    private static Rule compileRule(Access access) {
        Map<GrantLevel, Selector> selectors = selectors(access.resource());
        List<GrantLevel> leaves = selectors.keySet().stream()
                .filter(level -> selectors.keySet().stream().noneMatch(child -> level != child && level.isAncestorOf(child)))
                .toList();
        if (leaves.isEmpty()) leaves = List.of(GrantLevel.DATABASE);
        String owner = access.resource().target().get("owner");
        if (owner != null && leaves.size() != 1) {
            throw new IllegalArgumentException("PostgreSQL owner filter requires one terminal path");
        }
        Map<GrantLevel, Set<Privilege>> permissions = new EnumMap<>(GrantLevel.class);
        Map<GrantLevel, Set<Privilege>> denyPermissions = new EnumMap<>(GrantLevel.class);
        Set<GrantLevel> ownership = EnumSet.noneOf(GrantLevel.class);
        for (var attribute : access.attributes().entrySet()) {
            switch (attribute.getKey()) {
                case "permissions" -> permissions.putAll(compilePermissions(attribute.getValue(),
                        attribute.getKey(), selectors, owner, leaves));
                case "denyPermissions" -> denyPermissions.putAll(compilePermissions(attribute.getValue(),
                        attribute.getKey(), selectors, owner, leaves));
                case "ownership" -> {
                    for (Value item : requireSet(attribute.getValue(), "ownership").values()) {
                        GrantLevel level = level(requireString(item, "ownership"));
                        validateLevel(level, selectors, owner, leaves);
                        if (!OWNERSHIP_LEVELS.contains(level) || "PUBLIC".equals(access.principal())) {
                            throw new IllegalArgumentException("Unsupported PostgreSQL ownership level or principal: " + level.key());
                        }
                        ownership.add(level);
                    }
                    if (ownership.isEmpty()) throw new IllegalArgumentException("PostgreSQL ownership must contain a level");
                }
                case "defaultPrivileges" -> throw new IllegalArgumentException(
                        "PostgreSQL defaultPrivileges is unsupported; migrate to object selectors and administer native defaults separately");
                default -> throw new IllegalArgumentException("Unsupported PostgreSQL access field: " + attribute.getKey());
            }
        }
        return new Rule(access.principal(), owner, Map.copyOf(selectors), List.copyOf(leaves),
                Map.copyOf(permissions), Map.copyOf(denyPermissions), Set.copyOf(ownership));
    }

    private static Map<GrantLevel, Set<Privilege>> compilePermissions(Value fieldValue, String field,
            Map<GrantLevel, Selector> selectors, String owner, List<GrantLevel> leaves) {
        if (!(fieldValue instanceof ObjectValue value)) {
            throw new IllegalArgumentException("PostgreSQL " + field + " must be an object");
        }
        Map<GrantLevel, Set<Privilege>> permissions = new EnumMap<>(GrantLevel.class);
        for (var permission : value.values().entrySet()) {
            GrantLevel level = level(permission.getKey());
            validateLevel(level, selectors, owner, leaves);
            Set<Privilege> privileges = EnumSet.noneOf(Privilege.class);
            for (Value item : requireSet(permission.getValue(), field).values()) {
                privileges.add(Privilege.parse(level, requireString(item, field)));
            }
            permissions.put(level, Set.copyOf(privileges));
        }
        return permissions;
    }

    private static final Set<GrantLevel> OWNERSHIP_LEVELS = Set.of(GrantLevel.DATABASE, GrantLevel.SCHEMA, GrantLevel.TABLE,
            GrantLevel.SEQUENCE, GrantLevel.FUNCTION, GrantLevel.PROCEDURE);

    private static void validateLevel(GrantLevel level, Map<GrantLevel, Selector> selectors, String owner,
            List<GrantLevel> leaves) {
        if ((level != GrantLevel.DATABASE && !selectors.containsKey(level))
                || (owner != null && !leaves.contains(level))) {
            throw new IllegalArgumentException("PostgreSQL " + level.key() + " is outside the rule's selectable levels");
        }
    }

    private static GrantLevel level(String key) {
        return GrantLevel.fromKey(key)
                .orElseThrow(() -> new IllegalArgumentException("Unknown PostgreSQL target level: " + key));
    }

    private static SetValue requireSet(Value value, String field) {
        if (value instanceof SetValue set) return set;
        throw new IllegalArgumentException("PostgreSQL " + field + " must be a set");
    }

    private static String requireString(Value value, String field) {
        if (value instanceof StringValue string) return string.value();
        throw new IllegalArgumentException("PostgreSQL " + field + " must contain strings");
    }

    private static void validateName(String name, String field) {
        if (name == null || name.isEmpty() || name.indexOf('\0') >= 0
                || name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 63) {
            throw new IllegalArgumentException("Invalid PostgreSQL " + field + " name");
        }
    }

    public record Rule(String principal, String owner, Map<GrantLevel, Selector> selectors, List<GrantLevel> leaves,
                       Map<GrantLevel, Set<Privilege>> permissions, Map<GrantLevel, Set<Privilege>> denyPermissions,
                       Set<GrantLevel> ownership) { }

    public record Selector(NameSelector name, String arguments) {
        static Selector parse(GrantLevel level, String value) {
            if (level != GrantLevel.FUNCTION && level != GrantLevel.PROCEDURE) {
                return new Selector(NameSelector.parse(value), null);
            }
            int opening = RoutineSignature.openingParenthesis(value);
            if (opening < 0) {
                NameSelector name = NameSelector.parse(value);
                if (name.exact() != null) throw new IllegalArgumentException("Exact PostgreSQL routine selector requires a signature");
                return new Selector(name, null);
            }
            if (opening == 0 || !value.endsWith(")")) {
                throw new IllegalArgumentException("Invalid PostgreSQL routine selector signature");
            }
            String nameText = value.substring(0, opening).trim();
            if (nameText.startsWith("\"")) nameText = RoutineSignature.parseIdentifier(nameText);
            NameSelector name = NameSelector.parse(nameText);
            if (name.exact() == null) throw new IllegalArgumentException("PostgreSQL routine name patterns cannot have signatures");
            return new Selector(name, value.substring(opening + 1, value.length() - 1).trim());
        }
    }
}
