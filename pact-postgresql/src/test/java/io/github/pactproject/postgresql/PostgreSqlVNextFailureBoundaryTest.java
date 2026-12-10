package io.github.pactproject.postgresql;

import io.github.pactproject.api.*;
import io.github.pactproject.api.exception.BackendDependencyException;
import io.github.pactproject.api.exception.BackendException;
import io.github.pactproject.api.exception.BackendOperationException;
import io.github.pactproject.api.value.Value;
import io.github.pactproject.postgresql.api.*;
import io.github.pactproject.postgresql.client.PostgreSqlDatabasePlan;
import io.github.pactproject.postgresql.compile.PostgreSqlPolicy;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Focused regression cases for the current plan/apply/compensate PostgreSQL API. */
class PostgreSqlVNextFailureBoundaryTest {
    private static final String ID = "pg-main";

    @Test
    void catalogFailureIsCheckedAndOccursBeforeIdentityOrAclWrites() {
        var client = new FaultClient();
        client.planFailure = new PostgreSqlDatabaseDependencyException("app", "role/catalog lookup failed", null);
        var backend = new PostgreSqlBackend(ID, client);
        var desired = new PactState(Set.of(grant("app", "missing_role", "CONNECT")),
                Set.of(new Identity(ID, "missing_role", true, null, null, null)));

        var failure = assertThrows(BackendDependencyException.class,
                () -> backend.prepareTransaction(PactState.empty(), desired));

        assertEquals("app", failure.scope().target().get("database"));
        assertTrue(client.events.isEmpty(), "planning must remain read-only when the catalog is incomplete");
        assertEquals(1, client.planCalls);
    }

    @Test
    void releasedPreviousDatabaseIsUntouchedAndLostResponseCompensatesOnlyCurrentScope() throws Exception {
        var client = new FaultClient();
        client.acl.put("old_db", Set.of("alice:CONNECT"));
        client.failAfterCommit = "new_db";
        var backend = new PostgreSqlBackend(ID, client);
        var previous = new PactState(Set.of(grant("old_db", "alice", "CONNECT")));
        var latest = new PactState(Set.of(grant("new_db", "bob", "CREATE")));

        var transition = backend.prepareTransaction(previous, latest);
        assertTrue(client.events.isEmpty(), "prepare must only read catalogs");
        assertThrows(BackendOperationException.class, transition::apply);
        assertEquals(Set.of("bob:CREATE"), client.acl.get("new_db"), "simulated server committed before response loss");

        transition.rollback();
        assertEquals(Set.of("alice:CONNECT"), client.acl.get("old_db"),
                "the removed database is outside current vNext write scope");
        assertEquals(Set.of(), client.acl.get("new_db"), "rollback must clean the attempted database");

        backend.prepareTransaction(previous, latest).apply();
        assertEquals(Set.of("bob:CREATE"), client.acl.get("new_db"));
        assertEquals(List.of("new_db", "new_db", "new_db"), client.writeDatabases);
    }

    @Test
    void sourceChangeStopsFurtherWritesAndReleasedDatabaseRemainsUntouched() throws Exception {
        var client = new FaultClient();
        var backend = new PostgreSqlBackend(ID, client);
        var desired = new PactState(Set.of(grant("a_db", "alice", "CONNECT"),
                grant("z_db", "bob", "CREATE")));
        boolean[] current = {true};
        var transition = backend.prepareTransaction(PactState.empty(), desired, Set.of(), () -> {
            if (!current[0]) throw new BackendException("source changed");
        });

        // The verifier runs before each database boundary. Simulate source release after the first commit.
        client.afterWrite = () -> current[0] = false;
        assertThrows(BackendException.class, transition::apply);
        assertEquals(List.of("a_db"), client.writeDatabases, "must not write the second database after source release");
        assertThrows(BackendException.class, transition::rollback,
                "the stale transaction must not write compensation after its source guard fails");

        // A fresh empty aggregate releases the database from PACT's write scope; it does not clean it.
        current[0] = true;
        backend.prepareTransaction(desired, PactState.empty(), Set.of(), () -> {}).apply();
        assertEquals(Set.of("alice:CONNECT"), client.acl.get("a_db"));
        assertEquals(List.of("a_db"), client.writeDatabases);
    }

