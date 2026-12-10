package io.github.pactproject.kubernetes.compile;

import io.github.pactproject.api.Access;
import io.github.pactproject.api.Identity;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.Resource;
import io.github.pactproject.api.RoleMembership;
import io.github.pactproject.api.value.Value;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class DataAccessCompiler
{
    private static final String ACCESS_FIELD = "access";
    private static final String USERS_FIELD = "users";
    private static final String REGISTRY_SERVICE = "registry";
    private static final Set<String> REGISTRY_PERMISSIONS =
            Set.of("read", "write", "delete", "admin");

    private final ValueParser valueParser;

    public DataAccessCompiler()
    {
        this.valueParser = new ValueParser();
    }

    public PactState compile(
            Iterable<? extends Map<String, ?>> dataAccessSpecs)
    {
        return compile(dataAccessSpecs, Set.of());
    }

    public PactState compile(Iterable<? extends Map<String, ?>> dataAccessSpecs,
            Set<String> currentSourceBackends)
    {
        return compile(dataAccessSpecs, currentSourceBackends, true);
    }

    public PactState compileAppliedSnapshot(Map<String, ?> spec, Set<String> currentSourceBackends)
    {
        // Legacy snapshots predate string-only validation for current-source targets.
        return compile(List.of(spec), currentSourceBackends, false);
    }

    private PactState compile(Iterable<? extends Map<String, ?>> dataAccessSpecs,
            Set<String> currentSourceBackends, boolean validateTargetTypes)
    {
        Set<Access> accesses = new HashSet<>();
        Set<Identity> identities = new HashSet<>();
        Set<Resource> scopes = new HashSet<>();

        for (Map<String, ?> spec : dataAccessSpecs) {
            accesses.addAll(
                    compileDataAccess(spec, currentSourceBackends, scopes, validateTargetTypes)
            );
            identities.addAll(compileIdentities(spec.get("identities")));
        }

        try {
            return new PactState(accesses, identities, scopes);
        }
        catch (IllegalArgumentException e) {
            throw invalid(e.getMessage());
        }
    }

    private Set<Identity> compileIdentities(Object value)
    {
        if (value == null) {
            return Set.of();
        }
        if (!(value instanceof Iterable<?> declarations)) {
            throw invalid("DataAccess spec.identities must be an array");
        }

        Map<String, Identity> result = new HashMap<>();
        for (Object declarationValue : declarations) {
            if (!(declarationValue instanceof Map<?, ?> declaration)) {
                throw invalid("DataAccess identity declaration must be an object");
            }
            for (Object key : declaration.keySet()) {
                if (!(key instanceof String field)
                        || !Set.of(
                                "backend",
                                "backends",
                                "name",
                                "ensure",
                                "passwordSecretRef",
                                "roleMemberships"
                        ).contains(field)) {
                    throw invalid(
                            "Unsupported DataAccess identity field: " + key
                    );
                }
            }

            Set<String> backendIds = identityBackends(declaration);
            String principal = requiredString(declaration, "name");
            Object ensureValue = declaration.containsKey("ensure") ? declaration.get("ensure") : Boolean.TRUE;
            if (!(ensureValue instanceof Boolean)) {
                throw invalid(
                        "DataAccess identity.ensure must be a boolean"
                );
            }
            boolean ensure = Boolean.TRUE.equals(ensureValue);
            String source = passwordSource(
                    declaration.get("passwordSecretRef")
            );
            Optional<Set<RoleMembership>> memberships = declaration.containsKey("roleMemberships")
                    ? Optional.of(roleMemberships(declaration.get("roleMemberships")))
                    : Optional.empty();
            for (String backendId : backendIds) {
                Identity identity = new Identity(
                        backendId,
                        principal,
                        ensure,
                        source,
                        null,
                        null,
                        memberships
                );
                String key = backendId + "\u0000" + principal;
                Identity previous = result.putIfAbsent(key, identity);
                if (previous != null && !previous.equals(identity)) {
                    throw invalid(
                            "Conflicting identity declarations for backend '"
                                    + backendId + "' and principal '"
                                    + principal + "'"
                    );
                }
            }
        }
        return Set.copyOf(result.values());
    }

    private Set<RoleMembership> roleMemberships(Object value)
    {
        if (!(value instanceof List<?> entries)) {
            throw invalid("DataAccess identity.roleMemberships must be an array");
        }
        var memberships = new HashSet<RoleMembership>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> fields)
                    || !Set.of("role", "inherit", "set").containsAll(fields.keySet())
                    || !(fields.get("role") instanceof String role) || role.isBlank() || role.indexOf('\0') >= 0) {
                throw invalid("Each roleMemberships entry requires a role name and accepts only inherit and set");
            }
            memberships.add(new RoleMembership(role, membershipOption(fields, "inherit", true),
                    membershipOption(fields, "set", false)));
        }
        return Set.copyOf(memberships);
    }

    private boolean membershipOption(Map<?, ?> fields, String field, boolean defaultValue)
    {
        if (!fields.containsKey(field)) {
            return defaultValue;
        }
        if (!(fields.get(field) instanceof Boolean value)) {
            throw invalid("DataAccess identity.roleMemberships." + field + " must be a boolean");
        }
        return value;
    }

    private Set<String> identityBackends(Map<?, ?> declaration) {
        if (declaration.containsKey("backend") == declaration.containsKey("backends")) {
            throw invalid("DataAccess identity must contain exactly one of backend or backends");
        }
        if (declaration.containsKey("backend")) {
            return Set.of(requiredString(declaration, "backend"));
        }
        if (!(declaration.get("backends") instanceof List<?> backends) || backends.isEmpty()) {
            throw invalid("DataAccess identity.backends must be a non-empty array of backend IDs");
        }
        Set<String> result = new LinkedHashSet<>();
        for (Object value : backends) {
            if (!(value instanceof String backendId) || backendId.isBlank()) {
                throw invalid("DataAccess identity.backends must contain non-empty backend IDs");
            }
            result.add(backendId);
        }
        return Set.copyOf(result);
    }

    private String passwordSource(Object value)
    {
        if (value == null) {
            return null;
        }
        if (!(value instanceof Map<?, ?> reference)
                || !(reference.keySet().equals(Set.of("name", "key"))
                || reference.keySet().equals(Set.of("name", "key", "namespace")))) {
            throw invalid(
                    "DataAccess identity.passwordSecretRef requires name and key and accepts an optional namespace"
            );
        }
        String name = requiredString(reference, "name");
        String key = requiredString(reference, "key");
        if (name.length() > 253 || !name.matches("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*")) {
            throw invalid("DataAccess identity.passwordSecretRef.name must be a Kubernetes Secret name");
        }
        if (key.contains("/")) {
            throw invalid("DataAccess identity.passwordSecretRef.key cannot contain '/'");
        }
        if (!reference.containsKey("namespace")) {
            return name + "/" + key;
        }
        String namespace = requiredString(reference, "namespace");
        if (namespace.length() > 63 || !namespace.matches("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")) {
            throw invalid("DataAccess identity.passwordSecretRef.namespace must be a Kubernetes namespace name");
        }
        return namespace + "/" + name + "/" + key;
    }

    private String requiredString(Map<?, ?> values, String field)
    {
        Object value = values.get(field);
        if (!(value instanceof String string) || string.isBlank()) {
            throw invalid(
                    "DataAccess identity." + field + " must be a non-empty string"
            );
        }
        return string;
    }

    private Set<Access> compileDataAccess(
            Map<String, ?> spec, Set<String> currentSourceBackends, Set<Resource> scopes,
            boolean validateTargetTypes)
    {
        Object resourcesValue = spec.get("resources");

        if (!(resourcesValue instanceof Iterable<?> resources)) {
            throw invalid(
                    "DataAccess spec.resources must be an array"
            );
        }

        Set<Access> accesses = new HashSet<>();

        for (Object resourceValue : resources) {
            if (!(resourceValue instanceof Map<?, ?> resource)) {
                throw invalid(
                        "DataAccess resource must be an object"
                );
            }

            accesses.addAll(
                    compileResource(resource, currentSourceBackends, scopes, validateTargetTypes)
            );
        }

        return accesses;
    }

    private Set<Access> compileResource(
            Map<?, ?> resource, Set<String> currentSourceBackends, Set<Resource> scopes,
            boolean validateTargetTypes)
    {
        Object accessValue = resource.get(ACCESS_FIELD);

        if (!(accessValue instanceof Iterable<?> accessItems)) {
            throw invalid(
                    "DataAccess resource.access must be an array"
            );
        }

        String backendId = findBackendId(resource);
        boolean currentSource = currentSourceBackends.contains(backendId);
        List<Object> accessItemSnapshot = new ArrayList<>();
        accessItems.forEach(accessItemSnapshot::add);

        List<Map<String, String>> targets;
        if (backendId.equals(REGISTRY_SERVICE) && !currentSource) {
            Object targetValue = resource.get(backendId);
            if (!(targetValue instanceof Map<?, ?> registryTarget)) {
                throw invalid(
                        "Registry service requires name, or type and id fields"
                );
            }
            if (registryTarget.keySet().equals(Set.of("name"))) {
                Map<String, Object> registryFields = new HashMap<>();
                registryFields.put("repository", registryTarget.get("name"));
                targets = targetCombinations(registryFields);
            } else if (registryTarget.containsKey("type")) {
                targets = parseTarget(registryTarget);
                if (targets.stream().anyMatch(target -> !validRegistryTarget(target))) {
                    throw invalid("Invalid typed Registry target: use id, name, or artifact repository and path");
                }
            } else {
                throw invalid("Registry service requires name, or a typed target");
            }
        }
        else {
            targets = parseTarget(resource.get(backendId), currentSource && validateTargetTypes);
        }

        Set<Access> result = new HashSet<>();

        for (Map<String, String> target : targets) {
            Resource pactResource = new Resource(backendId, target);
            Set<Access> targetAccesses = new HashSet<>();
            for (Object accessItem : accessItemSnapshot) {
                if (!(accessItem instanceof Map<?, ?> access)) {
                    throw invalid(
                            "DataAccess access item must be an object"
                    );
                }

                targetAccesses.addAll(
                        compileAccess(
                                pactResource,
                                access,
                                currentSource
                        )
                );
            }
            if (currentSource && targetAccesses.isEmpty()) {
                scopes.add(pactResource);
            }
            result.addAll(targetAccesses);
        }

        return result;
    }

    private static boolean validRegistryTarget(Map<String, String> target) {
        var keys = target.keySet();
        String type = target.get("type");
        if (keys.equals(Set.of("type", "id"))) return true;
        if (Set.of("system", "global").contains(type) && keys.equals(Set.of("type"))) return true;
        if (!type.equals("artifact")) return keys.equals(Set.of("type", "name"));
        var expected = new HashSet<>(Set.of("type", "repository", keys.contains("path") ? "path" : "name"));
        if (keys.contains("version")) expected.add("version");
        return keys.equals(expected);
    }

    private String findBackendId(Map<?, ?> resource)
    {
        String backendId = null;

        for (Object keyObject : resource.keySet()) {
            if (!(keyObject instanceof String key)) {
                throw invalid(
                        "DataAccess resource field name must be a string"
                );
            }

            if (key.equals(ACCESS_FIELD)) {
                continue;
            }

            if (backendId != null) {
                throw invalid(
                        "DataAccess resource must contain exactly one "
                                + "service field"
                );
            }

            backendId = key;
        }

        if (backendId == null) {
            throw invalid(
                    "DataAccess resource must contain exactly one "
                            + "service field"
            );
        }

        return backendId;
    }

    private Set<Access> compileAccess(
            Resource resource,
            Map<?, ?> access,
            boolean currentSource)
    {
        if (resource.backendId().equals(REGISTRY_SERVICE) && !currentSource) {
            return compileRegistryAccess(resource, access);
        }

        Object usersValue = access.get(USERS_FIELD);
        if (access.containsKey(USERS_FIELD)
                && !(usersValue instanceof Iterable<?>)) {
            throw invalid(
                    "DataAccess access.users must be an array"
            );
        }
        Iterable<?> users =
                usersValue instanceof Iterable<?> iterable
                        ? iterable
                        : List.of();

        Map<String, Value> attributes = new HashMap<>();

        for (Map.Entry<?, ?> entry : access.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw invalid(
                        "DataAccess access field name must be a string"
                );
            }

            if (!key.equals(USERS_FIELD)) {
                attributes.put(
                        key,
                        valueParser.parse(entry.getValue())
                );
            }
        }

        if (!access.containsKey(USERS_FIELD)) {
            return Set.of();
        }
        Set<Access> result = new HashSet<>();

        for (Object userValue : users) {
            if (!(userValue instanceof String username)) {
                throw invalid(
                        "DataAccess access.users must contain only strings"
                );
            }

            result.add(
                    new Access(
                            username,
                            resource,
                            attributes
                    )
            );
        }

        return result;
    }

    private Set<Access> compileRegistryAccess(
            Resource resource,
            Map<?, ?> access)
    {
        for (Object keyObject : access.keySet()) {
            if (!(keyObject instanceof String key)) {
                throw invalid(
                        "DataAccess access field name must be a string"
                );
            }

            if (!key.equals(USERS_FIELD)
                    && !Set.of("principals", "principal-type", "permissions", "allowed_cidrs").contains(key)) {
                throw invalid(
                        "Registry access does not support field '"
                                + key
                                + "'"
                );
            }
        }

        if (access.containsKey(USERS_FIELD) && access.containsKey("principals")) {
            throw invalid("Registry access must use either users or principals");
        }
        String principalsField = access.containsKey("principals") ? "principals" : USERS_FIELD;
        Object usersValue = access.get(principalsField);
        if (access.containsKey(principalsField)
                && !(usersValue instanceof Iterable<?>)) {
            throw invalid(
                    "DataAccess access.users must be an array"
            );
        }
        List<String> usernames = new ArrayList<>();
        if (usersValue instanceof Iterable<?> users) {
            for (Object userValue : users) {
                if (!(userValue instanceof String username)) {
                    throw invalid(
                            "DataAccess access.users must contain only strings"
                    );
                }
                usernames.add(username);
            }
        }

        Object permissionValue = access.get("permissions");
        if (access.containsKey("permissions")
                && !(permissionValue instanceof Iterable<?>)) {
            throw invalid(
                    "Registry access.permissions must be an array"
            );
        }
        Set<String> permissions =
                parseRegistryPermissions(permissionValue);
        if (!access.containsKey(principalsField)
                || permissions.isEmpty()
                || usernames.isEmpty()) {
            return Set.of();
        }
        Set<Value> actionValues = new HashSet<>();
        permissions.forEach(permission ->
                actionValues.add(Value.string(permission))
        );
        Map<String, Value> attributes = new HashMap<>();
        attributes.put("actions", Value.set(actionValues));
        if (access.containsKey("principal-type")) {
            Object type = access.get("principal-type");
            if (!(type instanceof String name)
                    || !Set.of("user", "service_account", "group", "anonymous").contains(name)) {
                throw invalid("Unsupported Registry principal-type: " + type);
            }
            attributes.put("principal-type", Value.string(name));
        }
        if (access.containsKey("allowed_cidrs")) {
            if (!(access.get("allowed_cidrs") instanceof Iterable<?>)) {
                throw invalid("Registry allowed_cidrs must be an array");
            }
            attributes.put("allowed_cidrs", valueParser.parse(access.get("allowed_cidrs")));
        }

        Set<Access> result = new HashSet<>();
        for (String username : usernames) {
            result.add(new Access(username, resource, attributes));
        }
        return result;
    }

    private Set<String> parseRegistryPermissions(Object value)
    {
        if (value == null) {
            return Set.of();
        }
        if (!(value instanceof Iterable<?> permissions)) {
            throw invalid(
                    "Registry access.permissions must be an array"
            );
        }

        Set<String> result = new HashSet<>();
        for (Object permission : permissions) {
            if (!(permission instanceof String name)
                    || !REGISTRY_PERMISSIONS.contains(name)) {
                throw invalid(
                        "Unsupported Registry permission: "
                                + permission
                );
            }
            result.add(name);
        }
        return Set.copyOf(result);
    }

    private List<Map<String, String>> parseTarget(
            Object targetValue)
    {
        return parseTarget(targetValue, false);
    }

    private List<Map<String, String>> parseTarget(Object targetValue, boolean stringsOnly)
    {
        if (!(targetValue instanceof Map<?, ?> target)) {
            throw invalid(
                    "DataAccess service field must be an object"
            );
        }

        Map<String, Object> targetFields = new HashMap<>();

        for (Map.Entry<?, ?> entry : target.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw invalid(
                        "DataAccess target field name must be a string"
                );
            }

            Object value = entry.getValue();
            if (stringsOnly && !(value instanceof String)
                    && !(value instanceof List<?> values && !values.isEmpty()
                            && values.stream().allMatch(String.class::isInstance))) {
                throw invalid("DataAccess target field '" + key + "' must contain strings");
            }
            targetFields.put(key, value);
        }

        return targetCombinations(targetFields);
    }

    private List<Map<String, String>> targetCombinations(
            Map<String, ?> fields)
    {
        List<Map<String, String>> combinations = new ArrayList<>();
        combinations.add(Map.of());

        for (Map.Entry<String, ?> entry : fields.entrySet()) {
            List<String> values = targetValues(entry.getKey(), entry.getValue());
            List<Map<String, String>> expanded = new ArrayList<>();
            for (Map<String, String> combination : combinations) {
                for (String value : values) {
                    Map<String, String> next = new HashMap<>(combination);
                    next.put(entry.getKey(), value);
                    expanded.add(Map.copyOf(next));
                }
            }
            combinations = expanded;
        }

        return List.copyOf(combinations);
    }

    private List<String> targetValues(String field, Object value)
    {
        if (value instanceof String string) {
            return List.of(string);
        }
        if (value instanceof Boolean bool) {
            return List.of(Boolean.toString(bool));
        }
        if (value instanceof Number number) {
            return List.of(number.toString());
        }
        if (value instanceof Iterable<?> iterable) {
            Set<String> values = new LinkedHashSet<>();
            for (Object item : iterable) {
                if (item instanceof String string) {
                    values.add(string);
                }
                else if (item instanceof Boolean bool) {
                    values.add(Boolean.toString(bool));
                }
                else if (item instanceof Number number) {
                    values.add(number.toString());
                }
                else {
                    throw invalid(
                            "DataAccess target field '" + field
                                    + "' must contain only scalar values"
                    );
                }
            }
            if (values.isEmpty()) {
                throw invalid(
                        "DataAccess target field '" + field
                                + "' must not be an empty array"
                );
            }
            return List.copyOf(values);
        }
        throw invalid(
                "DataAccess target field '" + field
                        + "' must be a scalar or an array of scalars"
        );
    }

    private static IllegalArgumentException invalid(
            String message)
    {
        return new IllegalArgumentException(message);
    }
}
