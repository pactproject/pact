package io.github.pactproject.postgresql;

import io.github.pactproject.api.*;
import io.github.pactproject.api.exception.*;
import io.github.pactproject.api.value.Value;
import io.github.pactproject.postgresql.api.*;
import io.github.pactproject.postgresql.client.PostgreSqlDatabasePlan;
import io.github.pactproject.postgresql.compile.PostgreSqlPolicy;
import io.github.pactproject.postgresql.model.*;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class PostgreSqlBackendTest {
    private static final String ID = "postgres";

    @Test
    void previewPlansProposedDatabasesWithoutWritingOrOpeningReleasedDatabases() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend(ID, client);
        var target = new GrantTarget("new", null, null, null);
        var column = new GrantTarget("new", "sales", "receipts", "total");
        var routine = new GrantTarget("new", "sales", null, null, null, new RoutineSignature("convert", "numeric"));
        var wrapper = new GrantTarget("new", null, null, null, null, null, null, "postgres_fdw", null);
        var server = new GrantTarget("new", null, null, null, null, null, null, null, "accounting");
        var wanted = new Grant(target, "alice", Privilege.CONNECT);
        var command = "GRANT CONNECT ON DATABASE \"new\" TO \"alice\"";
        var actualOwners = Map.of(target, "owner", column, "sales_role", routine, "sales_role",
                wrapper, "ops_role", server, "ops_role");
        client.previewPlans.put("new", new PostgreSqlDatabasePlan("physical-new", actualOwners,
                Set.of(), Set.of(wanted), Set.of(), List.of(command), null));

        var report = backend.preview(new PactState(Set.of(grant("old", "alice", "CONNECT"))),
                new PactState(Set.of(grant("new", "alice", "CONNECT"))));

        assertEquals(Set.of("new"), client.plannedDatabases);
        assertEquals(List.of("old"), report.actual().get("currentDatabases"));
        assertEquals(List.of("new"), report.desired().get("enteredDatabases"));
        assertEquals(List.of("old"), report.desired().get("releasedDatabases"));
        var actualDatabases = (Map<?, ?>) report.actual().get("databases");
        var actualDatabase = (Map<?, ?>) actualDatabases.get("new");
        assertEquals(actualOwners.entrySet().stream()
                .map(entry -> Map.of("target", entry.getKey(), "role", entry.getValue()))
                .collect(java.util.stream.Collectors.toSet()), new HashSet<>((List<?>) actualDatabase.get("owners")));
        assertEquals(List.of(new BackendPreview.SqlStatement("new", command)), report.sql());
        assertTrue(report.incompleteReasons().isEmpty());
        assertTrue(client.writes.isEmpty());
    }

    @Test
    void previewSuppressesAllSqlWhenIdentityEffectsAreIncomplete() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend(ID, client);
        client.previewPlans.put("app", new PostgreSqlDatabasePlan("physical-app", Map.of(), Set.of(), Set.of(),
                Set.of(), List.of("GRANT CONNECT ON DATABASE \"app\" TO \"alice\""), null));
        var identity = new Identity(ID, "alice", true, "secret-reference", "secret-version", null);
        var report = backend.preview(PactState.empty(),
                new PactState(Set.of(grant("app", "alice", "CONNECT")), Set.of(identity)));

        assertTrue(report.sql().isEmpty());
        assertFalse(report.incompleteReasons().isEmpty());
        assertFalse(report.toString().contains("secret-reference"));
        assertFalse(report.toString().contains("secret-version"));
        assertTrue(client.writes.isEmpty());
    }

    @Test
    void changedGrantReferencesAfterPreparationPreventIdentityAndAclWrites() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend(ID, client);
        var desired = new PactState(Set.of(grant("app", "alice", "CONNECT")),
                Set.of(new Identity(ID, "new_role", true, null, null, null)));
        var pending = backend.prepareTransaction(PactState.empty(), desired);
        client.failPlan = true;
        assertThrows(BackendOperationException.class, pending::apply);
        assertEquals(2, client.plans);
        assertTrue(client.writes.isEmpty());
    }

    @Test
    void freshUnchangedBatchVerifiesSourceOnceAndRetainsCompensationScope() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend(ID, client);
        var previous = new PactState(Set.of(grant("app", "alice", "CONNECT"), grant("other", "alice", "CONNECT")));
        var desired = new PactState(Set.of(grant("app", "bob", "CONNECT"), grant("other", "bob", "CONNECT")));
        client.previewPlans.put("app", unchanged("app"));
        client.previewPlans.put("other", unchanged("other"));
        client.acl.put("app", Set.of("bob:CONNECT"));
        client.acl.put("other", Set.of("bob:CONNECT"));
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        var transaction = backend.prepareTransaction(previous, desired, Set.of(), checks::incrementAndGet);

        transaction.apply();
        assertEquals(2, client.plans);
        assertEquals(1, checks.get());
        assertTrue(client.writes.isEmpty());

        transaction.rollback();
        assertEquals(List.of("other", "app"), client.writes);
        assertEquals(Map.of("app", Set.of("alice:CONNECT"), "other", Set.of("alice:CONNECT")), client.acl);
    }

    @Test
    void unchangedBatchRejectsStaleSourceAndPhysicalScopeChanges() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend(ID, client);
        var desired = new PactState(Set.of(grant("app", "alice", "CONNECT")));
        client.previewPlans.put("app", unchanged("app"));
        var stale = backend.prepareTransaction(PactState.empty(), desired, Set.of(), () -> {
            throw new BackendException("stale source");
        });
        assertEquals("stale source", assertThrows(BackendException.class, stale::apply).getMessage());
        stale.rollback();

        var moved = backend.prepareTransaction(PactState.empty(), desired);
        client.previewPlans.put("app", unchanged("replaced"));
        assertThrows(BackendOperationException.class, moved::apply);
        moved.rollback();
        assertTrue(client.writes.isEmpty());
    }

    @Test
    void unchangedPreparationStillSynchronizesFreshDriftAndRecovery() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend(ID, client);
        var desired = new PactState(Set.of(grant("app", "alice", "CONNECT")));
        client.previewPlans.put("app", unchanged("app"));
        var drift = backend.prepareTransaction(desired, desired);
        client.previewPlans.put("app", new PostgreSqlDatabasePlan("app", Map.of(), Set.of(), Set.of(),
                Set.of(), List.of(), "delegated revocation requires native cascade"));
        client.acl.put("app", Set.of("manual:CONNECT"));
        drift.apply();
        assertEquals(Set.of("alice:CONNECT"), client.acl.get("app"));

        client.previewPlans.put("app", unchanged("app"));
        backend.prepareTransaction(desired, desired, Set.of(desired)).apply();
        assertEquals(List.of("app", "app"), client.writes);
    }

    @Test
    void unchangedPlansStillRejectPhysicalDatabaseCollisions() {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend(ID, client);
        var desired = new PactState(Set.of(grant("app", "alice", "CONNECT"), grant("alias", "alice", "CONNECT")));
        client.previewPlans.put("app", unchanged("same"));
        client.previewPlans.put("alias", unchanged("same"));

        assertThrows(BackendOperationException.class, () -> backend.prepareTransaction(PactState.empty(), desired));
        assertTrue(client.writes.isEmpty());
    }

    @Test
    void existingSecretBackedIdentityMustReconcileBeforeUsingUnchangedDatabaseBatch() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend(ID, client);
        var identity = new Identity(ID, "alice", true, "source", "1", new SecretValue("password"));
        var desired = new PactState(Set.of(grant("app", "alice", "CONNECT")), Set.of(identity));
        client.previewPlans.put("app", unchanged("app"));
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        client.identitiesChanged = false;
        backend.prepareTransaction(desired.withoutSecrets(), desired, Set.of(), checks::incrementAndGet).apply();
        assertEquals(1, client.identityReconciliations);
        assertEquals(1, checks.get());
        assertTrue(client.writes.isEmpty());

        client.identitiesChanged = true;
        backend.prepareTransaction(PactState.empty(), desired).apply();
        assertEquals(List.of("identities", "app"), client.writes);
    }

    private static PostgreSqlDatabasePlan unchanged(String physicalScope) {
        return new PostgreSqlDatabasePlan(physicalScope, Map.of(), Set.of(), Set.of(), Set.of(), List.of(), null, true);
    }

    @Test
    void ownershipPreparationIsReadOnlyAndRollbackRestoresOnlyDeclaredOwners() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend(ID, client);
        var previous = new PactState(Set.of(owner("app", "old")));
        var desired = new PactState(Set.of(owner("app", "new")));
        var transaction = backend.prepareTransaction(previous, desired);
        assertTrue(client.writes.isEmpty());
        transaction.apply();
        assertEquals("new", client.owners.get("app"));
        transaction.rollback();
        assertEquals("old", client.owners.get("app"));

        var firstAssignment = backend.prepareTransaction(PactState.empty(), desired);
        firstAssignment.apply();
        firstAssignment.rollback();
        assertEquals("new", client.owners.get("app"));
        backend.prepareTransaction(desired, PactState.empty()).apply();
        assertEquals("new", client.owners.get("app"));
    }

    @Test
    void recoveryAndPreviousReferencesDoNotReincludeReleasedDatabases() throws Exception {
        var client = new FakeClient();
        client.acl.put("old", Set.of("alice:CONNECT"));
        client.acl.put("uncertain", Set.of("bob:CREATE"));
        var backend = new PostgreSqlBackend(ID, client);
        var pending = backend.prepareTransaction(new PactState(Set.of(grant("old", "alice", "CONNECT"))),
                new PactState(Set.of(grant("new", "eve", "CONNECT"))),
                Set.of(new PactState(Set.of(grant("uncertain", "bob", "CREATE")))));
        pending.apply();
        pending.rollback();
        assertEquals(Map.of("old", Set.of("alice:CONNECT"), "uncertain", Set.of("bob:CREATE"), "new", Set.of()),
                client.acl);
        assertEquals(List.of("new", "new"), client.writes);
    }

    @Test
    void compensatesCommittedDatabaseWhenLaterDatabaseFailsAndAllowsRetry() throws Exception {
        var client = new FakeClient();
        client.failAfterDatabase = "z";
        var backend = new PostgreSqlBackend(ID, client);
        var previous = new PactState(Set.of(grant("a", "alice", "CONNECT")));
        var desired = new PactState(Set.of(grant("a", "bob", "CREATE"), grant("z", "bob", "CONNECT")));
        var pending = backend.prepareTransaction(previous, desired);
        assertThrows(BackendOperationException.class, pending::apply);
        assertEquals(Map.of("a", Set.of("bob:CREATE"), "z", Set.of("bob:CONNECT")), client.acl);
        pending.rollback();
        assertEquals(Map.of("a", Set.of("alice:CONNECT"), "z", Set.of()), client.acl);
        assertEquals(List.of("a", "z", "z", "a"), client.writes);
        backend.prepareTransaction(previous, desired).apply();
        assertEquals(Map.of("a", Set.of("bob:CREATE"), "z", Set.of("bob:CONNECT")), client.acl);
    }

    @Test
    void rollbackRestoresDeclaredStateAndCleansAttemptedDatabaseInsteadOfSnapshot() throws Exception {
        var client = new FakeClient();
        client.acl.put("a", Set.of("drift:CREATE"));
        var backend = new PostgreSqlBackend(ID, client);
        var previous = new PactState(Set.of(grant("a", "alice", "CONNECT")));
        var desired = new PactState(Set.of(grant("a", "bob", "CREATE"), grant("z", "alice", "CONNECT")));
        var pending = backend.prepareTransaction(previous, desired);
        pending.apply();
        pending.rollback();
        assertEquals(Map.of("a", Set.of("alice:CONNECT"), "z", Set.of()), client.acl);
    }

    @Test
    void explicitScopeWithoutUsersRevokesWhileLastReferenceRemovalMakesNoWrites() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend(ID, client);
        var desired = new PactState(Set.of(grant("app_*", "alice", "CONNECT")));
        backend.apply(desired);
        backend.prepareTransaction(desired, PactState.empty()).apply();
        assertEquals(Set.of("alice:CONNECT"), client.acl.get("app_*"));
        var scope = new PactState(Set.of(), Set.of(), Set.of(new Resource(ID, Map.of("database", "app_*"))));
        backend.apply(scope);
        assertEquals(Set.of(), client.acl.get("app_*"));
        assertEquals(List.of("app_*", "app_*"), client.writes);
    }

    @Test
    void changedSourcePreventsSubsequentApplyAndCompensation() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend(ID, client);
        var desired = new PactState(Set.of(grant("app", "alice", "CONNECT"), grant("later", "eve", "CONNECT")));
        var pending = backend.prepareTransaction(PactState.empty(), desired, Set.of(), () -> {
            if (!client.writes.isEmpty()) throw new BackendException("source changed");
        });
        assertThrows(BackendException.class, pending::apply);
        assertThrows(BackendException.class, pending::rollback);
        assertEquals(List.of("app"), client.writes);
    }

    @Test
    void migratesUnversionedLiteralNamesAndRejectsLegacyDefaultsAndUnknownVersions() throws Exception {
        var backend = new PostgreSqlBackend(ID, new FakeClient());
        var resource = new Resource(ID, Map.of("database", "app*", "schema", "sc?", "table", "*\\?"));
        var original = new PactState(Set.of(new Access("role", resource, Map.of())));
        var result = backend.restoreAppliedSnapshot(original, null);
        assertEquals(Map.of("database", "app*", "schema", "sc\\?", "table", "\\*\\\\\\?"),
                result.accesses().iterator().next().resource().target());
        assertEquals(result, backend.restoreAppliedSnapshot(result, backend.appliedStateFormat()));
        assertThrows(BackendException.class, () -> backend.restoreAppliedSnapshot(original, "unknown"));
        var defaults = new PactState(Set.of(new Access("role", resource, Map.of("defaultPrivileges", Value.object(Map.of())))));
        assertThrows(ValidationException.class, () -> backend.restoreAppliedSnapshot(defaults, null));
        assertThrows(ValidationException.class, () -> backend.apply(defaults));
    }

    @Test
    void reconcilesIdentityBeforeAclAndKeepsAccountAfterCompensation() throws Exception {
        var client = new FakeClient();
        var backend = new PostgreSqlBackend(ID, client);
        var desired = new PactState(Set.of(grant("app", "alice", "CONNECT")),
                Set.of(new Identity(ID, "alice", true, null, null, null)));
        var transaction = backend.prepareTransaction(PactState.empty(), desired);
        transaction.apply();
        transaction.rollback();
        assertEquals(List.of("identities", "app", "app"), client.writes);
    }

    private static Access grant(String database, String role, String privilege) {
        return new Access(role, new Resource(ID, Map.of("database", database)),
                Map.of("permissions", Value.object(Map.of("database", Value.set(Set.of(Value.string(privilege)))))));
    }

    private static Access owner(String database, String role) {
        return new Access(role, new Resource(ID, Map.of("database", database)),
                Map.of("ownership", Value.set(Set.of(Value.string("database")))));
    }

    private static final class FakeClient implements PostgreSqlClient {
        final List<String> writes = new ArrayList<>();
        final Map<String, Set<String>> acl = new HashMap<>();
        final Map<String, String> owners = new HashMap<>();
        final Map<String, PostgreSqlDatabasePlan> previewPlans = new HashMap<>();
        Set<String> plannedDatabases;
        int plans;
        boolean failPlan;
        boolean identitiesChanged = true;
        int identityReconciliations;
        String failAfterDatabase;

        @Override public Map<String, PostgreSqlDatabasePlan> planPolicy(PostgreSqlPolicy policy, Set<Identity> identities)
                throws PostgreSqlClientException {
            plans++;
            if (failPlan) throw new PostgreSqlClientException("catalog unavailable");
            plannedDatabases = Set.copyOf(policy.databases().keySet());
            Map<String, PostgreSqlDatabasePlan> planned = new HashMap<>();
            policy.databases().forEach((database, rules) ->
                    planned.put(database, previewPlans.getOrDefault(database,
                            new PostgreSqlDatabasePlan(database, Map.of(), Set.of(), Set.of(), Set.of()))));
            return planned;
        }

        @Override
        public void synchronizePolicyDatabase(String database, List<PostgreSqlPolicy.Rule> rules, String scope,
                WriteScopeVerifier verifier) throws BackendException, PostgreSqlClientException {
            verifier.verify();
            writes.add(database);
            Set<String> privileges = new HashSet<>();
            for (var rule : rules) {
                for (var permission : rule.permissions().getOrDefault(GrantLevel.DATABASE, Set.of())) {
                    privileges.add(rule.principal() + ":" + permission.name());
                }
                if (!rule.ownership().isEmpty()) owners.put(database, rule.principal());
            }
            acl.put(database, Set.copyOf(privileges));
            if (database.equals(failAfterDatabase)) {
                failAfterDatabase = null;
                throw new PostgreSqlClientException("lost result");
            }
        }

        @Override public void reconcileIdentities(Set<Identity> previous, Set<Identity> desired) {
            writes.add("identities");
        }

        @Override public boolean reconcileIdentities(Set<Identity> previous, Set<Identity> desired,
                WriteScopeVerifier verifier) throws BackendException {
            identityReconciliations++;
            if (identitiesChanged) {
                verifier.verify();
                reconcileIdentities(previous, desired);
            }
            return identitiesChanged;
        }

        @Override public Set<Grant> getManagedGrants(Set<String> databases) { throw new UnsupportedOperationException(); }
        @Override public Set<DefaultPrivilegeGrant> getManagedDefaultPrivileges(Set<DefaultPrivilegeScope> scopes) {
            throw new UnsupportedOperationException();
        }
        @Override public void synchronize(Set<String> databases, Set<Grant> desired, Set<DefaultPrivilegeGrant> defaults,
                Set<DefaultPrivilegeScope> scopes, Set<DefaultPrivilegeOverride> overrides) {
            throw new UnsupportedOperationException();
        }
    }
}