    @Test
    void explicitCurrentDatabaseScopeRevokesUndeclaredAcl() throws Exception {
        var client = new FaultClient();
        client.acl.put("app", Set.of("former_role:CONNECT"));
        var backend = new PostgreSqlBackend(ID, client);
        var scopedEmpty = new PactState(Set.of(), Set.of(),
                Set.of(new Resource(ID, Map.of("database", "app"))));

        backend.prepareTransaction(PactState.empty(), scopedEmpty).apply();

        assertEquals(Set.of(), client.acl.get("app"));
        assertEquals(List.of("app"), client.writeDatabases);
    }

    private static Access grant(String database, String principal, String privilege) {
        return new Access(principal, new Resource(ID, Map.of("database", database)), Map.of("permissions",
                Value.object(Map.of("database", Value.set(Set.of(Value.string(privilege)))))));
    }

    private static final class FaultClient implements PostgreSqlClient {
        final Map<String, Set<String>> acl = new HashMap<>();
        final List<String> events = new ArrayList<>();
        final List<String> writeDatabases = new ArrayList<>();
        int planCalls;
        PostgreSqlClientException planFailure;
        String failAfterCommit;
        Runnable afterWrite = () -> {};

        @Override
        public Map<String, PostgreSqlDatabasePlan> planPolicy(PostgreSqlPolicy policy, Set<Identity> identities)
                throws PostgreSqlClientException {
            planCalls++;
            if (planFailure != null) throw planFailure;
            var plans = new HashMap<String, PostgreSqlDatabasePlan>();
            policy.databases().keySet().forEach(database -> plans.put(database,
                    new PostgreSqlDatabasePlan(database, Map.of(), Set.of(), Set.of(), Set.of())));
            return plans;
        }

        @Override
        public void synchronizePolicyDatabase(String database, List<PostgreSqlPolicy.Rule> rules, String scope,
                WriteScopeVerifier verifier) throws BackendException, PostgreSqlClientException {
            verifier.verify();
            events.add("write:" + database);
            writeDatabases.add(database);
            var grants = new HashSet<String>();
            for (var rule : rules) {
                rule.permissions().getOrDefault(io.github.pactproject.postgresql.model.GrantLevel.DATABASE, Set.of())
                        .forEach(privilege -> grants.add(rule.principal() + ":" + privilege.name()));
            }
            acl.put(database, Set.copyOf(grants));
            afterWrite.run();
            if (database.equals(failAfterCommit)) {
                failAfterCommit = null;
                throw new PostgreSqlClientException("simulated lost commit response");
            }
        }

        @Override public void reconcileIdentities(Set<Identity> previous, Set<Identity> desired) {
            events.add("identity-write");
        }
        @Override public Set<io.github.pactproject.postgresql.model.Grant> getManagedGrants(Set<String> databases) {
            throw new UnsupportedOperationException();
        }
        @Override public Set<io.github.pactproject.postgresql.model.DefaultPrivilegeGrant> getManagedDefaultPrivileges(
                Set<io.github.pactproject.postgresql.model.DefaultPrivilegeScope> scopes) {
            throw new UnsupportedOperationException();
        }
        @Override public void synchronize(Set<String> databases, Set<io.github.pactproject.postgresql.model.Grant> desired,
                Set<io.github.pactproject.postgresql.model.DefaultPrivilegeGrant> defaults,
                Set<io.github.pactproject.postgresql.model.DefaultPrivilegeScope> scopes,
                Set<io.github.pactproject.postgresql.model.DefaultPrivilegeOverride> overrides) {
            throw new UnsupportedOperationException();
        }
    }
}
