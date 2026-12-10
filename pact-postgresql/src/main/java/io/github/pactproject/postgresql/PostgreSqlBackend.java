package io.github.pactproject.postgresql;

import io.github.pactproject.api.*;
import io.github.pactproject.api.exception.*;
import io.github.pactproject.postgresql.api.PostgreSqlClient;
import io.github.pactproject.postgresql.api.PostgreSqlClientException;
import io.github.pactproject.postgresql.api.PostgreSqlDatabaseDependencyException;
import io.github.pactproject.postgresql.client.PostgreSqlDatabasePlan;
import io.github.pactproject.postgresql.compile.PostgreSqlPolicy;
import io.github.pactproject.postgresql.model.RoutineSignature;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

public final class PostgreSqlBackend implements PreviewBackend {
    private static final String APPLIED_FORMAT = "postgresql-vnext-1";
    private static final Set<String> SELECTORS = Set.of("schema", "table", "column", "sequence",
            "function", "procedure", "foreignDataWrapper", "foreignServer");

    private final String id;
    private final PostgreSqlClient client;

    public PostgreSqlBackend(String id, PostgreSqlClient client) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("PostgreSQL backend id must not be blank");
        this.id = id;
        this.client = client;
    }

    @Override public String id() { return id; }

    @Override public boolean requiresCurrentSource() { return true; }

    @Override public String appliedStateFormat() { return APPLIED_FORMAT; }

    @Override
    public PactState restoreAppliedSnapshot(PactState snapshot, String format) throws BackendException {
        if (format != null && !"postgresql-v12".equals(format)) {
            return PreviewBackend.super.restoreAppliedSnapshot(snapshot, format);
        }
        try {
            Set<Access> accesses = new HashSet<>();
            for (Access access : snapshot.accesses()) {
                if (access.attributes().containsKey("defaultPrivileges")) {
                    throw new ValidationException("Legacy PostgreSQL defaultPrivileges require an approved ACL migration baseline");
                }
                Map<String, io.github.pactproject.api.value.Value> attributes = new HashMap<>(access.attributes());
                attributes.remove("userMapping");
                accesses.add(new Access(access.principal(), migrateResource(access.resource()), attributes));
            }
            Set<Resource> scopes = new HashSet<>();
            for (Resource scope : snapshot.resourceScopes()) scopes.add(migrateResource(scope));
            PactState restored = new PactState(accesses, snapshot.identities(), scopes);
            PostgreSqlPolicy.compile(restored, id, null);
            return restored;
        } catch (IllegalArgumentException e) {
            throw new ValidationException("Invalid legacy PostgreSQL applied declaration for backend '" + id + "'", e);
        }
    }

    private static Resource migrateResource(Resource resource) {
        Map<String, String> target = new HashMap<>(resource.target());
        for (String key : SELECTORS) {
            String value = target.get(key);
            if (value == null) continue;
            if (key.equals("function") || key.equals("procedure")) {
                RoutineSignature routine = RoutineSignature.parse(value);
                String name = escapeSelector(routine.name()).replace("\"", "\"\"");
                target.put(key, "\"" + name + "\"(" + routine.arguments() + ")");
            } else {
                target.put(key, escapeSelector(value));
            }
        }
        return new Resource(resource.backendId(), target);
    }

    private static String escapeSelector(String text) {
        return text.replace("\\", "\\\\").replace("*", "\\*").replace("?", "\\?");
    }

    @Override
    public void validateIdentities(Set<Identity> identities) throws ValidationException {
        for (Identity identity : identities) {
            if (!id.equals(identity.backendId())) {
                throw new ValidationException("Identity backend does not match PostgreSQL backend '" + id + "'");
            }
        }
    }

    @Override
    public void apply(PactState state) throws BackendException {
        prepareTransaction(PactState.empty(), state).apply();
    }

    @Override
    public BackendPreview preview(PactState current, PactState proposed) throws BackendException {
        validateIdentities(proposed.identities());
        PostgreSqlPolicy currentPolicy;
        PostgreSqlPolicy proposedPolicy;
        try {
            currentPolicy = PostgreSqlPolicy.compile(current, id, null);
            proposedPolicy = PostgreSqlPolicy.compile(proposed, id, null);
        } catch (IllegalArgumentException e) {
            throw new ValidationException("Invalid PostgreSQL preview policy for backend '" + id + "'", e);
        }
        var currentDatabases = new TreeSet<>(currentPolicy.databases().keySet());
        var proposedDatabases = new TreeSet<>(proposedPolicy.databases().keySet());
        var entered = new TreeSet<>(proposedDatabases);
        entered.removeAll(currentDatabases);
        var released = new TreeSet<>(currentDatabases);
        released.removeAll(proposedDatabases);
        PostgreSqlClient.PolicyPreview preview;
        try {
            preview = client.previewPolicy(proposedPolicy, current.identities(), proposed.identities());
        } catch (PostgreSqlClientException e) {
            throw planningException(e);
        }
        var plans = preview.databases();
        if (plans.values().stream().map(PostgreSqlDatabasePlan::physicalScope).distinct().count() != plans.size()) {
            throw new BackendOperationException("Multiple references select one physical PostgreSQL database");
        }

        var actual = new TreeMap<String, Map<String, ?>>();
        var desired = new TreeMap<String, Map<String, ?>>();
        var sql = new ArrayList<BackendPreview.SqlStatement>();
        var incomplete = new ArrayList<>(preview.incompleteReasons());
        for (String database : proposedDatabases) {
            PostgreSqlDatabasePlan value = plans.get(database);
            if (value == null) throw new BackendOperationException("Missing PostgreSQL preview plan for '" + database + "'");
            actual.put(database, Map.of(
                    "owners", value.actualOwners().entrySet().stream()
                            .sorted(Comparator.comparing(entry -> entry.getKey().toString()))
                            .map(entry -> Map.of("target", entry.getKey(), "role", entry.getValue())).toList(),
                    "acl", value.actualAcl().stream().sorted(Comparator.comparing(Object::toString)).toList()));
            desired.put(database, Map.of(
                    "owners", value.desiredOwners().stream().sorted(Comparator.comparing(Object::toString)).toList(),
                    "grants", value.desiredGrants().stream().sorted(Comparator.comparing(Object::toString)).toList()));
            value.sql().forEach(statement -> sql.add(new BackendPreview.SqlStatement(database, statement)));
            if (value.incompleteReason() != null) incomplete.add(database + ": " + value.incompleteReason());
        }
        return new BackendPreview(
                Map.of("currentDatabases", List.copyOf(currentDatabases), "databases", actual,
                        "roleLoginAttributes", preview.roleLoginAttributes()),
                Map.of("proposedDatabases", List.copyOf(proposedDatabases), "enteredDatabases", List.copyOf(entered),
                        "releasedDatabases", List.copyOf(released), "databases", desired,
                        "identities", proposed.identities().stream().sorted(Comparator.comparing(Identity::principal))
                                .map(PostgreSqlBackend::previewIdentity).toList()),
                incomplete.isEmpty() ? sql : List.of(), incomplete);
    }

    private static Map<String, ?> previewIdentity(Identity identity) {
        var summary = new TreeMap<String, Object>();
        summary.put("principal", identity.principal());
        summary.put("ensure", identity.ensure());
        summary.put("passwordRequested", identity.passwordSource() != null);
        identity.roleMemberships().ifPresent(memberships -> summary.put("roleMemberships",
                memberships.stream().sorted(Comparator.comparing(RoleMembership::role)).toList()));
        return Map.copyOf(summary);
    }

    @Override
    public BackendTransaction prepareTransaction(PactState previous, PactState desired) throws BackendException {
        return prepareTransaction(previous, desired, Set.of());
    }

    @Override
    public BackendTransaction prepareTransaction(PactState previous, PactState desired, Set<PactState> recovery)
            throws BackendException {
        return prepareTransaction(previous, desired, recovery, () -> {});
    }

    @Override
    public BackendTransaction prepareTransaction(PactState previous, PactState desired, Set<PactState> recovery,
            WriteScopeVerifier verifier) throws BackendException {
        validateIdentities(desired.identities());
        PostgreSqlPolicy policy;
        PostgreSqlPolicy compensation;
        try {
            policy = PostgreSqlPolicy.compile(desired, id, null);
            compensation = PostgreSqlPolicy.compile(previous, id, policy.databases().keySet());
        } catch (IllegalArgumentException e) {
            throw new ValidationException("Invalid PostgreSQL policy for backend '" + id + "'", e);
        }

        Map<String, PostgreSqlDatabasePlan> prepared = plan(policy, desired.identities());
        Set<String> physicalScopes = prepared.values().stream().map(PostgreSqlDatabasePlan::physicalScope)
                .collect(Collectors.toUnmodifiableSet());
        if (physicalScopes.size() != prepared.size()) {
            throw new BackendOperationException("Multiple references select one physical PostgreSQL database");
        }

        Set<String> managedMembers = desired.identities().stream().filter(identity -> identity.roleMemberships().isPresent())
                .map(Identity::principal).collect(Collectors.toUnmodifiableSet());
        Set<Identity> previousMemberships = previous.identities().stream()
                .filter(identity -> identity.roleMemberships().isPresent() && managedMembers.contains(identity.principal()))
                .map(Identity::withoutPassword).collect(Collectors.toUnmodifiableSet());
        boolean recovering = !recovery.isEmpty();

        return new BackendTransaction() {
            private final java.util.SequencedSet<String> attempted = new java.util.LinkedHashSet<>();
            private boolean identitiesStarted;

            @Override
            public Set<String> exclusiveWriteScopes() {
                return physicalScopes;
            }

            @Override
            public void apply() throws BackendException {
                Map<String, PostgreSqlDatabasePlan> fresh = plan(policy, desired.identities());
                if (fresh.entrySet().stream().anyMatch(entry ->
                        !entry.getValue().physicalScope().equals(prepared.get(entry.getKey()).physicalScope()))) {
                    throw new BackendOperationException("Physical PostgreSQL database scope changed after preparation");
                }
                boolean identitiesChanged = false;
                if (!desired.identities().isEmpty()) {
                    try {
                        identitiesChanged = client.reconcileIdentities(previous.identities(), desired.identities(), () -> {
                            verifier.verify();
                            identitiesStarted = true;
                        });
                    } catch (PostgreSqlClientException e) {
                        throw new BackendOperationException("Failed to reconcile PostgreSQL identities for backend '" + id + "'", e);
                    }
                }
                var databases = new TreeSet<>(policy.databases().keySet());
                boolean unchangedDatabases = databases.isEmpty() || (!recovering
                        && fresh.values().stream().allMatch(PostgreSqlDatabasePlan::unchanged));
                if (!identitiesChanged && unchangedDatabases) {
                    // This batch has no writes. Preserve its compensation scope even when
                    // the observed policy matched desired before we started.
                    if (!databases.isEmpty() || !desired.identities().isEmpty()) verifier.verify();
                    identitiesStarted = !desired.identities().isEmpty();
                    attempted.addAll(databases);
                    return;
                }
                identitiesStarted = !desired.identities().isEmpty();
                for (String database : databases) {
                    verifier.verify();
                    attempted.add(database);
                    synchronizeDatabase(database, policy, prepared.get(database).physicalScope(), verifier);
                }
            }

            @Override
            public void rollback() throws BackendException {
                BackendException failure = null;
                if (identitiesStarted && !previousMemberships.isEmpty()) {
                    try {
                        verifier.verify();
                        client.restoreRoleMemberships(previousMemberships, verifier);
                    } catch (PostgreSqlClientException e) {
                        failure = new BackendOperationException("Failed to restore PostgreSQL memberships for backend '" + id + "'", e);
                    }
                }
                for (String database : attempted.reversed()) {
                    try {
                        synchronizeDatabase(database, compensation, prepared.get(database).physicalScope(), verifier);
                    } catch (BackendException e) {
                        if (failure == null) failure = e;
                        else failure.addSuppressed(e);
                    }
                }
                if (failure != null) throw failure;
            }
        };
    }

    private Map<String, PostgreSqlDatabasePlan> plan(PostgreSqlPolicy policy, Set<Identity> identities)
            throws BackendException {
        try {
            var plans = Map.copyOf(client.planPolicy(policy, identities));
            if (!plans.keySet().equals(policy.databases().keySet())) {
                throw new BackendOperationException("Incomplete PostgreSQL database plan for backend '" + id + "'");
            }
            return plans;
        } catch (PostgreSqlClientException e) {
            throw planningException(e);
        }
    }

    private BackendException planningException(PostgreSqlClientException cause) {
        if (cause instanceof PostgreSqlDatabaseDependencyException database) {
            var failure = new BackendDependencyException(new Resource(id, Map.of("database", database.database())),
                    database.getMessage());
            failure.initCause(database);
            return failure;
        }
        return new BackendOperationException("Failed to plan PostgreSQL policy for backend '" + id + "'", cause);
    }

    private void synchronizeDatabase(String database, PostgreSqlPolicy policy, String physicalScope, WriteScopeVerifier verifier)
            throws BackendException {
        try {
            client.synchronizePolicyDatabase(database, policy.databases().getOrDefault(database, java.util.List.of()),
                    physicalScope, verifier);
        } catch (PostgreSqlClientException e) {
            throw new BackendOperationException("Failed to reconcile PostgreSQL policy in database '" + database + "'", e);
        }
    }
}
