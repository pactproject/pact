package io.github.pactproject.ranger;

import io.github.pactproject.core.UnitSession;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.pactproject.api.Access;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.Resource;
import io.github.pactproject.api.value.Value;
import io.github.pactproject.core.InMemoryUnitStore;
import io.github.pactproject.core.UnitEngine;
import io.github.pactproject.spi.Declaration;
import io.github.pactproject.ranger.api.RangerClient;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RangerBackendTest {
    @Test
    void unchangedAccessesRecheckPoliciesAndServiceDefinition() throws Exception {
        var client = new FakeClient();
        var backend = new RangerUnits("ozone", new RangerConfig(URI.create("http://localhost:6080/service"),
                "sync", "secret", "ozone-cluster", 100), client);
        var store = new InMemoryUnitStore();
        var engine = new UnitEngine("dev", store);
        var inputs = List.of(new Declaration<>("one", lifecycleState()));
        assertEquals(UnitEngine.Status.APPLIED, engine.reconcile(backend, inputs, () -> {}).getFirst().status());
        int reads = client.policyReads;
        assertEquals(UnitEngine.Status.APPLIED, engine.reconcile(backend, inputs, () -> {}).getFirst().status());
        assertTrue(client.policyReads > reads);
        reads = client.policyReads;

        var definition = (ObjectNode) client.getServiceDefinition("ozone");
        definition.withArray("accessTypes").addObject().put("name", "write");
        client.definition = definition;
        assertEquals(UnitEngine.Status.APPLIED, engine.reconcile(backend, inputs, () -> {}).getFirst().status());
        assertTrue(client.policyReads > reads);
        var confirmed = store.load("dev", "ozone");
        reads = client.policyReads;
        definition.withArray("accessTypes").remove(0);
        assertEquals(UnitEngine.Status.FAILED, engine.reconcile(backend, inputs, () -> {}).getFirst().status());
        assertEquals(confirmed, store.load("dev", "ozone"));
        assertEquals(reads, client.policyReads);
        assertEquals(1, client.policies.size());
    }

    @Test
    void serviceUnitRejectsChangedDefinitionBeforeCreatingUsers() throws Exception {
        var client = new FakeClient();
        var backend = new RangerUnits("ozone", new RangerConfig(URI.create("http://localhost:6080/service"),
                "sync", "secret", "ozone-cluster", 100), client);
        var engine = new UnitEngine("dev", new InMemoryUnitStore());
        var inputs = List.of(new Declaration<>("one", lifecycleState()));
        var result = engine.reconcile(backend, inputs, () -> client.definition = MAPPER.createObjectNode());
        assertEquals(UnitEngine.Status.FAILED, result.getFirst().status());
        assertTrue(client.existingUsers.isEmpty() && client.policies.isEmpty());
    }

    @Test
    void serviceUnitReleasesAdoptedServiceAfterLostCreate() throws Exception {
        var client = new FakeClient();
        var backend = new RangerUnits("ozone", new RangerConfig(URI.create("http://localhost:6080/service"),
                "sync", "secret", "ozone-cluster", 100), client);
        var store = new InMemoryUnitStore();
        var engine = new UnitEngine("dev", store);
        var inputs = List.of(new Declaration<>("one", lifecycleState()), new Declaration<>("two", lifecycleState()));
        assertTrue(engine.reconcile(backend, List.of(), () -> {}).isEmpty());
        var preview = engine.preview(backend, inputs).getFirst().report().orElseThrow();
        assertEquals(1, preview.lines().filter(line -> line.startsWith("create policy ")).count());
        assertTrue(client.existingUsers.isEmpty() && client.policies.isEmpty());
        client.failAfterCreate = true;
        assertEquals(UnitEngine.Status.FAILED, engine.reconcile(backend, inputs, () -> {}).getFirst().status());
        assertEquals(1, client.policies.size());
        var retry = new UnitEngine("dev", store);
        assertEquals(UnitEngine.Status.RELEASED, retry.reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertTrue(client.policies.isEmpty());
        assertEquals(UnitEngine.Status.APPLIED, retry.reconcile(backend, inputs, () -> {}).getFirst().status());
        assertEquals(UnitEngine.Status.APPLIED, retry.reconcile(backend, inputs.subList(1,2), () -> {}).getFirst().status());
        client.serviceId++;
        assertThrows(io.github.pactproject.spi.BackendException.class,
                () -> retry.reconcile(backend, List.of(), () -> {}));
        assertEquals(1, client.policies.size());
        client.serviceId--;
        assertEquals(UnitEngine.Status.RELEASED, retry.reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertTrue(client.policies.isEmpty());
        assertTrue(store.load("dev", "ozone").isEmpty());
        assertEquals(Set.of("alice"), client.existingUsers);
    }

    @Test
    void serviceUnitRemovesUndeclaredPoliciesDuringApplyAndRelease() throws Exception {
        var client = new FakeClient();
        var backend = new RangerUnits("ozone", new RangerConfig(URI.create("http://localhost:6080/service"),
                "sync", "secret", "ozone-cluster", 100), client);
        client.policies.add(MAPPER.createObjectNode().put("name", "foreign").put("id", 100).put("service", "ozone-cluster"));
        var engine = new UnitEngine("dev", new InMemoryUnitStore());
        var inputs = List.of(new Declaration<>("one", lifecycleState()));
        var result = engine.reconcile(backend, inputs, () ->
                assertTrue(client.existingUsers.isEmpty(), "No source checks inside an accepted unit"));
        assertEquals(UnitEngine.Status.APPLIED, result.getFirst().status());
        assertEquals(1, client.policies.size());
        client.policies.add(MAPPER.createObjectNode().put("name", "extra").put("id", 101).put("service", "ozone-cluster"));
        assertEquals(UnitEngine.Status.RELEASED, engine.reconcile(backend, List.of(), () -> {}).getFirst().status());
        assertTrue(client.policies.isEmpty());
    }

    @Test
    void recreatedPolicyUsesCurrentPhysicalIdAfterPreviewAndCleanup() throws Exception {
        var client = new FakeClient();
        var backend = lifecycleBackend(client);
        var desired = lifecycleState();
        backend.apply(desired);
        backend.preview(desired);
        var replacement = (ObjectNode) client.policies.getFirst().deepCopy();
        replacement.put("id", 999);
        client.policies.clear();
        client.policies.add(replacement);
        backend.apply(desired);
        assertEquals(1, client.policies.size());
        assertEquals(999, client.policies.getFirst().path("id").asLong());
        backend.apply(PactState.empty());
        assertTrue(client.policies.isEmpty());
    }

    @Test
    void changedServiceDefinitionAfterPreviewFailsBeforeAnyPrincipalOrPolicyWrite() throws Exception {
        var client = new FakeClient();
        var backend = lifecycleBackend(client);
        backend.preview(lifecycleState());
        client.definition = MAPPER.readTree("""
                {"name":"ozone","resources":[{"name":"volume"}],"accessTypes":[]}
                """);
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(lifecycleState()));
        assertTrue(client.policies.isEmpty());
        assertTrue(client.existingUsers.isEmpty());
    }

    @Test
    void missingAccessDrivenPrincipalIsEnsuredEvenWhenPolicyAlreadyMatches() throws Exception {
        var client = new FakeClient();
        var backend = lifecycleBackend(client);
        var desired = lifecycleState();
        backend.apply(desired);
        var policy = client.policies.getFirst().deepCopy();
        client.existingUsers.clear();
        backend.preview(desired);
        assertTrue(client.existingUsers.isEmpty(), "preparation must not recreate a principal");
        backend.apply(desired);
        assertTrue(client.existingUsers.contains("alice"));
        assertEquals(policy, client.policies.getFirst(), "Ensuring the missing principal must not rewrite matching policies");
    }

    private static UnitSession lifecycleBackend(FakeClient client) {
        return new UnitSession(new RangerUnits("ozone", new RangerConfig(URI.create("http://localhost:6080/service"),
                "sync", "secret", "ozone-cluster", 100), client));
    }

    private static PactState lifecycleState() {
        return new PactState(Set.of(new Access("alice", new Resource("ozone", Map.of("volume", "warehouse")),
                Map.of("permissions", Value.object(Map.of("volume", Value.set(Set.of(Value.string("read")))))))));
    }

    @Test
    void recoveryCleansServiceWhenCurrentAndAgreedDeclarationsAreEmpty() throws Exception {
        var client = new FakeClient();
        var backend = new UnitSession(new RangerUnits("ozone", new RangerConfig(
                URI.create("http://localhost:6080/service"), "sync", "secret", "ozone-cluster", 100), client));
        var attempted = new PactState(Set.of(new Access("alice", new Resource("ozone", Map.of("volume", "warehouse")),
                Map.of("permissions", Value.object(Map.of("volume", Value.set(Set.of(Value.string("read")))))))));
        backend.apply(attempted);
        assertEquals(1, client.policies.size());
        backend.apply(PactState.empty());
        assertTrue(client.policies.isEmpty());
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void rejectsExplicitIdentitiesBeforePolicySynchronization() {
        var client = new FakeClient();
        var backend = new UnitSession(new RangerUnits("ozone", new RangerConfig(
                URI.create("http://localhost:6080/service"), "sync", "secret", "ozone-cluster", 100), client));
        var desired = new PactState(Set.of(), Set.of(new io.github.pactproject.api.Identity(
                "ozone", "alice", true, null, null, null)));
        assertThrows(io.github.pactproject.spi.BackendException.class,
                () -> backend.apply(desired));
        assertTrue(client.policies.isEmpty());
    }

    @Test
    void finalRemovalAlsoClearsExternalDrift() throws Exception {
        FakeClient client = new FakeClient();
        client.policies.add(MAPPER.readTree("""
                {"id":41,"name":"external-drift","service":"ozone-cluster","policyLabels":["manual"]}
                """));
        UnitSession backend = new UnitSession(new RangerUnits(
                "ozone",
                new RangerConfig(
                        URI.create("http://localhost:6080/service"),
                        "sync",
                        "secret",
                        "ozone-cluster",
                        100
                ),
                client
        ));
        PactState desired = new PactState(Set.of(
                new Access(
                        "alice",
                        new Resource("ozone", Map.of("volume", "warehouse")),
                        Map.of(
                                "permissions",
                                Value.object(Map.of(
                                        "volume",
                                        Value.set(Set.of(Value.string("read")))
                                ))
                        )
                )
        ));

        backend.apply(desired);
        assertEquals(1, client.policies.size());

        backend.apply(PactState.empty());
        assertEquals(0, client.policies.size());
    }

    @Test
    void retryConvergesAfterCreateSucceedsButResponseIsLost() throws Exception {
        var client = new FakeClient();
        var backend = new UnitSession(new RangerUnits("ozone", new RangerConfig(
                URI.create("http://localhost:6080/service"), "sync", "secret", "ozone-cluster", 100), client));
        var target = new Resource("ozone", Map.of("volume", "warehouse"));
        Map<String, Value> permissions = Map.of("permissions", Value.object(Map.of(
                "volume", Value.set(Set.of(Value.string("read"))))));
        var previous = new PactState(Set.of(new Access("alice", target, permissions)));
        var desired = new PactState(Set.of(new Access("bob",
                new Resource("ozone", Map.of("volume", "new-warehouse")), permissions)));
        backend.apply(previous);
        String previousPolicy = client.policies.get(0).path("name").asText();
        backend.preview(desired);
        assertEquals(1, client.policies.size(), "Preparation must not write policies");
        client.failAfterCreate = true;

        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(desired));
        assertEquals(2, client.policies.size(), "The server persisted the failed create");
        backend.apply(previous);
        assertEquals(List.of(previousPolicy), client.policies.stream()
                .map(policy -> policy.path("name").asText()).toList());
        backend.apply(desired);
        assertEquals(1, client.policies.size());
        assertTrue(!previousPolicy.equals(client.policies.get(0).path("name").asText()));
        assertEquals("bob", client.policies.get(0).path("policyItems").get(0).path("users").get(0).asText());
    }

    @Test
    void oldLabelOnlyCheckpointCannotAuthorizeFullServiceCleanup() throws Exception {
        var client = new FakeClient();
        var backend = new RangerUnits("ozone", new RangerConfig(URI.create("http://localhost:6080/service"),
                "sync", "secret", "ozone-cluster", 100), client);
        var store = new InMemoryUnitStore();
        var engine = new UnitEngine("dev", store);
        var inputs = List.of(new Declaration<>("one", lifecycleState()));
        engine.reconcile(backend, inputs, () -> {});
        String key = "service/42/all/ozone/ozone-cluster";
        var checkpoint = store.load("dev", "ozone").get(key);
        store.release("dev", "ozone", key, checkpoint.revision());
        store.put("dev", "ozone", key.replace("/all/", "/managed/"), 0, checkpoint.state());
        var previous = store.load("dev", "ozone");
        int reads = client.policyReads;
        var restarted = new UnitEngine("dev", store);
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> restarted.preview(backend, inputs));
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> restarted.reconcile(backend, List.of(), () -> {}));
        assertEquals(previous, store.load("dev", "ozone"));
        assertEquals(reads, client.policyReads);
        assertEquals(1, client.policies.size());
    }

    private static final class FakeClient implements RangerClient {
        private final List<JsonNode> policies = new ArrayList<>();
        private final AtomicLong ids = new AtomicLong();
        private boolean failAfterCreate;
        private JsonNode definition;
        private String serviceType = "ozone";
        private long serviceId = 42;
        private int policyReads;
        @Override public Service getService(String name) { return new Service(serviceId, getServiceType(name), "guid-" + serviceId); }
        private final Set<String> existingUsers = new java.util.HashSet<>();

        @Override
        public void ensureUser(String username) {
            existingUsers.add(username);
        }

        @Override
        public String getServiceType(String serviceName) {
            assertEquals("ozone-cluster", serviceName);
            return serviceType;
        }

        @Override
        public JsonNode getServiceDefinition(String serviceType)
                throws io.github.pactproject.ranger.api.RangerClientException {
            try {
                if (definition != null) return definition.deepCopy();
                return MAPPER.readTree("""
                        {
                          "name":"ozone",
                          "resources":[{"name":"volume"}],
                          "accessTypes":[{"name":"read"}]
                        }
                        """);
            }
            catch (Exception e) {
                throw new io.github.pactproject.ranger.api.RangerClientException(
                        "invalid fixture",
                        e
                );
            }
        }

        @Override
        public List<JsonNode> getPolicies(String serviceName, int pageSize) {
            policyReads++;
            return List.copyOf(policies);
        }

        @Override
        public JsonNode createPolicy(ObjectNode policy)
                throws io.github.pactproject.ranger.api.RangerClientException {
            ObjectNode saved = policy.deepCopy();
            saved.put("id", ids.incrementAndGet());
            policies.add(saved);
            if (failAfterCreate) {
                failAfterCreate = false;
                throw new io.github.pactproject.ranger.api.RangerClientException("Lost create response");
            }
            return saved;
        }

        @Override
        public JsonNode updatePolicy(long id, ObjectNode policy) {
            ObjectNode saved = policy.deepCopy();
            saved.put("id", id);
            for (int i = 0; i < policies.size(); i++) {
                if (policies.get(i).path("id").asLong() == id) {
                    policies.set(i, saved);
                    return saved;
                }
            }
            throw new AssertionError("Unknown policy id");
        }

        @Override
        public void deletePolicy(long id) {
            policies.removeIf(policy -> policy.path("id").asLong() == id);
        }
    }
}
