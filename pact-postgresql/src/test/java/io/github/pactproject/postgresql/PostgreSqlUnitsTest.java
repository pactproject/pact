package io.github.pactproject.postgresql;

import io.github.pactproject.api.Access;
import io.github.pactproject.api.Identity;
import io.github.pactproject.api.SecretValue;
import io.github.pactproject.core.UnitEngine;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.UnitStateProvider;
import io.github.pactproject.api.Resource;
import io.github.pactproject.core.InMemoryUnitStore;
import io.github.pactproject.kubernetes.compile.DataAccessCompiler;
import io.github.pactproject.postgresql.client.PostgreSqlDatabasePlan;
import io.github.pactproject.postgresql.compile.PostgreSqlPolicy;
import io.github.pactproject.postgresql.model.DefaultPrivilegeType;
import io.github.pactproject.postgresql.model.Privilege;
import io.github.pactproject.spi.BackendException;
import io.github.pactproject.spi.Declaration;
import org.junit.jupiter.api.Test;

import java.util.*;

import static io.github.pactproject.core.UnitEngine.Status.*;
import static io.github.pactproject.postgresql.PostgreSqlFixture.grant;
import static org.junit.jupiter.api.Assertions.*;

class PostgreSqlUnitsTest {
    private static PactState defaults(String schema, Map<String, ?> fields) {
        return new DataAccessCompiler().compile(List.of(Map.of("resources", List.of(Map.of(
                "postgres", Map.of("database", "a", "schema", schema),
                "access", List.of(Map.of("users", List.of("alice"), "defaultPrivileges", fields)))))));
    }

    @Test void unitCompilerKeepsCreatorUnresolvedAndSharesRoutines() {
        var state = defaults("sales", Map.of("permissions", Map.of("function", List.of("EXECUTE"),
                "procedure", List.of("EXECUTE"), "sequence", List.of("USAGE"))));
        var rule = PostgreSqlPolicy.compileUnits(state, "postgres").databases().get("a").getFirst();
        assertNull(rule.defaults().creator());
        assertEquals(Map.of(DefaultPrivilegeType.ROUTINES, Set.of(Privilege.EXECUTE),
                DefaultPrivilegeType.SEQUENCES, Set.of(Privilege.USAGE)), rule.defaults().permissions());
    }

    @Test void invalidDefaultsNeverAuthorizeAWrite() {
        var permissions = Map.of("table", List.of("SELECT"));
        for (var invalid : List.of(
                defaults("sales*", Map.of("permissions", permissions)),
                defaults("sales", Map.of("creator", "PUBLIC", "permissions", permissions)),
                defaults("sales", Map.of("typo", "owner", "permissions", permissions)),
                defaults("sales", Map.of("permissions", Map.of("column", List.of("SELECT")))),
                defaults("sales", Map.of("permissions", Map.of("table", List.of("EXECUTE")))))) {
            assertThrows(BackendException.class, () -> engine.reconcile(backend,
                    List.of(b, new Declaration<>("invalid", invalid)), () -> {}));
        }
        assertTrue(client.writes.isEmpty());
    }

    private final PostgreSqlFixture.FakeClient client = new PostgreSqlFixture.FakeClient();
    private final PostgreSqlUnits backend = new PostgreSqlUnits("postgres", client);
    private final InMemoryUnitStore store = new InMemoryUnitStore();
    private final UnitEngine engine = new UnitEngine("test", store);
    private final Declaration<PactState> a = new Declaration<>("one", new PactState(Set.of(grant("a", "alice", "CONNECT"))));
    private final Declaration<PactState> b = new Declaration<>("two", new PactState(Set.of(grant("b", "bob", "CONNECT"))));

    PostgreSqlUnitsTest() {
        client.previewPlans.put("a", plan("1"));
        client.previewPlans.put("b", plan("2"));
    }

    private static PostgreSqlDatabasePlan plan(String scope) {
        return new PostgreSqlDatabasePlan(scope, Map.of(), Set.of(), Set.of(), Set.of(), List.of("SQL " + scope), null);
    }

