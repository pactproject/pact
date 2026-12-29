package io.github.pactproject.postgresql.compile;

import io.github.pactproject.api.*;
import io.github.pactproject.api.value.*;
import io.github.pactproject.postgresql.model.GrantLevel;
import io.github.pactproject.postgresql.model.DefaultPrivilegeType;
import io.github.pactproject.postgresql.model.Privilege;
import io.github.pactproject.postgresql.model.RoutineSignature;

import java.util.*;

public record PostgreSqlPolicy(Map<String, List<Rule>> databases) {
    public PostgreSqlPolicy {
        databases = Map.copyOf(databases);
    }

    public static PostgreSqlPolicy compileUnits(PactState state, String backendId) {
        Map<String, List<Rule>> databases = new TreeMap<>();
        for (Resource resource : state.resourceScopes()) {
            String database = resource.target().get("database");
            validateResource(resource, backendId);
            selectors(resource);
            databases.computeIfAbsent(database, key -> new ArrayList<>());
        }
        for (Access access : state.accesses()) {
            Resource resource = access.resource();
            String database = resource.target().get("database");
            validateResource(resource, backendId);
            validateName(access.principal(), "role");
            databases.computeIfAbsent(database, key -> new ArrayList<>()).addAll(compileRules(access));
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

    private static List<Rule> compileRules(Access access) {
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
        var ownership = EnumSet.noneOf(GrantLevel.class);
        Defaults defaults = null;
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
                case "defaultPrivileges" -> {
                    if (owner != null || !selectors.keySet().equals(Set.of(GrantLevel.SCHEMA))
                            || selectors.get(GrantLevel.SCHEMA).name().exact() == null) {
                        throw new IllegalArgumentException("defaultPrivileges requires one exact schema");
                    }
                    defaults = defaults(attribute.getValue());
                }
                default -> throw new IllegalArgumentException("Unsupported PostgreSQL access field: " + attribute.getKey());
            }
        }
        List<Rule> rules = new ArrayList<>(leaves.size());
        for (var leaf : leaves) {
            var owners = ownership.clone();
            owners.removeIf(level -> !level.isAncestorOf(leaf));
            rules.add(new Rule(access.principal(), owner, path(selectors, leaf), leaf,
                    path(permissions, leaf), path(denyPermissions, leaf), Set.copyOf(owners), defaults));
        }
        return rules;
    }

    private static <T> Map<GrantLevel, T> path(Map<GrantLevel, T> values, GrantLevel leaf) {
        if (values.isEmpty()) return Map.of();
        var result = new EnumMap<>(values);
        result.keySet().removeIf(level -> !level.isAncestorOf(leaf));
        return Map.copyOf(result);
    }

    public record Defaults(String creator, Map<DefaultPrivilegeType, Set<Privilege>> permissions) {}

    private static Defaults defaults(Value value) {
        if (!(value instanceof ObjectValue fields)
                || !Set.of("creator", "permissions").containsAll(fields.values().keySet())
                || !(fields.values().get("permissions") instanceof ObjectValue permissions)
                || permissions.values().isEmpty()) {
            throw new IllegalArgumentException("Invalid PostgreSQL defaultPrivileges");
        }
        String creator = null;
        if (fields.values().containsKey("creator")) {
            creator = requireString(fields.values().get("creator"), "creator");
            validateName(creator, "creator");
            if (creator.isBlank() || "PUBLIC".equals(creator)) throw new IllegalArgumentException("Invalid creator");
        }
        Map<DefaultPrivilegeType, Set<Privilege>> result = new EnumMap<>(DefaultPrivilegeType.class);
        for (var entry : permissions.values().entrySet()) {
            var level = level(entry.getKey());
            var type = DefaultPrivilegeType.forLevel(level);
            var privileges = result.computeIfAbsent(type, ignored -> EnumSet.noneOf(Privilege.class));
            for (var item : requireSet(entry.getValue(), "permissions").values()) {
                privileges.add(Privilege.parse(level, requireString(item, "permissions")));
            }
        }
        result.replaceAll((key, privileges) -> Set.copyOf(privileges));
        return new Defaults(creator, Map.copyOf(result));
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

    public record Rule(String principal, String owner, Map<GrantLevel, Selector> selectors, GrantLevel leaf,
                       Map<GrantLevel, Set<Privilege>> permissions, Map<GrantLevel, Set<Privilege>> denyPermissions,
                       Set<GrantLevel> ownership, Defaults defaults) {
        public boolean exact() {
            return selectors.values().stream().allMatch(selector -> selector.name().exact() != null);
        }
    }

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
