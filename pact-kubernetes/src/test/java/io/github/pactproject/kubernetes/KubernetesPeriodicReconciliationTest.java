package io.github.pactproject.kubernetes;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.UnitStateProvider;
import io.github.pactproject.api.exception.BackendException;
import io.github.pactproject.core.UnitEngine;
import io.github.pactproject.core.InMemoryUnitStore;
import io.github.pactproject.spi.Declaration;
import io.github.pactproject.spi.UnitContext;
import io.github.pactproject.spi.Reconciliation;
import io.github.pactproject.spi.SimpleUnit;
import io.github.pactproject.kubernetes.config.KubernetesConfig;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

@EnableKubernetesMockClient(crud = true)
class KubernetesPeriodicReconciliationTest {
    private static final ResourceDefinitionContext CONTEXT = new ResourceDefinitionContext.Builder()
            .withGroup("com.example.ru").withVersion("v1").withPlural("dataaccesses")
            .withKind("DataAccess").withNamespaced(true).build();
    KubernetesClient client;
    KubernetesMockServer server;

    private static final class Units implements io.github.pactproject.spi.Backend<PactState> {
        private final String id;
        final List<List<String>> applied = new CopyOnWriteArrayList<>();
        volatile boolean fail;
        volatile String invalidOrigin;
        volatile Runnable beforeWrite = () -> {};
        final AtomicInteger removals = new AtomicInteger();
        final List<String> passwordVersions = new CopyOnWriteArrayList<>();
        Units(String id) { this.id = id; }
        public String id() { return id; }
        public String type() { return "test"; }
        public String scopeId() { return id; }
        public void reconcile(List<Declaration<PactState>> inputs, Reconciliation registration)
                throws io.github.pactproject.spi.BackendException {
            if (inputs.isEmpty() && registration.previousUnits().isEmpty()) return;
            if (invalidOrigin != null) {
                throw io.github.pactproject.spi.BackendException.invalid(invalidOrigin, "Invalid role");
            }
            var input = inputs.stream().map(d -> d.value().withoutSecrets()).toList();
            registration.unit("all", new SimpleUnit() {
                public boolean removing() { return input.isEmpty(); }
                public String preview() { return ""; }
                public void synchronize(UnitContext<Presence> context) throws io.github.pactproject.spi.BackendException {
                    context.begin(new Presence());
                    beforeWrite.run();
                    if (removing()) removals.incrementAndGet();
                    input.stream().flatMap(state -> state.identities().stream()).map(identity -> identity.passwordVersion())
                            .filter(java.util.Objects::nonNull).forEach(passwordVersions::add);
                    if (fail) throw new io.github.pactproject.spi.BackendException("hidden details");
                    applied.add(inputs.stream().map(Declaration::origin).sorted().toList());
                }
            });
        }
    }