    @Test void previewIsReadOnlyAndRetriesRecheckEveryDatabase() throws Exception {
        var both = List.of(a, b);
        assertEquals("SQL 1;", engine.preview(backend, both).getFirst().report().orElseThrow());
        assertTrue(store.load("test", "postgres").isEmpty());
        assertTrue(client.writes.isEmpty());
        client.failAfterDatabase = "b";
        var first = engine.reconcile(backend, both, () -> {});
        assertEquals(List.of(APPLIED, FAILED), first.stream().map(UnitEngine.Result::status).toList());
        assertTrue(store.load("test", "postgres").containsKey("database/b"));
        assertEquals(List.of("a", "b"), client.validated);
        var retry = engine.reconcile(backend, both, () -> {});
        assertEquals(List.of(APPLIED, APPLIED), retry.stream().map(UnitEngine.Result::status).toList());
        assertTrue(store.load("test", "postgres").containsKey("database/b"));
        assertEquals(List.of("a", "b", "a", "b"), client.validated);
        var changed = new Declaration<>("one", new PactState(Set.of(grant("a", "alice", "CREATE"))));
        engine.reconcile(backend, List.of(b, changed), () -> {});
        assertEquals(List.of("a", "b", "a", "b", "a", "b"), client.validated);
        assertEquals(2, client.plans, "Only dry-run computes SQL previews");
        assertEquals(List.of("a", "b", "a", "b", "a", "b"), client.writes);
        assertEquals(Set.of("alice:CREATE"), client.acl.get("a"));
    }

    @Test void removingOneSourceKeepsTheOtherSourcesGrant() throws Exception {
        var spec = Map.<String, Object>of("resources", List.of(Map.of(
                "postgres", Map.of("database", "a"),
                "access", List.of(Map.of("users", List.of("alice", "bob"),
                        "permissions", Map.of("database", List.of("CONNECT")))))));
        var state = new DataAccessCompiler().compile(List.of(spec));
        var combined = List.of(a, new Declaration<>("two", state));
        engine.reconcile(backend, combined, () -> {});
        assertEquals(Set.of("alice:CONNECT", "bob:CONNECT"), client.acl.get("a"));
        engine.reconcile(backend, List.of(a), () -> {});
        assertEquals(Set.of("alice:CONNECT"), client.acl.get("a"));
    }

