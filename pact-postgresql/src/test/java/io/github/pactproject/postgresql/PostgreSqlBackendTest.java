package io.github.pactproject.postgresql;

import io.github.pactproject.api.Access;
import io.github.pactproject.api.BackendTransaction;
import io.github.pactproject.api.Identity;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.Resource;
import io.github.pactproject.api.exception.BackendOperationException;
import io.github.pactproject.api.exception.ValidationException;
import io.github.pactproject.api.value.Value;
import io.github.pactproject.postgresql.api.PostgreSqlClient;
import io.github.pactproject.postgresql.api.PostgreSqlClientException;
import io.github.pactproject.postgresql.api.ForeignServerWriteProgress;
import io.github.pactproject.postgresql.model.DefaultPrivilegeGrant;
import io.github.pactproject.postgresql.model.DefaultPrivilegeOverride;
import io.github.pactproject.postgresql.model.DefaultPrivilegeScope;
import io.github.pactproject.postgresql.model.Grant;
import io.github.pactproject.postgresql.model.Ownership;
import io.github.pactproject.postgresql.model.GrantTarget;
import io.github.pactproject.postgresql.model.Privilege;
import io.github.pactproject.postgresql.model.ForeignDataWrapperScope;
import io.github.pactproject.postgresql.model.ForeignServerScope;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PostgreSqlBackendTest {
    @Test
    void changedGrantReferencesAfterPreparationPreventIdentityAndAclWrites() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend("postgres", client);
        var initial = state("alice", "app", "CONNECT");
        var desired = new PactState(initial.accesses(), Set.of(new Identity("postgres", "new-role", true, null, null, null)));
        var pending = backend.prepareTransaction(PactState.empty(), desired);
        assertEquals(1, client.referenceChecks);
        client.failReferenceValidation = true;
        assertThrows(BackendOperationException.class, pending::apply);
        assertEquals(2, client.referenceChecks);
        assertTrue(client.operations.isEmpty());
        assertTrue(client.desiredIdentities.isEmpty());
        assertThrows(BackendOperationException.class, () -> backend.prepareTransaction(PactState.empty(), desired));
        assertTrue(client.operations.isEmpty());
    }

    @Test
    void ownershipPreparationIsReadOnlyAndRollbackRestoresOnlyDeclaredOwners() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend("postgres", client);
        var target = new GrantTarget("app", "sales", "orders", null);
        var previous = ownershipState("a", target);
        var desired = ownershipState("b", target);
        var transaction = backend.prepareTransaction(previous, desired);
        assertTrue(client.actualOwners.isEmpty());
        assertTrue(client.operations.isEmpty());
        transaction.apply();
        assertEquals("b", client.actualOwners.get(target));
        transaction.rollback();
        assertEquals("a", client.actualOwners.get(target));

        var firstAssignment = backend.prepareTransaction(PactState.empty(), desired);
        firstAssignment.apply();
        firstAssignment.rollback();
        assertEquals("b", client.actualOwners.get(target), "Unspecified previous ownership must not be invented");
        backend.prepareTransaction(desired, PactState.empty()).apply();
        assertEquals("b", client.actualOwners.get(target), "Removing ownership must retain the owner");
    }

    @Test
    void ownershipReferenceFailurePreventsIdentityAndGrantWrites() {
        var client = new FakeClient();
        client.failOwnershipValidation = true;
        var target = new GrantTarget("app", "sales", "orders", null);
        var desired = ownershipState("owner", target);
        assertThrows(BackendOperationException.class,
                () -> new PostgreSqlBackend("postgres", client).prepareTransaction(PactState.empty(), desired));
        assertTrue(client.operations.isEmpty());
    }

    private static PactState ownershipState(String role, GrantTarget target) {
        return new PactState(Set.of(new Access(role, new Resource("postgres", Map.of(
                "database", target.database(), "schema", target.schema(), "table", target.table())),
                Map.of("ownership", Value.set(Set.of(Value.string("table")))))));
    }

    @Test
    void recoveryScopeIncludesFailedDatabaseWhenSourceMovesElsewhere() throws Exception {
        var client = new FakeClient();
        var outside = grant("outside", "alice", Privilege.CONNECT);
        client.actual.addAll(Set.of(grant("a", "alice", Privilege.CONNECT),
                grant("b", "alice", Privilege.CREATE), outside));
        var previous = state("alice", "a", "CONNECT");
        var desired = state("alice", "c", "CREATE");
        var transaction = new PostgreSqlBackend("postgres", client).prepareTransaction(previous, desired,
                Set.of(state("alice", "b", "CREATE")));
        assertEquals(3, client.actual.size(), "Recovery preparation must remain read-only");
        transaction.apply();
        assertEquals(Set.of(grant("c", "alice", Privilege.CREATE), outside), client.actual);
        transaction.rollback();
        assertEquals(Set.of(grant("a", "alice", Privilege.CONNECT), outside), client.actual);
    }

    @Test
    void compensatesCommittedDatabaseWhenLaterDatabaseFailsAndAllowsRetry() throws Exception {
        var client = new FakeClient();
        var previous = state("alice", "a-old", "CONNECT");
        var desired = state("alice", "z-new", "CREATE");
        var oldGrant = grant("a-old", "alice", Privilege.CONNECT);
        var outside = grant("outside", "bob", Privilege.CONNECT);
        client.actual.addAll(Set.of(oldGrant, outside));
        var backend = new PostgreSqlBackend("postgres", client);
        var transaction = backend.prepareTransaction(previous, desired);
        assertEquals(Set.of(oldGrant, outside), client.actual, "Preparation must be read-only");
        client.failBeforeDatabase = "z-new";

        assertThrows(BackendOperationException.class, transaction::apply);
        assertEquals(Set.of(outside), client.actual, "The first database already committed its revocation");
        transaction.rollback();
        assertEquals(Set.of(oldGrant, outside), client.actual);
        backend.prepareTransaction(previous, desired).apply();
        assertEquals(Set.of(grant("z-new", "alice", Privilege.CREATE), outside), client.actual);
    }

    @Test
    void rollbackRestoresDeclaredStateAndCleansAttemptedDatabaseInsteadOfSnapshot() throws Exception {
        FakeClient client = new FakeClient();
        Grant existing = grant("analytics", "alice", Privilege.CONNECT);
        client.actual.add(existing);
        client.actual.add(grant("analytics", "alice", Privilege.CREATE));
        Grant unrelated = grant("unmanaged", "bob", Privilege.CREATE);
        client.actual.add(unrelated);
        PostgreSqlBackend backend = new PostgreSqlBackend("postgres", client);

        PactState previous = state("alice", "analytics", "CONNECT");
        PactState desired = state("alice", "new-database", "CREATE");
        BackendTransaction transaction = backend.prepareTransaction(previous, desired);

        transaction.apply();
        assertEquals(
                Set.of(
                        grant("new-database", "alice", Privilege.CREATE),
                        unrelated
                ),
                client.actual
        );

        transaction.rollback();
        assertEquals(Set.of(existing, unrelated), client.actual);
    }

    @Test
    void removesStaleGrantsWhenDesiredDatabaseHasNoPermissions() throws Exception {
        FakeClient client = new FakeClient();
        client.actual.add(grant("analytics", "alice", Privilege.CONNECT));
        PostgreSqlBackend backend = new PostgreSqlBackend("postgres", client);

        PactState previous = state("alice", "analytics", "CONNECT");
        PactState desired = new PactState(Set.of(new Access(
                "alice",
                new Resource("postgres", Map.of("database", "analytics")),
                Map.of()
        )));

        backend.prepareTransaction(previous, desired).apply();
        assertEquals(Set.of(), client.actual);
    }

    @Test
    void rejectsInvalidDesiredStateBeforeChangingDatabase() {
        FakeClient client = new FakeClient();
        PostgreSqlBackend backend = new PostgreSqlBackend("postgres", client);
        PactState invalid = state("alice", "analytics", "SELECT");

        assertThrows(
                ValidationException.class,
                () -> backend.prepareTransaction(PactState.empty(), invalid)
        );
        assertEquals(Set.of(), client.actual);
    }

    @Test
    void dblinkReconciliationManagesOnlyForeignServerUsageAndLeavesOrdinaryAclsAlone() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend("postgres", client);
        var previous = foreignServerState("alice", "analytics", "app_link", "remote_old", true);
        var desired = foreignServerState("alice", "analytics", "app_link", "remote_new", false);
        var unrelatedAcl = grant("analytics", "bob", Privilege.CONNECT);
        client.actualForeignUsages.add(new ForeignServerScope("analytics", "app_link", "alice"));
        client.actual.add(unrelatedAcl);

        var transaction = backend.prepareTransaction(previous, desired);
        assertEquals(List.of(Set.of()), client.grantReadScopes);
        assertTrue(client.operations.isEmpty(), "Preparation must not write identities or ACLs");
        transaction.apply();

        assertTrue(client.actualForeignUsages.isEmpty());
        assertEquals(Set.of(unrelatedAcl), client.actual);
        assertEquals(List.of(Set.of()), client.grantSyncScopes);
        assertTrue(client.foreignServerSyncScopes.contains(Set.of(new ForeignServerScope(
                "analytics", "app_link", "alice"))));
    }

    @Test
    void dblinkDeclarationDoesNotInspectOrMutateAnyUserMapping() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend("postgres", client);
        var desired = foreignServerState("alice", "analytics", "app_link", "ignored legacy value", true);

        backend.prepareTransaction(PactState.empty(), desired).apply();
        assertEquals(Set.of(new ForeignServerScope("analytics", "app_link", "alice")), client.actualForeignUsages);
        assertTrue(client.operations.contains("foreign-server-usages"));
        assertFalse(client.operations.toString().contains("mapping"));
    }

    @Test
    void lostForeignServerUsageWriteResponseAndFailedCompensationRetryWithAttemptedScope() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend("postgres", client);
        var desired = foreignServerState("alice", "analytics", "app_link", "remote", true);
        var attemptedScope = new ForeignServerScope("analytics", "app_link", "alice");
        var transaction = backend.prepareTransaction(PactState.empty(), desired);
        client.failForeignAfterWrite = true;

        assertThrows(BackendOperationException.class, transaction::apply,
                "Simulate a lost response after PostgreSQL accepted the mapping change");
        assertTrue(client.actualForeignUsages.contains(attemptedScope));
        client.failForeignBeforeWrite = true;
        assertThrows(BackendOperationException.class, transaction::rollback,
                "Compensation can also fail before it reaches PostgreSQL");
        assertTrue(client.actualForeignUsages.contains(attemptedScope));

        backend.prepareTransaction(PactState.empty(), PactState.empty(), Set.of(desired)).apply();
        assertTrue(client.actualForeignUsages.isEmpty());
    }

    @Test
    void rollbackDoesNotReconcileForeignDataWrapperScopeWhenApplyFailedBeforeItsWrite() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend("postgres", client);
        var scope = new ForeignDataWrapperScope("analytics", "dblink_fdw", "alice");
        client.actualForeignWrapperUsages.add(scope);
        var desired = foreignDataWrapperState("alice", "analytics", true);
        var transaction = backend.prepareTransaction(PactState.empty(), desired);
        client.failForeignBeforeWrite = true;

        assertThrows(BackendOperationException.class, transaction::apply);
        transaction.rollback();

        assertEquals(Set.of(scope), client.actualForeignWrapperUsages,
                "A failed earlier operation must not revoke an untouched wrapper grant");
    }

    @Test
    void rollbackRestoresForeignDataWrapperUsageAfterPartialApply() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend("postgres", client);
        var scope = new ForeignDataWrapperScope("analytics", "dblink_fdw", "alice");
        client.actualForeignWrapperUsages.add(scope);
        var previous = foreignDataWrapperState("alice", "analytics", true);
        var transaction = backend.prepareTransaction(previous, PactState.empty());
        client.failForeignAfterWrite = true;

        assertThrows(BackendOperationException.class, transaction::apply);
        assertTrue(client.actualForeignWrapperUsages.isEmpty());
        transaction.rollback();

        assertEquals(Set.of(scope), client.actualForeignWrapperUsages);
    }

    private static PactState foreignServerState(String role, String database, String server,
            String remoteUser, boolean usage) {
        var attributes = new java.util.HashMap<String, Value>();
        attributes.put("userMapping", Value.string(remoteUser));
        if (usage) attributes.put("permissions", Value.object(Map.of("foreignServer",
                Value.set(Set.of(Value.string("USAGE"))))));
        return new PactState(Set.of(foreignServerAccess(role, database, server, attributes)));
    }

    private static Access foreignServerAccess(String role, String database, String server, Map<String, Value> attributes) {
        return new Access(role, new Resource("postgres", Map.of("database", database, "foreignServer", server)), attributes);
    }

    private static PactState foreignDataWrapperState(String role, String database, boolean usage) {
        Map<String, Value> attributes = usage
                ? Map.of("permissions", Value.object(Map.of("foreignDataWrapper",
                        Value.set(Set.of(Value.string("USAGE"))))))
                : Map.of();
        return new PactState(Set.of(new Access(role,
                new Resource("postgres", Map.of("database", database, "foreignDataWrapper", "dblink_fdw")),
                attributes)));
    }

    @Test
    void wrapsClientFailuresDuringPrepare() {
        FakeClient client = new FakeClient();
        client.failOnRead = true;
        PostgreSqlBackend backend = new PostgreSqlBackend("postgres", client);

        assertThrows(
                BackendOperationException.class,
                () -> backend.prepareTransaction(
                        PactState.empty(),
                        state("alice", "analytics", "CONNECT")
                )
        );
    }

    @Test
    void reconcilesIdentityOnlyStateWithoutGrantWork() throws Exception {
        FakeClient client = new FakeClient();
        PostgreSqlBackend backend = new PostgreSqlBackend("postgres", client);
        Identity identity = new Identity(
                "postgres",
                "alice",
                true,
                null,
                null,
                null
        );

        backend.prepareTransaction(
                PactState.empty(),
                new PactState(Set.of(), Set.of(identity))
        ).apply();

        assertEquals(Set.of(identity), client.desiredIdentities);
        assertEquals(Set.of(), client.actual);
    }

    @Test
    void reconcilesIdentitiesBeforeGrantSynchronization() throws Exception {
        FakeClient client = new FakeClient();
        PostgreSqlBackend backend = new PostgreSqlBackend("postgres", client);
        Identity identity = new Identity(
                "postgres",
                "alice",
                true,
                "default/credentials#password",
                "2",
                new io.github.pactproject.api.SecretValue("rotated")
        );

        backend.prepareTransaction(
                PactState.empty(),
                new PactState(
                        state("alice", "analytics", "CONNECT").accesses(),
                        Set.of(identity)
                )
        ).apply();

        assertEquals(List.of("identities", "grants"), client.operations);
    }

    @Test
    void doesNotCompensateIdentityChangesWhenGrantTransactionRollsBack()
            throws Exception {
        FakeClient client = new FakeClient();
        PostgreSqlBackend backend = new PostgreSqlBackend("postgres", client);
        Identity identity = new Identity(
                "postgres",
                "alice",
                true,
                null,
                null,
                null
        );
        BackendTransaction transaction = backend.prepareTransaction(
                PactState.empty(),
                new PactState(Set.of(), Set.of(identity))
        );

        transaction.apply();
        transaction.rollback();

        assertEquals(1, client.identityReconciliationCount);
        assertEquals(Set.of(identity), client.desiredIdentities);
    }

    private static PactState state(
            String role,
            String database,
            String... permissions
    ) {
        return new PactState(Set.of(new Access(
                role,
                new Resource("postgres", Map.of("database", database)),
                Map.of(
                        "permissions",
                        Value.object(Map.of(
                                "database",
                                Value.set(java.util.Arrays.stream(permissions)
                                        .map(Value::string)
                                        .collect(Collectors.toSet()))
                        ))
                )
        )));
    }

    private static Grant grant(
            String database,
            String role,
            Privilege privilege
    ) {
        return new Grant(new GrantTarget(database, null, null, null), role, privilege);
    }

    private static final class FakeClient implements PostgreSqlClient {
        private final Set<Grant> actual = new HashSet<>();
        private final Set<DefaultPrivilegeGrant> actualDefaults = new HashSet<>();
        private final Map<GrantTarget, String> actualOwners = new java.util.HashMap<>();
        private boolean failOwnershipValidation;
        private boolean failReferenceValidation;
        private int referenceChecks;
        private Set<Identity> desiredIdentities = Set.of();
        private final List<String> operations = new ArrayList<>();
        private boolean failOnRead;
        private String failBeforeDatabase;
        private int identityReconciliationCount;
        private final Set<ForeignServerScope> actualForeignUsages = new HashSet<>();
        private final Set<ForeignDataWrapperScope> actualForeignWrapperUsages = new HashSet<>();
        private final List<Set<String>> grantReadScopes = new ArrayList<>();
        private final List<Set<String>> grantSyncScopes = new ArrayList<>();
        private final List<Set<ForeignServerScope>> foreignServerSyncScopes = new ArrayList<>();
        private boolean failForeignAfterWrite;
        private boolean failForeignBeforeWrite;

        @Override
        public void validateReferences(Set<Grant> grants, Set<DefaultPrivilegeGrant> defaults,
                Set<Identity> identities) throws PostgreSqlClientException {
            referenceChecks++;
            if (failReferenceValidation) throw new PostgreSqlClientException("Desired reference disappeared");
        }

        @Override
        public void validateOwnerships(Set<Ownership> desired, Set<String> ensuredRoles)
                throws PostgreSqlClientException {
            if (failOwnershipValidation) throw new PostgreSqlClientException("Missing ownership reference");
        }

        @Override
        public void validateForeignServerAccess(Set<ForeignServerScope> usages,
                Set<ForeignServerScope> transitionScope, Set<ForeignDataWrapperScope> wrapperUsages,
                Set<ForeignDataWrapperScope> wrapperScope, Set<Identity> identities,
                ForeignServerWriteProgress progress) throws PostgreSqlClientException {
        }

        @Override
        public void synchronizeForeignServerAccess(Set<ForeignServerScope> transitionScope,
                Set<ForeignServerScope> usages, Set<ForeignDataWrapperScope> wrapperScope,
                Set<ForeignDataWrapperScope> wrapperUsages, ForeignServerWriteProgress progress)
                throws PostgreSqlClientException {
            foreignServerSyncScopes.add(Set.copyOf(transitionScope));
            if (failForeignBeforeWrite) {
                failForeignBeforeWrite = false;
                throw new PostgreSqlClientException("Foreign-server write failed before mutation");
            }
            for (ForeignServerScope scope : transitionScope) {
                progress.scopeAttempted(scope);
                actualForeignUsages.remove(scope);
                if (usages.contains(scope)) actualForeignUsages.add(scope);
            }
            for (ForeignDataWrapperScope scope : wrapperScope) {
                progress.wrapperScopeAttempted(scope);
                actualForeignWrapperUsages.remove(scope);
                if (wrapperUsages.contains(scope)) actualForeignWrapperUsages.add(scope);
            }
            if (!transitionScope.isEmpty()) operations.add("foreign-server-usages");
            if (failForeignAfterWrite) {
                failForeignAfterWrite = false;
                throw new PostgreSqlClientException("Foreign-server write response was lost");
            }
        }

        @Override
        public void synchronize(Set<String> databases, Set<Grant> desired,
                Set<DefaultPrivilegeGrant> defaults, Set<DefaultPrivilegeScope> scopes,
                Set<DefaultPrivilegeOverride> overrides, Set<Ownership> ownerships)
                throws PostgreSqlClientException {
            ownerships.forEach(owner -> actualOwners.put(owner.target(), owner.role()));
            synchronize(databases, desired, defaults, scopes, overrides);
        }

        @Override
        public Set<Grant> getManagedGrants(Set<String> databases)
                throws PostgreSqlClientException {
            grantReadScopes.add(Set.copyOf(databases));
            if (failOnRead) {
                throw new PostgreSqlClientException("test read failure");
            }
            return actual.stream()
                    .filter(grant -> databases.contains(grant.target().database()))
                    .collect(Collectors.toUnmodifiableSet());
        }

        @Override
        public Set<DefaultPrivilegeGrant> getManagedDefaultPrivileges(
                Set<DefaultPrivilegeScope> scopes
        ) {
            return actualDefaults.stream()
                    .filter(grant -> scopes.contains(grant.scope()))
                    .collect(Collectors.toUnmodifiableSet());
        }

        @Override
        public void reconcileIdentities(
                Set<Identity> previous,
                Set<Identity> desired
        ) {
            operations.add("identities");
            identityReconciliationCount++;
            desiredIdentities = Set.copyOf(desired);
        }

        @Override
        public void synchronize(
                Set<String> databases,
                Set<Grant> desired,
                Set<DefaultPrivilegeGrant> desiredDefaults,
                Set<DefaultPrivilegeScope> defaultScopes,
                Set<DefaultPrivilegeOverride> overrides
        ) throws PostgreSqlClientException {
            grantSyncScopes.add(Set.copyOf(databases));
            operations.add("grants");
            for (String database : new java.util.TreeSet<>(databases)) {
                if (database.equals(failBeforeDatabase)) {
                    failBeforeDatabase = null;
                    throw new PostgreSqlClientException("Later database unavailable");
                }
                actual.removeIf(grant -> database.equals(grant.database()));
                desired.stream().filter(grant -> database.equals(grant.database())).forEach(actual::add);
                actualDefaults.removeIf(grant -> database.equals(grant.scope().database())
                        && defaultScopes.contains(grant.scope()));
                desiredDefaults.stream().filter(grant -> database.equals(grant.scope().database()))
                        .forEach(actualDefaults::add);
            }
        }
    }
}