    @Test void informerSupersedesSnapshotWithoutPublishingStaleStatus() throws Exception {
        create("first", spec("alice", "read"));
        var passes = new AtomicInteger();
        var source = new UnitStateProvider.Reconciler() {
            public Set<String> backendIds() { return Set.of("registry"); }
            public Set<String> resourceScopeBackends() { return Set.of(); }
            public UnitStateProvider.Report reconcile(UnitStateProvider.Snapshot state,
                                                     UnitStateProvider.SnapshotCheck snapshot) {
                var inputs = state.declarations().get("registry");
                if (passes.incrementAndGet() == 1) {
                    assertEquals(1, inputs.size());
                    create("second", spec("bob", "read"));
                    // Hold an accepted unit until the informer reports the new declaration.
                    try {
                        await(() -> {
                            try {
                                snapshot.check();
                                return false;
                            } catch (UnitStateProvider.Superseded expected) {
                                return true;
                            } catch (io.github.pactproject.spi.BackendException unexpected) {
                                throw new AssertionError(unexpected);
                            }
                        });
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                } else if (passes.get() == 2) {
                    assertEquals(2, inputs.size());
                    assertTrue(status("first").isEmpty(), "Obsolete pass must not publish diagnostics");
                    return new UnitStateProvider.Report(Set.of(), List.of());
                }
                return new UnitStateProvider.Report(Set.of("registry"), List.of(
                        new UnitStateProvider.Diagnostic("default/first", "registry", "obsolete")));
            }
        };
        try (var provider = new KubernetesStateProvider(client,
                KubernetesConfig.from(Map.of("informer-resync-millis", "60000")))) {
            provider.startUnits(source);
            await(() -> passes.get() >= 2);
            assertTrue(status("first").isEmpty());
            assertTrue(status("second").isEmpty());
        }
    }

    @Test void probesStayLiveDuringStartupAndBackendFailures() throws Exception {
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }
        create("first", spec("alice", "read"));
        var backend = new Units("registry");
        backend.fail = true;
        var config = KubernetesConfig.from(Map.of("health-port", Integer.toString(port)));
        try (var http = java.net.http.HttpClient.newHttpClient();
             var provider = new KubernetesStateProvider(client, config)) {
            var attempts = new AtomicInteger();
            backend.beforeWrite = () -> {
                attempts.incrementAndGet();
                assertEquals(200, probe(http, port, "/startup"));
                assertEquals(200, probe(http, port, "/live"));
                assertEquals(503, probe(http, port, "/ready"));
            };
            provider.startUnits(new UnitEngine("dev", new InMemoryUnitStore(), List.of(backend), Set.of()));
            backend.beforeWrite = () -> {};
            assertEquals(1, attempts.get());
            assertTrue(backend.applied.isEmpty());
            assertTrue(status("first").isEmpty(), "An unattributed failure belongs in the backend log");
            assertEquals(200, probe(http, port, "/ready"));
            assertEquals(200, probe(http, port, "/live"));
            assertEquals(404, probe(http, port, "/live/details"));
        }
        try (var socket = new java.net.ServerSocket(port)) { assertTrue(socket.isBound()); }
    }

