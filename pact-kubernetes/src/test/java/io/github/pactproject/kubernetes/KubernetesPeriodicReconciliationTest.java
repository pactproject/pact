package io.github.pactproject.kubernetes;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.StateReconciler;
import io.github.pactproject.api.exception.StateReconciliationException;
import io.github.pactproject.kubernetes.config.KubernetesConfig;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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

    @Test
    void periodicallyForcesEqualAggregateAndStopsAfterCloseWhileDefaultStaysDisabled() throws Exception {
        create("access", spec("alice", "read"));
        var recorder = new Recorder();
        try (var provider = provider(0)) {
            provider.start(recorder);
            Thread.sleep(300);
            assertTrue(recorder.forced.isEmpty());
        }
        // Providers own their client, so make a new client to the same mock API.
        client = server.createClient();
        try (var provider = provider(100)) {
            provider.start(recorder);
            await(() -> recorder.forced.size() >= 2);
            assertEquals(1, recorder.forced.getLast().accesses().size());
        }
        int stopped = recorder.forced.size();
        Thread.sleep(250);
        assertEquals(stopped, recorder.forced.size(), "Timer must be cancelled before clients close");
    }

    @Test
    void failedPassKeepsLastSuccessfulSpecAndRetriesCurrentSourceWithoutAnotherGeneration() throws Exception {
        create("access", spec("alice", "read"));
        var recorder = new Recorder();
        try (var provider = provider(100)) {
            provider.start(recorder);
            await(() -> phase("access").equals("Ready"));
            recorder.failure = new StateReconciliationException("Reference temporarily missing", null);
            var resource = get("access");
            resource.setAdditionalProperty("spec", spec("bob", "write"));
            resource.getMetadata().setGeneration(2L);
            update(resource);
            await(() -> phase("access").equals("Error") && !recorder.attempted.isEmpty()
                    && recorder.attempted.getLast().accesses().iterator().next().principal().equals("bob"));
            assertEquals(spec("alice", "read"), status("access").get("lastAppliedSpec"));
            recorder.failure = null;
            await(() -> phase("access").equals("Ready")
                    && spec("bob", "write").equals(status("access").get("lastAppliedSpec"))
                    && !recorder.forced.isEmpty());
            assertEquals(2L, get("access").getMetadata().getGeneration());
            assertEquals("bob", recorder.forced.getLast().accesses().iterator().next().principal());
        }
    }

    @Test
    void invalidSiblingDoesNotBlockPeriodicReconciliationAndFailedListNeverAppliesEmptySource() throws Exception {
        create("access", spec("alice", "read"));
        var recorder = new Recorder();
        try (var provider = provider(150)) {
            provider.start(recorder);
            await(() -> !recorder.forced.isEmpty());
            create("invalid", Map.of("resources", "invalid"));
            await(() -> phase("invalid").equals("Error"));
            int count = recorder.forced.size();
            await(() -> recorder.forced.size() > count);
            assertEquals("Ready", phase("access"));
            assertNull(status("access").get("lastError"));
            server.expect().get().withPath("/apis/com.example.ru/v1/dataaccesses")
                    .andReturn(403, "forbidden").once();
            // Failed catalog reads must not be confused with removal of every resource.
            Thread.sleep(400);
            assertTrue(recorder.forced.stream().allMatch(state -> state.accesses().size() == 1));
        }
    }

    @Test
    void missingSecretAtStartupAndDuringPeriodicPassOnlyMarksItsOwner() throws Exception {
        create("access", spec("alice", "read"));
        create("identity", Map.of("resources", List.of(), "identities", List.of(Map.of(
                "backend", "db", "name", "alice", "passwordSecretRef", Map.of("name", "missing", "key", "password")))));
        var recorder = new Recorder();
        try (var provider = provider(100)) {
            provider.start(recorder);
            await(() -> phase("identity").equals("Error") && phase("access").equals("Ready"));
            await(() -> recorder.forced.size() >= 2);
            assertEquals("Ready", phase("access"));
            assertNull(status("access").get("lastError"));
            assertTrue(status("identity").get("lastError").toString().contains("Password Secret 'missing'"));
            assertTrue(recorder.forced.stream().allMatch(state -> state.accesses().size() == 1 && state.identities().isEmpty()));
        }
    }

    @Test
    void failedDeletionIsRetriedWithEmptySourceAndOnlyThenReleasesFinalizer() throws Exception {
        create("access", spec("alice", "read"));
        var recorder = new Recorder();
        try (var provider = provider(100)) {
            provider.start(recorder);
            await(() -> phase("access").equals("Ready"));
            recorder.failure = new StateReconciliationException("Backend unavailable", null);
            delete("access");
            await(() -> phase("access").equals("Error"));
            assertNotNull(get("access").getMetadata().getDeletionTimestamp());
            assertTrue(get("access").getMetadata().getFinalizers().contains("com.example.ru/data-access"));
            recorder.failure = null;
            await(() -> get("access") == null && !recorder.forced.isEmpty());
            assertEquals(PactState.empty(), recorder.forced.getLast());
        }
    }

    @Test
    void periodicPassReadsFreshSecretVersionsWithoutRetainingPasswordsInStatus() throws Exception {
        var secret = client.secrets().inNamespace("default").resource(new SecretBuilder()
                .withNewMetadata().withName("credentials").withNamespace("default").endMetadata()
                .withData(Map.of("password", encode("first-password"))).build()).create();
        create("identity", Map.of("resources", List.of(), "identities", List.of(Map.of(
                "backend", "db", "name", "alice", "passwordSecretRef", Map.of("name", "credentials", "key", "password")))));
        var recorder = new Recorder();
        try (var provider = provider(100)) {
            provider.start(recorder);
            await(() -> !recorder.forced.isEmpty());
            secret.setData(Map.of("password", encode("new-password")));
            var replacement = client.secrets().inNamespace("default").resource(secret).update();
            await(() -> recorder.forced.getLast().identities().iterator().next().passwordVersion()
                    .equals(replacement.getMetadata().getResourceVersion()));
            await(() -> phase("identity").equals("Ready"));
            assertFalse(status("identity").toString().contains("new-password"));
            assertFalse(status("identity").toString().contains("first-password"));
        }
    }

    @Test
    void slowPeriodicPassSerializesEventsAndDoesNotAccumulateTimerTicks() throws Exception {
        create("access", spec("alice", "read"));
        var recorder = new Recorder();
        recorder.entered = new CountDownLatch(1);
        recorder.release = new CountDownLatch(1);
        try (var provider = provider(100)) {
            provider.start(recorder);
            assertTrue(recorder.entered.await(10, TimeUnit.SECONDS));
            int ordinary = recorder.applied.size();
            var resource = get("access");
            resource.setAdditionalProperty("spec", spec("bob", "write"));
            resource.getMetadata().setGeneration(2L);
            update(resource);
            Thread.sleep(350);
            assertEquals(ordinary, recorder.applied.size(), "Event must wait for running periodic pass");
            assertEquals(1, recorder.attempted.size(), "Slow work must not spawn concurrent timer passes");
            recorder.release.countDown();
            awaitSpec("access", spec("bob", "write"));
            await(() -> recorder.forced.getLast().accesses().iterator().next().principal().equals("bob"));
            assertEquals(1, recorder.maximum.get());
        } finally { recorder.release.countDown(); }
    }

    private KubernetesStateProvider provider(long interval) {
        return new KubernetesStateProvider(client, new KubernetesConfig("com.example.ru", "v1", "dataaccesses",
                60_000, 30, List.of(), true, interval));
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
    private String phase(String name) { return String.valueOf(status(name).get("phase")); }
    private void awaitSpec(String name, Map<String, ?> expected) throws Exception {
        try { await(() -> expected.equals(status(name).get("lastAppliedSpec"))); }
        catch (AssertionError timeout) { throw new AssertionError("Expected " + expected + "; status=" + status(name), timeout); }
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

    private static final class Recorder implements StateReconciler {
        final List<PactState> applied = new CopyOnWriteArrayList<>();
        final List<PactState> attempted = new CopyOnWriteArrayList<>();
        final List<PactState> forced = new CopyOnWriteArrayList<>();
        final AtomicInteger running = new AtomicInteger(), maximum = new AtomicInteger();
        volatile StateReconciliationException failure;
        CountDownLatch entered, release;
        public void restoreAppliedState(PactState state) { }
        public void apply(PactState state) throws StateReconciliationException { run(state, false); }
        public void reapply(PactState state) throws StateReconciliationException { run(state, true); }
        private void run(PactState state, boolean force) throws StateReconciliationException {
            maximum.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                if (force) {
                    attempted.add(state);
                    if (entered != null) entered.countDown();
                    if (release != null && !release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Blocked periodic pass");
                }
                if (failure != null) throw failure;
                (force ? forced : applied).add(state);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new StateReconciliationException("Interrupted", e);
            } finally { running.decrementAndGet(); }
        }
    }
}
