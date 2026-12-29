package io.github.pactproject.grafana;

import io.github.pactproject.api.Identity;
import io.github.pactproject.api.PactState;
import io.github.pactproject.core.InMemoryUnitStore;
import io.github.pactproject.core.UnitEngine;
import io.github.pactproject.grafana.model.*;
import io.github.pactproject.spi.BackendException;
import io.github.pactproject.spi.Declaration;
import org.junit.jupiter.api.Test;

import java.util.*;

import static io.github.pactproject.core.UnitEngine.Status.*;
import static io.github.pactproject.grafana.GrafanaCompilerTest.*;
import static io.github.pactproject.grafana.model.GrafanaResource.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class GrafanaUnitsTest {
    private final FakeGrafanaClient client = new FakeGrafanaClient();
    private final GrafanaResource folder = client.add(FOLDER, "reports", "Reports", "");
    private final GrafanaResource dashboard = client.add(DASHBOARD, "cpu", "CPU", "reports");
    private final InMemoryUnitStore store = new InMemoryUnitStore();
    private final UnitEngine engine = new UnitEngine("test", store);
    private final GrafanaUnits backend = units("1");
    private final Declaration<PactState> view = new Declaration<>("team/a",
            state(access("alice", Map.of("folder", "Reports"), "View")));
    private final Declaration<PactState> edit = new Declaration<>("team/b",
            state(access("alice", Map.of("folderUid", "reports"), "Edit")));
    private final Declaration<PactState> cpu = new Declaration<>("team/c",
            state(access("bob", Map.of("dashboardUid", "cpu"), "Admin")));

    private GrafanaUnits units(String org) {
        return new GrafanaUnits("monitoring", GrafanaConfig.from(Map.of("endpoint", "https://example.test",
                "org-id", org, "token", "private-token")), client);
    }

    @Test void previewAggregatesAliasesAndFinalRemovalVerifiesAndReleases() throws Exception {
        var sources = List.of(view, edit);
        var preview = engine.preview(backend, sources);
        assertEquals(1, preview.size());
        assertEquals("folder/reports", preview.getFirst().unitId());
        assertEquals(1, preview.getFirst().report().orElseThrow().lines().count());
        assertTrue(store.load("test", "monitoring").isEmpty());
        assertEquals(0, client.writes);
        assertEquals(APPLIED, engine.reconcile(backend, sources, () -> {}).getFirst().status());
        assertEquals(List.of(GrafanaPermission.user(10, 2)), client.acls.get(folder));
        assertFalse(store.load("test", "monitoring").toString().contains("private-token"));
        assertEquals(APPLIED, engine.reconcile(backend, List.of(edit, view), () -> {}).getFirst().status());
        engine.reconcile(backend, List.of(view), () -> {});
        assertEquals(List.of(GrafanaPermission.user(10, 1)), client.acls.get(folder));
        var restarted = new UnitEngine("test", store);
        assertEquals(RELEASED, restarted.reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertTrue(client.acls.get(folder).isEmpty());
        assertTrue(store.load("test", "monitoring").isEmpty());
        backend.close();
        assertEquals(1, client.closes);
        assertEquals(3, client.writes);
    }

    @Test void acceptedTargetCanBeReleasedAfterLostResponse() throws Exception {
        client.lostResponses.add(1);
        assertEquals(FAILED, engine.reconcile(backend, List.of(view), () -> {}).getFirst().status());
        var restarted = new UnitEngine("test", store);
        var recovered = restarted.reconcile(backend, List.of(cpu), () -> {});
        assertEquals(List.of(RELEASED, APPLIED), recovered.stream().map(UnitEngine.Result::status).toList());
        assertEquals(3, client.writes);
        assertTrue(client.acls.get(folder).isEmpty());
        assertEquals(APPLIED, restarted.reconcile(backend, List.of(edit), () -> {}).getFirst().status());
        assertEquals(List.of(GrafanaPermission.user(10, 2)), client.acls.get(folder));
        client.lostResponses.add(6);
        assertEquals(FAILED, restarted.reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertEquals(RELEASED, restarted.reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertEquals(6, client.writes);
    }

    @Test void rejectsUnsupportedInputAndIsolatesAclReadFailures() throws Exception {
        var identity = new Identity("monitoring", "alice", true, null, null, null);
        var unsupported = new Declaration<>("other", new PactState(Set.of(), Set.of(identity)));
        assertThrows(BackendException.class, () -> engine.reconcile(backend, List.of(view, unsupported), () -> {}));
        var missing = new Declaration<>("other", state(access("unknown", Map.of("folder", "Reports"), "View")));
        assertThrows(BackendException.class, () -> engine.reconcile(backend, List.of(view, missing), () -> {}));
        client.failedRead = dashboard;
        var results = engine.reconcile(backend, List.of(view, cpu), () -> {});
        assertEquals(List.of(APPLIED, FAILED), results.stream().map(UnitEngine.Result::status).toList());
        assertEquals(Set.of("folder/reports"), store.load("test", "monitoring").keySet());
        assertEquals(1, client.writes);
    }

    @Test void changedOrganizationOrReplacementCannotInheritCleanupAuthority() throws Exception {
        engine.reconcile(backend, List.of(view), () -> {});
        assertThrows(BackendException.class, () -> engine.reconcile(units("2"), List.of(), () -> {}));
        client.objects.set(0, new GrafanaObject(folder, "Archive", ""));
        var replacement = client.add(FOLDER, "new", "Reports", "");
        client.acls.put(replacement, List.of(GrafanaPermission.user(20, 4)));
        assertEquals(FAILED, engine.reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertEquals(1, client.writes);
        var results = engine.reconcile(backend, List.of(view), () -> {});
        assertEquals(List.of(APPLIED, RELEASED), results.stream().map(UnitEngine.Result::status).toList());
        assertEquals(List.of(GrafanaPermission.user(10, 1)), client.acls.get(replacement));
        assertEquals(List.of(GrafanaPermission.user(10, 1)), client.acls.get(folder));
        assertEquals(2, client.writes);
    }

    @Test void namedDashboardMovedOutsideItsParentIsReleasedWithoutRevocation() throws Exception {
        var title = new Declaration<>("team/c", state(access("bob", Map.of(
                "folder", "Reports", "dashboard", "CPU"), "Admin")));
        engine.reconcile(backend, List.of(title), () -> {});
        client.objects.set(1, new GrafanaObject(dashboard, "CPU", ""));
        var restarted = new UnitEngine("test", store);
        assertEquals(RELEASED, restarted.reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertEquals(List.of(GrafanaPermission.user(20, 4)), client.acls.get(dashboard));
        assertEquals(1, client.writes);
    }

    @Test void loginReplacementAfterValidationRequiresFreshResolutionBeforeWrite() throws Exception {
        var result = engine.reconcile(backend, List.of(cpu),
                () -> client.users.set(1, new GrafanaUser(30, "bob")));
        assertEquals(FAILED, result.getFirst().status());
        assertEquals(0, client.writes);
        assertEquals(APPLIED, engine.reconcile(backend, List.of(cpu), () -> {}).getFirst().status());
        assertEquals(List.of(GrafanaPermission.user(30, 4)), client.acls.get(dashboard));
        assertEquals(RELEASED, engine.reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertTrue(client.acls.get(dashboard).isEmpty());
    }

    @Test void sharesOneCatalogPerPhaseWithoutReusingItAcrossPasses() throws Exception {
        var sources = List.of(view, cpu);
        assertEquals(2, engine.preview(backend, sources).size());
        assertEquals(1, client.objectReads);
        assertEquals(0, client.writes);
        var applied = engine.reconcile(backend, sources, () -> {});
        assertEquals(List.of(APPLIED, APPLIED), applied.stream().map(UnitEngine.Result::status).toList());
        assertEquals(3, client.objectReads);
        assertEquals(2, client.writes);
        client.aclReads = 0;
        var repeated = engine.reconcile(backend, sources, () -> {});
        assertEquals(List.of(APPLIED, APPLIED), repeated.stream().map(UnitEngine.Result::status).toList());
        assertEquals(2, client.aclReads);
        assertEquals(4, client.objectReads);
        assertEquals(2, client.writes);
        client.users.set(1, new GrafanaUser(30, "bob"));
        engine.reconcile(backend, sources, () -> {});
        assertEquals(6, client.objectReads);
        assertEquals(client.objectReads, client.userReads);
        assertEquals(List.of(GrafanaPermission.user(30, 4)), client.acls.get(dashboard));
        assertEquals(3, client.writes);
    }

    @Test void matchingAclStillChecksAdoptionAndReleaseAndRepairsLaterDrift() throws Exception {
        client.acls.put(folder, List.of(GrafanaPermission.user(10, 1)));
        assertEquals(APPLIED, engine.reconcile(backend, List.of(view), () -> {}).getFirst().status());
        assertEquals(2, client.aclReads);
        assertEquals(0, client.writes);

        client.acls.put(folder, List.of());
        engine.reconcile(backend, List.of(view), () -> {});
        assertEquals(1, client.writes);
        assertEquals(List.of(GrafanaPermission.user(10, 1)), client.acls.get(folder));
        client.acls.put(folder, List.of());
        client.aclReads = 0;
        assertEquals(RELEASED, engine.reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertEquals(2, client.aclReads);
        assertEquals(1, client.writes);
    }

    @Test void equalPermissionLoginSwapBlocksEveryUnitEvenWhenMergedAclIsUnchanged() throws Exception {
        var both = new Declaration<>("team/both", state(
                access("bob", Map.of("folder", "Reports"), "View"),
                access("alice", Map.of("dashboardUid", "cpu"), "Admin")));
        var sources = List.of(view, cpu, both);
        var result = engine.reconcile(backend, sources, () -> {
            client.users.set(0, new GrafanaUser(20, "alice"));
            client.users.set(1, new GrafanaUser(10, "bob"));
        });
        assertEquals(List.of(FAILED, FAILED), result.stream().map(UnitEngine.Result::status).toList());
        assertEquals(2, client.objectReads);
        assertEquals(0, client.writes);
        engine.reconcile(backend, sources, () -> {});
        assertEquals(4, client.objectReads);
        assertEquals(2, client.writes);
    }

    @Test void changedCleanupSelectorBlocksRemovalButNotAnIndependentFolder() throws Exception {
        var title = new Declaration<>("team/c", state(access("bob", Map.of(
                "folder", "Reports", "dashboard", "CPU"), "Admin")));
        engine.reconcile(backend, List.of(title), () -> {});
        var result = engine.reconcile(backend, List.of(view),
                () -> client.objects.set(1, new GrafanaObject(dashboard, "CPU", "")));
        assertEquals(List.of(APPLIED, FAILED), result.stream().map(UnitEngine.Result::status).toList());
        assertEquals(2, client.writes);
        assertEquals(List.of(GrafanaPermission.user(10, 1)), client.acls.get(folder));
        assertEquals(List.of(GrafanaPermission.user(20, 4)), client.acls.get(dashboard));
    }

    @Test void cleanupRechecksActiveLoginsAfterSiblingRelease() throws Exception {
        var sibling = client.add(FOLDER, "retired", "Retired", "");
        var retired = new Declaration<>("team/d", state(access("alice", Map.of("folderUid", "retired"), "View")));
        engine.reconcile(backend, List.of(cpu, view, retired), () -> {});
        var result = engine.reconcile(backend, List.of(cpu), () -> {
            if (client.writes == 4) client.users.set(1, new GrafanaUser(30, "bob"));
        });
        assertEquals(List.of(RELEASED, FAILED, APPLIED), result.stream().map(UnitEngine.Result::status).toList());
        assertTrue(client.acls.get(folder).isEmpty());
        assertEquals(List.of(GrafanaPermission.user(10, 1)), client.acls.get(sibling));
        assertEquals(4, client.writes);
    }

    @Test void rechecksCleanupAfterAnotherUnitWrites() throws Exception {
        var title = new Declaration<>("team/c", state(access("bob", Map.of(
                "folder", "Reports", "dashboard", "CPU"), "Admin")));
        engine.reconcile(backend, List.of(title), () -> {});
        var result = engine.reconcile(backend, List.of(view), () -> {
            if (client.writes == 2) client.objects.set(1, new GrafanaObject(dashboard, "CPU", ""));
        });
        assertEquals(List.of(APPLIED, FAILED), result.stream().map(UnitEngine.Result::status).toList());
        assertEquals(2, client.writes);
        assertEquals(List.of(GrafanaPermission.user(20, 4)), client.acls.get(dashboard));
        var retry = engine.reconcile(backend, List.of(view), () -> {});
        assertEquals(List.of(APPLIED, RELEASED), retry.stream().map(UnitEngine.Result::status).toList());
        assertEquals(List.of(GrafanaPermission.user(20, 4)), client.acls.get(dashboard));
    }
}