    private static int probe(java.net.http.HttpClient http, int port, String path) {
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(3)).build();
        try {
            return http.send(request, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    @Test void unitEventsReadAllOriginsAndCleanUpOnlyAfterFinalDeletion() throws Exception {
        create("first", spec("alice", "read"));
        create("second", spec("bob", "read"));
        var registry = new Units("registry");
        var store = new InMemoryUnitStore();
        try (var provider = new KubernetesStateProvider(client)) {
            provider.startUnits(new UnitEngine("dev", store, List.of(registry), Set.of()));
            assertEquals(List.of(List.of("default/first", "default/second")), registry.applied);
            assertTrue(status("first").isEmpty());
            delete("first");
            await(() -> registry.applied.contains(List.of("default/second")));
            create("bad", Map.of("resources", "invalid"));
            await(() -> status("bad").containsKey("errors"));
            assertTrue(status("bad").toString().contains("Reconciliation blocked for all backends"));
            assertTrue(status("second").isEmpty());
            delete("second");
            await(() -> get("second") == null);
            assertFalse(registry.applied.contains(List.of()));
            delete("bad");
            await(() -> store.load("dev", "registry").isEmpty());
            assertEquals(List.of(), registry.applied.getLast());
        }
    }

    @Test void unitDiagnosticsAreScopedRetainedOnOutageAndClearedOnRecovery() throws Exception {
        create("alice", spec("alice", "read"));
        create("bob", spec("bob", "read"));
        var registry = new Units("registry");
        registry.invalidOrigin = "default/alice";
        var attempts = new AtomicInteger();
        registry.beforeWrite = attempts::incrementAndGet;
        try (var provider = new KubernetesStateProvider(client,
                KubernetesConfig.from(Map.of("informer-resync-millis", "300")))) {
            provider.startUnits(new UnitEngine("dev", new InMemoryUnitStore(), List.of(registry), Set.of()));
            assertEquals(Set.of("errors"), status("alice").keySet());
            var errors = (List<?>) status("alice").get("errors");
            assertEquals(1, errors.size());
            var error = (Map<?, ?>) errors.getFirst();
            assertEquals("registry", error.get("backend"));
            assertEquals("Invalid role", error.get("message"));
            assertEquals(1, ((Number) error.get("observedGeneration")).intValue());
            assertTrue(status("bob").isEmpty());
            registry.fail = true;
            registry.invalidOrigin = null;
            await(() -> attempts.get() >= 2);
            assertEquals(errors, status("alice").get("errors"));
            assertTrue(status("bob").isEmpty());
            registry.fail = false;
            await(() -> !registry.applied.isEmpty() && status("alice").isEmpty());
        }
    }

    @Test void unitFinalRemovalRetriesWithoutAnotherEventAndIncompleteListsCannotRelease() throws Exception {
        create("last", spec("alice", "read"));
        var registry = new Units("registry");
        var store = new InMemoryUnitStore();
        try (var provider = new KubernetesStateProvider(client, KubernetesConfig.from(Map.of(
                "informer-resync-millis", "300", "reconciliation-interval-millis", "0")))) {
            provider.startUnits(new UnitEngine("dev", store, List.of(registry), Set.of()));
            registry.fail = true;
            String path = "/apis/com.example.ru/v1/dataaccesses";
            server.expect().get().withPath(path).andReturn(403, Map.of("kind", "Status", "code", 403,
                    "message", "forbidden", "status", "Failure")).once();
            server.expect().get().withPath(path).andReturn(200, Map.of("kind", "DataAccessList",
                    "apiVersion", "com.example.ru/v1", "metadata", Map.of("continue", "next"), "items", List.of())).once();
            delete("last");
            await(() -> registry.removals.get() > 0);
            assertFalse(store.load("dev", "registry").isEmpty());
            registry.fail = false;
            await(() -> store.load("dev", "registry").isEmpty());
            assertEquals(List.of(), registry.applied.getLast());
        }
    }

    @Test void unitBackendFailuresAndMissingSecretsDoNotSuppressHealthyPeers() throws Exception {
        var shared = Map.of("resources", spec("alice", "read").get("resources"),
                "identities", List.of(Map.of("backend", "accounts", "name", "alice",
                        "passwordSecretRef", Map.of("name", "credentials", "key", "password"))));
        create("mixed", shared);
        var registry = new Units("registry");
        var accounts = new Units("accounts");
        var store = new InMemoryUnitStore();
        try (var provider = new KubernetesStateProvider(client, KubernetesConfig.from(Map.of(
                "informer-resync-millis", "150")))) {
            provider.startUnits(new UnitEngine("dev", store, List.of(accounts, registry), Set.of()));
            assertEquals(1, registry.applied.size());
            assertTrue(accounts.applied.isEmpty());
            assertEquals(Set.of("errors"), status("mixed").keySet());
            assertTrue(status("mixed").toString().contains("accounts"));
            accounts.fail = true;
            client.secrets().inNamespace("default").resource(new SecretBuilder()
                    .withNewMetadata().withNamespace("default").withName("credentials").endMetadata()
                    .withData(Map.of("password", encode("private-password"))).build()).create();
            await(() -> !accounts.passwordVersions.isEmpty());
            assertTrue(status("mixed").toString().contains("password Secret"));
            assertFalse(status("mixed").toString().contains("hidden details"));
            assertFalse(status("mixed").toString().contains("private-password"));
            accounts.fail = false;
            await(() -> status("mixed").isEmpty() && !accounts.applied.isEmpty());
            assertTrue(registry.applied.size() >= 3);
            assertFalse(status("mixed").containsKey("lastError"));
        }
    }

    @Test void unitResyncIsIdleButAnEventRechecksEveryParticipatingBackend() throws Exception {
        create("reader", spec("alice", "read"));
        create("login", Map.of("resources", List.of(), "identities", List.of(
                Map.of("backend", "accounts", "name", "alice"))));
        var registry = new Units("registry");
        var accounts = new Units("accounts");
        try (var provider = new KubernetesStateProvider(client,
                KubernetesConfig.from(Map.of("informer-resync-millis", "150")))) {
            provider.startUnits(new UnitEngine("dev", new InMemoryUnitStore(), List.of(registry, accounts), Set.of()));
            Thread.sleep(650);
            assertEquals(1, registry.applied.size());
            assertEquals(1, accounts.applied.size());
            create("writer", spec("bob", "write"));
            await(() -> registry.applied.size() >= 2 && accounts.applied.size() >= 2);
            assertEquals(List.of("default/login"), accounts.applied.getLast());
        }
    }

    @Test void unitTimerRechecksUnchangedInputs() throws Exception {
        create("reader", spec("alice", "read"));
        var registry = new Units("registry");
        try (var provider = new KubernetesStateProvider(client,
                KubernetesConfig.from(Map.of("informer-resync-millis", "60000", "reconciliation-interval-millis", "200")))) {
            provider.startUnits(new UnitEngine("dev", new InMemoryUnitStore(), List.of(registry), Set.of()));
            await(() -> registry.applied.size() >= 2);
            assertEquals(registry.applied.getFirst(), registry.applied.getLast());
        }
    }

    @Test void unitFinishesAcceptedSnapshotAndPollingPicksUpSecretRotation() throws Exception {
        var secret = client.secrets().inNamespace("default").resource(new SecretBuilder()
                .withNewMetadata().withNamespace("default").withName("credentials").endMetadata()
                .withData(Map.of("password", encode("initial"))).build()).create();
        create("account", Map.of("resources", List.of(), "identities", List.of(Map.of(
                "backend", "accounts", "name", "alice", "passwordSecretRef", Map.of("name", "credentials", "key", "password")))));
        var accounts = new Units("accounts");
        var store = new InMemoryUnitStore();
        accounts.beforeWrite = () -> {
            accounts.beforeWrite = () -> {};
            secret.setData(Map.of("password", encode("rotated")));
            client.secrets().inNamespace("default").resource(secret).update();
        };
        var initial = secret.getMetadata().getResourceVersion();
        try (var provider = new KubernetesStateProvider(client,
                KubernetesConfig.from(Map.of("informer-resync-millis", "300", "secret-check-interval-millis", "250")))) {
            provider.startUnits(new UnitEngine("dev", store, List.of(accounts), Set.of()));
            String rotated = client.secrets().inNamespace("default").withName("credentials").get().getMetadata().getResourceVersion();
            assertNotEquals(initial, rotated);
            await(() -> accounts.applied.size() >= 2);
            Thread.sleep(650); // More than two unchanged Secret polls and informer resyncs.
            assertEquals(List.of(initial, rotated), accounts.passwordVersions);
            assertTrue(status("account").isEmpty());
            assertTrue(store.load("dev", "accounts").containsKey("all"));
        }
    }

    private void create(String name, Map<String, ?> spec) {
        var resource = new GenericKubernetesResource();
        resource.setApiVersion("com.example.ru/v1");
        resource.setKind("DataAccess");
        resource.setMetadata(new ObjectMetaBuilder().withName(name).withNamespace("default").withGeneration(1L).build());
        resource.setAdditionalProperty("spec", spec);
        client.genericKubernetesResources(CONTEXT).inNamespace("default").resource(resource).create();
    }

    private GenericKubernetesResource get(String name) {
        return client.genericKubernetesResources(CONTEXT).inNamespace("default").withName(name).get();
    }
    private void update(GenericKubernetesResource resource) {
        for (int attempt = 0; ; attempt++) {
            try {
                client.genericKubernetesResources(CONTEXT).inNamespace("default").withName(resource.getMetadata().getName())
                        .edit(current -> {
                            current.setAdditionalProperty("spec", resource.getAdditionalProperties().get("spec"));
                            current.getMetadata().setGeneration(resource.getMetadata().getGeneration());
                            return current;
                        });
                return;
            } catch (io.fabric8.kubernetes.client.KubernetesClientException conflict) {
                if (conflict.getCode() != 409 || attempt >= 10) throw conflict;
            }
        }
    }
    private void delete(String name) {
        client.genericKubernetesResources(CONTEXT).inNamespace("default").withName(name).delete();
    }
    private Map<?, ?> status(String name) {
        var resource = get(name);
        return resource != null && resource.getAdditionalProperties().get("status") instanceof Map<?, ?> value ? value : Map.of();
    }
    private static String encode(String value) { return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)); }
    private static Map<String, ?> spec(String user, String permission) {
        return Map.of("resources", List.of(Map.of("registry", Map.of("name", "repo"),
                "access", List.of(Map.of("users", List.of(user), "permissions", List.of(permission))))));
    }
    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(20);
        }
        fail("Timed out waiting for periodic reconciliation");
    }

}