    @Test void replacementIsRejectedOnRepeatAndAfterRestart() throws Exception {
        engine.reconcile(backend, List.of(a), () -> {});
        client.previewPlans.put("a", plan("3"));
        for (var runner : List.of(engine, new UnitEngine("test", store))) {
            var result = runner.reconcile(backend, List.of(a), () -> {});
            assertEquals(FAILED, result.getFirst().status());
        }
        assertEquals(FAILED, engine.reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertTrue(store.load("test", "postgres").containsKey("database/a"));
        assertEquals(List.of("a"), client.writes);
        assertEquals(List.of("a"), client.validated);
        assertEquals(0, client.plans);
    }

    @Test void incompleteForecastDoesNotPreventNativeApply() throws Exception {
        client.previewPlans.put("a", new PostgreSqlDatabasePlan("1", Map.of(), Set.of(), Set.of(), Set.of()));
        var result = engine.preview(backend, List.of(a)).getFirst();
        assertTrue(result.report().orElseThrow().contains("did not provide an executable SQL plan"));
        assertTrue(client.validated.isEmpty());
        assertEquals(APPLIED, engine.reconcile(backend, List.of(a), () -> {}).getFirst().status());
        assertEquals(1, client.plans);
        assertEquals(List.of("a"), client.writes);
    }

    @Test void invalidSiblingIsIsolatedAndReportsAllContributors() throws Exception {
        client.invalidDatabase = "b";
        var declarations = List.of(a, b, new Declaration<>("three", b.value()));
        var results = engine.reconcile(backend, declarations, () -> {});
        assertEquals(List.of(APPLIED, FAILED), results.stream().map(UnitEngine.Result::status).toList());
        var failure = results.getLast().failure().orElseThrow();
        assertEquals(Set.of("two", "three"), failure.origins());
        assertEquals("Unknown PostgreSQL role bob in b", failure.getMessage());
        assertEquals(List.of("a"), client.writes);
        assertEquals(Set.of("database/a"), store.load("test", "postgres").keySet());
    }

    @Test void snapshotReportsOnlyDeclarationsReferencingMissingRoleAndNeverCleansBlockedBackend() throws Exception {
        var runtime = new UnitEngine("test", store, List.of(backend), Set.of("postgres"));
        var other = new Declaration<>("three", new PactState(Set.of(grant("b", "alice", "CONNECT"))));
        client.invalidDatabase = "b";
        var snapshot = new UnitStateProvider.Snapshot(
                Map.of("postgres", List.of(a, b, other)), Set.of());
        var report = runtime.reconcile(snapshot, () -> {});
        assertEquals(Set.of("postgres"), report.failed());
        assertEquals(List.of(new UnitStateProvider.Diagnostic(
                "two", "postgres", "Unknown PostgreSQL role bob in b")), report.diagnostics());
        assertEquals(List.of("a"), client.writes);
        var blocked = new UnitStateProvider.Snapshot(
                Map.of(), Set.of("postgres"));
        assertEquals(Set.of("postgres"), runtime.reconcile(blocked, () -> {}).failed());
        assertEquals(List.of("a"), client.writes);
        assertTrue(store.load("test", "postgres").containsKey("database/a"));
        var empty = new UnitStateProvider.Snapshot(Map.of(), Set.of());
        assertTrue(runtime.reconcile(empty, () -> {}).failed().isEmpty());
        assertTrue(store.load("test", "postgres").isEmpty());
    }

    @Test void identicalPatternsAndChangedOriginsRecheckActualGrants() throws Exception {
        var access = new Access("alice", new Resource("postgres",
                Map.of("database", "a", "schema", "sales_*")), a.value().accesses().iterator().next().attributes());
        for (String origin : List.of("one", "two")) {
            engine.reconcile(backend, List.of(new Declaration<>(origin, new PactState(Set.of(access)))), () -> {});
        }
        assertEquals(List.of("a", "a"), client.validated);
        assertEquals(List.of("a", "a"), client.writes);
    }

    @Test void explicitEmptyScopeStillParticipates() throws Exception {
        engine.reconcile(backend, List.of(a), () -> {});
        var scope = new Resource("postgres", Map.of("database", "a"));
        var empty = new Declaration<>("one", new PactState(Set.of(), Set.of(), Set.of(scope)));
        assertEquals(APPLIED, engine.reconcile(backend, List.of(empty), () -> {}).getFirst().status());
        assertTrue(client.acl.get("a").isEmpty());
        assertTrue(store.load("test", "postgres").containsKey("database/a"));
        client.acl.put("a", Set.of("manual:CONNECT"));
        assertEquals(RELEASED, engine.reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertTrue(client.acl.get("a").isEmpty());
        assertTrue(store.load("test", "postgres").isEmpty());
        assertTrue(engine.reconcile(backend, List.of(), () -> {}).isEmpty());
    }

    @Test void finalCleanupRetriesAfterLostResponseWithoutTouchingOtherDatabases() throws Exception {
        engine.reconcile(backend, List.of(a, b), () -> {});
        var preview = engine.preview(backend, List.of(b)).getFirst().report().orElseThrow();
        assertTrue(preview.lines().anyMatch(s -> s.contains("Last database reference")));
        assertEquals(Set.of("alice:CONNECT"), client.acl.get("a"));
        client.failAfterDatabase = "a";
        assertEquals(List.of(FAILED, APPLIED), engine.reconcile(backend, List.of(b), () -> {})
                .stream().map(UnitEngine.Result::status).toList());
        var pending = store.load("test", "postgres").get("database/a");
        assertNotNull(pending);
        assertTrue(client.acl.get("a").isEmpty());
        client.acl.put("a", Set.of("manual:CREATE"));
        var restarted = new UnitEngine("test", store);
        assertEquals(RELEASED, restarted.reconcile(backend, List.of(b), () -> {}).getFirst().status());
        assertTrue(client.acl.get("a").isEmpty());
        assertEquals(Set.of("bob:CONNECT"), client.acl.get("b"));
        assertEquals(Set.of("database/b"), store.load("test", "postgres").keySet());
    }

    @Test void adoptedScopeSurvivesInterruptionBeforeFirstDatabaseWrite() throws Exception {
        client.acl.put("a", Set.of("manual:CONNECT"));
        assertThrows(BackendException.class, () -> engine.reconcile(backend, List.of(a), () -> {
            if (store.load("test", "postgres").containsKey("database/a")) throw new BackendException("Source changed");
        }));
        assertTrue(client.writes.isEmpty());
        assertTrue(store.load("test", "postgres").containsKey("database/a"));
        assertEquals(RELEASED, new UnitEngine("test", store).reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertTrue(client.acl.get("a").isEmpty());
        assertTrue(store.load("test", "postgres").isEmpty());
        assertEquals("42", store.bindings("test").get("postgres").scope());
    }

    @Test void failedFirstWriteStillAuthorizesDatabaseCleanup() throws Exception {
        client.failAfterDatabase = "a";
        assertEquals(FAILED, engine.reconcile(backend, List.of(a), () -> {}).getFirst().status());
        assertEquals(RELEASED, new UnitEngine("test", store).reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertEquals(List.of("a", "a"), client.writes);
        assertTrue(store.load("test", "postgres").isEmpty());
    }

    @Test void postgresOwnsRoleOrderingAndRecoversAfterClusterFailure() throws Exception {
        client.previewPlans.put("a", plan("postgresql:42:1"));
        var role = new Identity("postgres", "alice", true, null, null, null);
        var source = new Declaration<>("roles", new PactState(Set.of(), Set.of(role)));
        var inputs = List.of(a, source);
        client.invalidDatabase = "a";
        assertEquals(List.of(APPLIED, FAILED), engine.reconcile(backend, inputs, () -> {})
                .stream().map(UnitEngine.Result::status).toList());
        assertEquals(List.of("identities"), client.writes);
        client.writes.clear();
        client.invalidDatabase = null;
        client.failCluster = true;
        var failed = engine.reconcile(backend, inputs, () -> {});
        assertEquals(FAILED, failed.getFirst().status());
        assertEquals(List.of("identities"), client.writes);
        client.failCluster = false;
        var retry = new UnitEngine("test", store);
        assertEquals(List.of(APPLIED, APPLIED), retry.reconcile(backend, inputs, () -> {})
                .stream().map(UnitEngine.Result::status).toList());
        assertEquals(List.of("identities", "identities", "a"), client.writes);
        assertEquals(List.of(APPLIED, APPLIED), retry.reconcile(backend, inputs, () -> {})
                .stream().map(UnitEngine.Result::status).toList());
        assertThrows(BackendException.class, () -> retry.reconcile(backend, List.of(source, source, a), () -> {}));
    }

    @Test void clusterBindingIsCheckedBeforeWritingAndRemovingIdentityRetainsAccount() throws Exception {
        var role = new Identity("postgres", "alice", true, null, null, null);
        var inputs = List.of(new Declaration<>("roles", new PactState(Set.of(), Set.of(role))));
        assertEquals(APPLIED, engine.reconcile(backend, inputs, () -> {}).getFirst().status());
        client.clusterId = "43";
        assertThrows(BackendException.class, () -> engine.reconcile(backend, inputs, () -> {}));
        client.clusterId = "42";
        assertEquals(RELEASED, engine.reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertEquals(List.of("identities"), client.writes);
        assertTrue(store.load("test", "postgres").isEmpty());
    }

    @Test void unknownPasswordOutcomeForcesCurrentSecretEvenWhenTheVersionReverts() throws Exception {
        var old = new Identity("postgres", "alice", true, "ns/secret", "1", new SecretValue("first-private"));
        var changed = new Identity("postgres", "alice", true, "ns/secret", "2", new SecretValue("next-private"));
        var initial = List.of(new Declaration<>("app", new PactState(Set.of(), Set.of(old))));
        var update = List.of(new Declaration<>("app", new PactState(Set.of(), Set.of(changed))));
        assertEquals(APPLIED, engine.reconcile(backend, initial, () -> {}).getFirst().status());
        client.failCluster = true;
        assertEquals(FAILED, engine.reconcile(backend, update, () -> {}).getFirst().status());
        assertEquals(Set.of(old.withoutPassword()), client.previousIdentities);
        assertNull(client.previousIdentities.iterator().next().password());
        var row = store.load("test", "postgres").get("cluster");
        assertFalse(row.state().json().contains("private"));
        client.failCluster = false;
        var retry = new UnitEngine("test", store);
        assertEquals(APPLIED, retry.reconcile(backend, initial, () -> {}).getFirst().status());
        assertTrue(client.previousIdentities.isEmpty());
    }
}
