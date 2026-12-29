package io.github.pactproject.artifactkeeper;

import io.github.pactproject.api.Access;
import io.github.pactproject.api.BackendFactory;
import io.github.pactproject.api.Identity;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.Resource;
import io.github.pactproject.api.value.Value;
import io.github.pactproject.artifactkeeper.api.ArtifactKeeperApiRepository;
import io.github.pactproject.artifactkeeper.api.ArtifactKeeperApiUser;
import io.github.pactproject.core.InMemoryUnitStore;
import io.github.pactproject.core.UnitEngine;
import io.github.pactproject.spi.BackendException;
import io.github.pactproject.spi.Declaration;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;

import static io.github.pactproject.core.UnitEngine.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class ArtifactKeeperUnitsTest {
    private static final String ID = "warehouse-east";
    private static final Resource REPO = new Resource(ID, Map.of("name", "builds"));
    private static final ArtifactKeeperConfig CONFIG = new ArtifactKeeperConfig(URI.create("https://example.invalid"), "token", 5);
    private final FakeArtifactKeeperClient client = new FakeArtifactKeeperClient(List.of(),
            List.of(new ArtifactKeeperApiRepository("repo", "builds")), List.of());
    private final ArtifactKeeperUnits backend = new ArtifactKeeperUnits(ID, CONFIG, client);
    private final InMemoryUnitStore store = new InMemoryUnitStore();
    private final UnitEngine engine = new UnitEngine("installation", store);

    private static Declaration<PactState> grant(String source, String action) {
        return new Declaration<>(source, new PactState(Set.of(new Access("svc-build", REPO,
                Map.of("actions", Value.set(Set.of(Value.string(action))))))));
    }

    private UnitEngine.Status reconcile(UnitEngine runner, List<Declaration<PactState>> input) throws Exception {
        return runner.reconcile(backend, input, () -> {}).getFirst().status();
    }

    @Test
    void previewsAggregateOnceAndReleasesOnlyAfterVerifiedFinalCleanup() throws Exception {
        var first = grant("first", "read");
        var second = grant("second", "read");
        var both = List.of(first, second);
        assertTrue(engine.reconcile(backend, List.of(), () -> {}).isEmpty());
        assertEquals(0, client.permissionReads);
        var report = engine.preview(backend, both).getFirst().report().orElseThrow();
        assertEquals("Ensure service accounts: 1\nCreate permissions: 1", report);
        assertEquals(1, client.permissionReads);
        assertEquals(0, client.createServiceAccountCalls());
        assertEquals(0, client.createPermissionCalls());
        assertTrue(store.load("installation", ID).isEmpty());

        assertEquals(APPLIED, reconcile(engine, both));
        assertEquals(APPLIED, reconcile(engine, List.of(second)));
        int before = client.permissionReads;
        assertEquals(APPLIED, engine.reconcile(backend, List.of(second), () -> {}).getFirst().status());
        assertEquals(before + 1, client.permissionReads);
        assertEquals(1, client.createPermissionCalls());
        client.ignoreDeletes = true;
        assertEquals(FAILED, reconcile(engine, List.of()));
        assertTrue(store.load("installation", ID).containsKey("permissions"));
        client.ignoreDeletes = false;
        assertEquals(RELEASED, reconcile(new UnitEngine("installation", store), List.of()));
        assertTrue(client.getPermissions().isEmpty());
        assertEquals(1, client.getUsers().size());
        assertTrue(store.load("installation", ID).isEmpty());
    }

    @Test
    void rejectsUnexpectedCreatedAccountBeforeGrantingPermissions() throws Exception {
        for (var response : List.of(
                new ArtifactKeeperApiUser("new-id", "svc-other", true),
                new ArtifactKeeperApiUser("", "svc-build", true),
                new ArtifactKeeperApiUser("  ", "svc-build", true),
                new ArtifactKeeperApiUser(" existing-id", "svc-build", true),
                new ArtifactKeeperApiUser("existing-id", "svc-build", true),
                new ArtifactKeeperApiUser("new-id", "svc-build", false))) {
            var fake = new FakeArtifactKeeperClient(List.of(new ArtifactKeeperApiUser("existing-id", "human", false)),
                    List.of(new ArtifactKeeperApiRepository("repo", "builds")), List.of());
            fake.nextCreatedAccountResponse = response;
            var units = new ArtifactKeeperUnits(ID, CONFIG, fake);
            var runner = new UnitEngine("installation", new InMemoryUnitStore());
            assertEquals(FAILED, runner.reconcile(units, List.of(grant("one", "read")), () -> {}).getFirst().status());
            assertEquals(1, fake.createServiceAccountCalls());
            assertEquals(0, fake.createPermissionCalls());
        }
    }

    @Test
    void lostFirstResponseStillAllowsVerifiedCleanup() throws Exception {
        client.loseNextCreateResponse = true;
        assertEquals(FAILED, reconcile(engine, List.of(grant("one", "read"))));
        assertEquals(1, client.getPermissions().size());
        var restarted = new UnitEngine("installation", store);
        assertEquals(PREVIEW, restarted.preview(backend, List.of()).getFirst().status());
        assertEquals(RELEASED, reconcile(restarted, List.of()));
        assertEquals(1, client.deletePermissionCalls());
        assertEquals(APPLIED, reconcile(restarted, List.of(grant("one", "write"))));
        assertEquals(Set.of("write"), client.getPermissions().getFirst().actions());
        assertEquals(1, client.createServiceAccountCalls());
        assertEquals(1, client.deletePermissionCalls());
        assertTrue(store.load("installation", ID).containsKey("permissions"));
    }

    @Test
    void rejectsMalformedOrUnresolvableInputBeforeAnyMutation() throws Exception {
        var valid = grant("one", "read");
        var attributes = valid.value().accesses().iterator().next().attributes();
        for (var invalid : List.of(PactState.empty(),
                new PactState(Set.of(), Set.of(), Set.of(REPO)),
                new PactState(Set.of(), Set.of(new Identity(ID, "human", true, null, null, null))),
                new PactState(Set.of(new Access("svc-build", REPO, Map.of()))),
                new PactState(Set.of(new Access("svc-build", new Resource("other", REPO.target()), attributes))))) {
            assertThrows(BackendException.class, () -> reconcile(engine, List.of(valid, new Declaration<>("bad", invalid))));
        }
        var unknown = new PactState(Set.of(new Access("missing-human", REPO, attributes)));
        assertEquals(FAILED, reconcile(engine, List.of(valid, new Declaration<>("bad", unknown))));
        assertTrue(store.load("installation", ID).isEmpty());
        assertEquals(0, client.createPermissionCalls());
        assertEquals(0, client.createServiceAccountCalls());
        assertEquals(0, client.deletePermissionCalls());
    }

    @Test
    void serviceLoaderProvidesUnitBackend() throws Exception {
        var factory = ServiceLoader.load(BackendFactory.class).stream().map(ServiceLoader.Provider::get)
                .filter(f -> f.type().equals("artifact-keeper")).findFirst().orElseThrow();
        var config = Map.of("url", CONFIG.url().toString(), "token", CONFIG.token());
        try (var units = factory.create(ID, config)) {
            assertEquals(ID, units.id());
            assertEquals(factory.type(), units.type());
        }
    }
}
