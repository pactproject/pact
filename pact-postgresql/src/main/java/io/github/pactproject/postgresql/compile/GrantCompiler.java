package io.github.pactproject.postgresql.compile;

import io.github.pactproject.api.Access;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.value.ObjectValue;
import io.github.pactproject.api.value.SetValue;
import io.github.pactproject.api.value.StringValue;
import io.github.pactproject.api.value.Value;
import io.github.pactproject.postgresql.model.DefaultPrivilegeGrant;
import io.github.pactproject.postgresql.model.DefaultPrivilegeOverride;
import io.github.pactproject.postgresql.model.DefaultPrivilegeScope;
import io.github.pactproject.postgresql.model.DefaultPrivilegeType;
import io.github.pactproject.postgresql.model.Grant;
import io.github.pactproject.postgresql.model.Ownership;
import io.github.pactproject.postgresql.model.GrantLevel;
import io.github.pactproject.postgresql.model.GrantTarget;
import io.github.pactproject.postgresql.model.Privilege;
import io.github.pactproject.postgresql.model.RoutineSignature;
import io.github.pactproject.postgresql.model.ForeignServerScope;
import io.github.pactproject.postgresql.model.ForeignDataWrapperScope;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class GrantCompiler {
    private static final Set<String> TARGET_FIELDS =
            Set.of("database", "schema", "table", "column", "sequence",
                    "function", "procedure");

    private GrantCompiler() {
    }

    public static Set<Grant> compile(PactState state, String backendId) {
        return compileState(state, backendId).grants();
    }

    public static CompiledPostgreSqlState compileState(
            PactState state,
            String backendId
    ) {
        Set<Grant> grants = new HashSet<>();
        Set<DefaultPrivilegeGrant> defaultPrivileges = new HashSet<>();
        Set<DefaultPrivilegeScope> defaultScopes = new HashSet<>();
        Set<DefaultPrivilegeOverride> overrides = new HashSet<>();
        Map<GrantTarget, String> owners = new java.util.HashMap<>();
        Set<ForeignServerScope> serverScope = new HashSet<>();
        Set<ForeignServerScope> serverUsages = new HashSet<>();
        Set<ForeignDataWrapperScope> wrapperUsages = new HashSet<>();

        for (Access access : state.accesses()) {
            if (access.resource().target().containsKey("foreignServer")) {
                ForeignServerScope scope = compileForeignServerAccess(access, backendId, serverUsages);
                if (scope != null) serverScope.add(scope);
                continue;
            }
            if (access.resource().target().containsKey("foreignDataWrapper")) {
                ForeignDataWrapperScope scope = compileForeignDataWrapperAccess(access, backendId);
                if (scope != null) wrapperUsages.add(scope);
                continue;
            }
            GrantTarget target = target(access, backendId);
            if (access.principal().isBlank()) {
                throw new IllegalArgumentException(
                        "PostgreSQL role name must not be blank"
                );
            }
            for (String attribute : access.attributes().keySet()) {
                if (!"permissions".equals(attribute)
                        && !"defaultPrivileges".equals(attribute)
                        && !"ownership".equals(attribute)) {
                    throw new IllegalArgumentException(
                            "Unsupported PostgreSQL access field: " + attribute
                    );
                }
            }

            Value ownershipValue = access.attributes().get("ownership");
            if (ownershipValue != null) {
                if (!(ownershipValue instanceof SetValue levels) || levels.values().isEmpty()) {
                    throw new IllegalArgumentException("PostgreSQL ownership must be a non-empty set of levels");
                }
                for (Value value : levels.values()) {
                    if (!(value instanceof StringValue name)) {
                        throw new IllegalArgumentException("PostgreSQL ownership must contain level names");
                    }
                    GrantLevel level = GrantLevel.fromKey(name.value()).orElseThrow(
                            () -> new IllegalArgumentException("Unsupported PostgreSQL ownership level: " + name.value()));
                    Ownership ownership = new Ownership(target.pathTo(level), access.principal());
                    String previous = owners.putIfAbsent(ownership.target(), ownership.role());
                    if (previous != null && !previous.equals(ownership.role())) {
                        throw new IllegalArgumentException("Conflicting PostgreSQL owners for " + ownership.target());
                    }
                }
            }

            Value permissionsValue = access.attributes().get("permissions");
            if (permissionsValue != null) {
                ObjectValue permissions = objectValue(
                        permissionsValue, "permissions"
                );
                for (Map.Entry<String, ? extends Value> entry
                        : permissions.values().entrySet()) {
                    GrantLevel level = GrantLevel.fromKey(entry.getKey())
                            .orElseThrow(() -> new IllegalArgumentException(
                                    "Unknown PostgreSQL permission resource: "
                                            + entry.getKey()
                            ));
                    GrantTarget levelTarget = target.pathTo(level);
                    for (String name : privilegeNames(entry.getValue(), level)) {
                        grants.add(new Grant(
                                levelTarget,
                                access.principal(),
                                Privilege.parse(level, name)
                        ));
                    }
                    if (isDefaultObjectLevel(level)) {
                        overrides.add(new DefaultPrivilegeOverride(
                                levelTarget,
                                access.principal(),
                                DefaultPrivilegeType.forLevel(level)
                        ));
                    }
                }
            }

            Value defaultValue = access.attributes().get("defaultPrivileges");
            if (defaultValue != null) {
                if (target.schema() == null
                        || target.table() != null
                        || target.column() != null
                        || target.sequence() != null
                        || target.function() != null
                        || target.procedure() != null) {
                    throw new IllegalArgumentException(
                            "PostgreSQL defaultPrivileges require a "
                                    + "database-and-schema target"
                    );
                }
                compileDefaultPrivileges(
                        defaultValue,
                        target,
                        access.principal(),
                        defaultPrivileges,
                        defaultScopes
                );
            }
        }

        overrides.removeIf(override -> defaultScopes.stream().noneMatch(
                scope -> scope.database().equals(
                                override.target().database())
                        && scope.schema().equals(override.target().schema())
                        && scope.type() == override.type()
                        && defaultPrivileges.stream().anyMatch(grant ->
                                grant.scope().equals(scope)
                                        && grant.role().equals(override.role()))
        ));
        return new CompiledPostgreSqlState(
                grants,
                defaultPrivileges,
                defaultScopes,
                overrides,
                owners.entrySet().stream().map(entry -> new Ownership(entry.getKey(), entry.getValue()))
                        .collect(java.util.stream.Collectors.toUnmodifiableSet()),
                serverUsages,
                serverScope,
                wrapperUsages
        );
    }

    public static Set<String> databases(PactState state, String backendId) {
        Set<String> result = new HashSet<>();
        for (Access access : state.accesses()) {
            if (access.resource().target().containsKey("foreignServer")
                    || access.resource().target().containsKey("foreignDataWrapper")) continue;
            result.add(target(access, backendId).database());
        }
        return Set.copyOf(result);
    }

    private static ForeignServerScope compileForeignServerAccess(Access access, String backendId,
            Set<ForeignServerScope> usages) {
        if (!backendId.equals(access.resource().backendId())) {
            throw new IllegalArgumentException("Access backend '" + access.resource().backendId()
                    + "' does not match PostgreSQL backend '" + backendId + "'");
        }
        Map<String, String> target = access.resource().target();
        if (!target.keySet().equals(Set.of("database", "foreignServer"))) {
            throw new IllegalArgumentException("PostgreSQL foreignServer targets require exactly database and foreignServer");
        }
        String database = target.get("database"), server = target.get("foreignServer");
        if (database == null || database.isBlank() || server == null || server.isBlank()
                || "*".equals(database) || "*".equals(server)) {
            throw new IllegalArgumentException("PostgreSQL database and foreignServer targets must be exact non-blank names");
        }
        for (String identifier : java.util.List.of(database, server, access.principal())) {
            if (identifier.isBlank() || identifier.indexOf('\0') >= 0
                    || identifier.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 63) {
                throw new IllegalArgumentException("PostgreSQL foreignServer identifiers must fit a native name");
            }
        }
        if ("PUBLIC".equals(access.principal())) {
            throw new IllegalArgumentException("PostgreSQL foreignServer access requires a named local role");
        }
        for (String attribute : access.attributes().keySet()) {
            if (!Set.of("permissions", "userMapping").contains(attribute)) {
                throw new IllegalArgumentException("Unsupported PostgreSQL foreignServer access field: " + attribute);
            }
        }
        var key = new ForeignServerScope(database, server, access.principal());
        // userMapping is accepted for compatibility with persisted v11 declarations.
        // PostgreSQL user mappings are intentionally outside PACT's managed state.
        Value permissionsValue = access.attributes().get("permissions");
        if (permissionsValue != null) {
            ObjectValue permissions = objectValue(permissionsValue, "permissions");
            if (!permissions.values().keySet().equals(Set.of("foreignServer"))) {
                throw new IllegalArgumentException("PostgreSQL foreignServer targets support only permissions.foreignServer");
            }
            for (String permission : privilegeNames(permissions.values().get("foreignServer"), GrantLevel.DATABASE)) {
                if (!"USAGE".equalsIgnoreCase(permission)) {
                    throw new IllegalArgumentException("Unsupported PostgreSQL foreignServer privilege: " + permission);
                }
                usages.add(key);
            }
        }
        if (permissionsValue == null) {
            if (access.attributes().containsKey("userMapping")) return null; // Legacy mapping-only declaration: accepted, ignored.
            throw new IllegalArgumentException("PostgreSQL foreignServer targets require permissions.foreignServer or a legacy userMapping field");
        }
        return key;
    }

    private static ForeignDataWrapperScope compileForeignDataWrapperAccess(Access access, String backendId) {
        if (!backendId.equals(access.resource().backendId())) {
            throw new IllegalArgumentException("Access backend '" + access.resource().backendId()
                    + "' does not match PostgreSQL backend '" + backendId + "'");
        }
        Map<String, String> target = access.resource().target();
        if (!target.keySet().equals(Set.of("database", "foreignDataWrapper"))
                || !"dblink_fdw".equals(target.get("foreignDataWrapper"))
                || target.get("database") == null || target.get("database").isBlank()
                || access.principal().isBlank()) {
            throw new IllegalArgumentException("PostgreSQL foreignDataWrapper targets require an exact database and foreignDataWrapper: dblink_fdw");
        }
        for (String field : access.attributes().keySet()) {
            if (!"permissions".equals(field)) {
                throw new IllegalArgumentException("Unsupported PostgreSQL foreignDataWrapper access field: " + field);
            }
        }
        Value permissionsValue = access.attributes().get("permissions");
        if (permissionsValue == null) return null;
        ObjectValue permissions = objectValue(permissionsValue, "permissions");
        if (!permissions.values().keySet().equals(Set.of("foreignDataWrapper"))) {
            throw new IllegalArgumentException("PostgreSQL foreignDataWrapper targets support only permissions.foreignDataWrapper");
        }
        for (String privilege : privilegeNames(permissions.values().get("foreignDataWrapper"), GrantLevel.DATABASE)) {
            if (!"USAGE".equalsIgnoreCase(privilege)) throw new IllegalArgumentException("Unsupported PostgreSQL foreignDataWrapper privilege: " + privilege);
        }
        Set<String> usages = privilegeNames(permissions.values().get("foreignDataWrapper"), GrantLevel.DATABASE);
        return usages.stream().anyMatch("USAGE"::equalsIgnoreCase)
                ? new ForeignDataWrapperScope(target.get("database"), target.get("foreignDataWrapper"), access.principal()) : null;
    }

    private static GrantTarget target(Access access, String backendId) {
        if (!backendId.equals(access.resource().backendId())) {
            throw new IllegalArgumentException(
                    "Access backend '" + access.resource().backendId()
                            + "' does not match PostgreSQL backend '"
                            + backendId + "'"
            );
        }
        Map<String, String> fields = access.resource().target();
        for (String field : fields.keySet()) {
            if (!TARGET_FIELDS.contains(field)) {
                throw new IllegalArgumentException(
                        "Unknown PostgreSQL resource target field: " + field
                );
            }
        }
        return new GrantTarget(
                fields.get("database"),
                fields.get("schema"),
                fields.get("table"),
                fields.get("column"),
                fields.get("sequence"),
                fields.containsKey("function")
                        ? RoutineSignature.parse(fields.get("function"))
                        : null,
                fields.containsKey("procedure")
                        ? RoutineSignature.parse(fields.get("procedure"))
                        : null
        );
    }

    private static Set<String> privilegeNames(Value value, GrantLevel level) {
        if (!(value instanceof SetValue set)) {
            throw new IllegalArgumentException(
                    "PostgreSQL " + level.key() + " permissions must be a set"
            );
        }
        Set<String> names = new HashSet<>();
        for (Value item : set.values()) {
            if (!(item instanceof StringValue string)) {
                throw new IllegalArgumentException(
                        "PostgreSQL " + level.key()
                                + " permissions must contain strings"
                );
            }
            names.add(string.value());
        }
        return names;
    }

    private static void compileDefaultPrivileges(
            Value value,
            GrantTarget target,
            String grantee,
            Set<DefaultPrivilegeGrant> grants,
            Set<DefaultPrivilegeScope> scopes
    ) {
        ObjectValue defaults = objectValue(value, "defaultPrivileges");
        for (String key : defaults.values().keySet()) {
            if (!"creator".equals(key) && !"permissions".equals(key)) {
                throw new IllegalArgumentException(
                        "Unsupported PostgreSQL defaultPrivileges field: "
                                + key
                );
            }
        }
        Value creatorValue = defaults.values().get("creator");
        if (!(creatorValue instanceof StringValue creator)
                || creator.value().isBlank()) {
            throw new IllegalArgumentException(
                    "PostgreSQL defaultPrivileges.creator must be a "
                            + "non-blank string"
            );
        }
        Value permissionsValue = defaults.values().get("permissions");
        if (permissionsValue == null) {
            throw new IllegalArgumentException(
                    "PostgreSQL defaultPrivileges.permissions is required"
            );
        }
        ObjectValue permissions = objectValue(
                permissionsValue, "defaultPrivileges.permissions"
        );
        for (Map.Entry<String, ? extends Value> entry
                : permissions.values().entrySet()) {
            GrantLevel level = GrantLevel.fromKey(entry.getKey())
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Unknown PostgreSQL default permission resource: "
                                    + entry.getKey()
                    ));
            DefaultPrivilegeType type = DefaultPrivilegeType.forLevel(level);
            DefaultPrivilegeScope scope = new DefaultPrivilegeScope(
                    target.database(),
                    target.schema(),
                    creator.value(),
                    type
            );
            scopes.add(scope);
            for (String name : privilegeNames(entry.getValue(), level)) {
                grants.add(new DefaultPrivilegeGrant(
                        scope,
                        grantee,
                        Privilege.parse(level, name)
                ));
            }
        }
    }

    private static ObjectValue objectValue(Value value, String field) {
        if (!(value instanceof ObjectValue object)) {
            throw new IllegalArgumentException(
                    "PostgreSQL '" + field + "' attribute must be an object"
            );
        }
        return object;
    }

    private static boolean isDefaultObjectLevel(GrantLevel level) {
        return level == GrantLevel.TABLE
                || level == GrantLevel.SEQUENCE
                || level == GrantLevel.FUNCTION
                || level == GrantLevel.PROCEDURE;
    }
}
