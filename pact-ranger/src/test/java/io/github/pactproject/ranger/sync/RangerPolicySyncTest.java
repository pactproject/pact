package io.github.pactproject.ranger.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.pactproject.ranger.api.RangerClient;
import io.github.pactproject.ranger.api.RangerClientException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RangerPolicySyncTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void rangerCanOmitEmptyItemGroupsAndRolesButNotMemberships() throws Exception {
        var sync = new RangerPolicySync(new FakeClient(), "service", 20);
        for (String field : List.of("policyItems", "denyPolicyItems", "dataMaskPolicyItems", "rowFilterPolicyItems")) {
            var actual = desiredPolicy("policy").put("id", 1);
            var item = actual.putArray(field).addObject();
            item.putArray("users").add("alice");
            var desired = actual.deepCopy();
            var sent = (ObjectNode) desired.path(field).get(0);
            sent.putArray("groups");
            sent.putArray("roles");
            assertTrue(sync.matches(List.of(actual), List.of(desired)), field);
            for (String subject : List.of("groups", "roles")) {
                item.putArray(subject).add("readers");
                assertFalse(sync.matches(List.of(actual), List.of(desired)), field + " " + subject);
                item.remove(subject);
            }
            assertTrue(sent.has("groups") && sent.has("roles"));
        }
    }

    @Test
    void authorizationExceptionsAndAdditionalResourcesAreReconciled() throws Exception {
        for (String field : List.of("allowExceptions", "denyExceptions", "additionalResources")) {
            FakeClient client = new FakeClient();
            RangerPolicySync sync = new RangerPolicySync(client, "service", 20);
            ObjectNode desired = desiredPolicy("policy");
            ObjectNode actual = desired.deepCopy().put("id", 1);
            if (field.equals("additionalResources")) {
                actual.putArray(field).addObject().putObject("volume").putArray("values").add("other");
            } else {
                actual.putArray(field).addObject().putArray("users").add("alice");
            }
            client.policies.add(actual);
            assertTrue(!sync.matches(sync.getPolicies(), List.of(desired)), field);
            sync.synchronize(sync.getPolicies(), List.of(desired));
            assertEquals(1, client.updated, field);
            assertTrue(sync.matches(sync.getPolicies(), List.of(desired)), field);
            actual = (ObjectNode) client.policies.getFirst().deepCopy();
            actual.putArray(field);
            assertTrue(sync.matches(List.of(actual), List.of(desired)), field);
        }
    }

    @Test
    void rejectsMissingOrForeignServiceBeforeAnyWrites() throws Exception {
        for (String service : List.of("", "other")) {
            FakeClient client = new FakeClient();
            ObjectNode invalid = MAPPER.createObjectNode().put("id", 42).put("name", "foreign");
            if (!service.isEmpty()) invalid.put("service", service);
            client.policies.add(invalid);
            RangerPolicySync sync = new RangerPolicySync(client, "service", 20);
            assertThrows(IllegalArgumentException.class, sync::getPolicies);
            assertThrows(IllegalArgumentException.class,
                    () -> sync.synchronize(List.of(invalid), List.of(desiredPolicy("new"))));
            assertTrue(client.operations.isEmpty());
            assertEquals(0, client.created + client.updated + client.deleted);
        }
    }

    @Test
    void defaultScopeReconcilesEveryPolicyInTheConfiguredService()
            throws Exception {
        FakeClient client = new FakeClient();
        client.policies.add(MAPPER.readTree("""
                {"id":1,"name":"old-managed","service":"service","policyLabels":["managed"]}
                """));
        client.policies.add(MAPPER.readTree("""
                {"id":2,"name":"hand-written","service":"service","policyLabels":["manual"]}
                """));
        RangerPolicySync sync = new RangerPolicySync(client, "service", 20);
        ObjectNode desired = desiredPolicy("new-managed");

        List<JsonNode> snapshot = sync.getPolicies();
        sync.synchronize(snapshot, List.of(desired));

        assertEquals(1, client.policies.size());
        assertEquals("new-managed", client.policies.get(0).path("name").asText());
        assertEquals(1, client.created);
        assertEquals(2, client.deleted);
        assertEquals(List.of("alice"), client.ensuredUsers);
        assertEquals(List.of("ensure:alice", "create:new-managed"),
                client.operations.subList(0, 2));
        assertEquals(java.util.Set.of("delete:1", "delete:2"),
                new java.util.HashSet<>(client.operations.subList(2, client.operations.size())));

        List<JsonNode> current = sync.getPolicies();
        sync.synchronize(current, List.of(desired));
        assertEquals(1, client.created);
        assertEquals(0, client.updated);
        assertEquals(List.of("alice", "alice"), client.ensuredUsers);
        assertEquals(2, client.deleted);
    }

    @Test
    void updatesSameNamePolicyRegardlessOfLabel() throws Exception {
        FakeClient client = new FakeClient();
        client.policies.add(MAPPER.readTree("""
                {"id":42,"name":"desired-policy","service":"service","policyLabels":["manual"]}
                """));
        var sync = new RangerPolicySync(client, "service", 20);
        var desired = List.of(desiredPolicy("desired-policy"));
        sync.synchronize(sync.getPolicies(), desired);
        assertEquals(1, client.updated);
        assertEquals(42, client.policies.getFirst().path("id").asLong());
        assertEquals(0, client.deleted + client.created);
        assertTrue(sync.matches(sync.getPolicies(), desired));
    }

    private static ObjectNode desiredPolicy(String name) throws Exception {
        return (ObjectNode) MAPPER.readTree("""
                {
                  "name":"%s",
                  "service":"service",
                  "serviceType":"ozone",
                  "policyLabels":["managed"],
                  "policyItems":[{"users":["alice"],"accesses":[]}],
                  "resources":{"volume":{"values":["data"],"isExcludes":false,"isRecursive":false}}
                }
                """.formatted(name));
    }

    private static final class FakeClient implements RangerClient {
        private final List<JsonNode> policies = new ArrayList<>();
        private final AtomicLong ids = new AtomicLong(10);
        private int created;
        private int updated;
        private int deleted;
        private final List<String> ensuredUsers = new ArrayList<>();
        private final List<String> operations = new ArrayList<>();

        @Override
        public void ensureUser(String username) {
            ensuredUsers.add(username);
            operations.add("ensure:" + username);
        }

        @Override
        public String getServiceType(String serviceName) {
            throw new UnsupportedOperationException();
        }

        @Override
        public JsonNode getServiceDefinition(String serviceType) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<JsonNode> getPolicies(String serviceName, int pageSize) {
            return List.copyOf(policies);
        }

        @Override
        public JsonNode createPolicy(ObjectNode policy)
                throws RangerClientException {
            if (policies.stream().anyMatch(existing ->
                    existing.path("name").asText()
                            .equals(policy.path("name").asText()))) {
                throw new RangerClientException("duplicate policy name");
            }
            ObjectNode saved = policy.deepCopy();
            saved.put("id", ids.incrementAndGet());
            policies.add(saved);
            created++;
            operations.add("create:" + policy.path("name").asText());
            return saved;
        }

        @Override
        public JsonNode updatePolicy(long id, ObjectNode policy) {
            for (int i = 0; i < policies.size(); i++) {
                if (policies.get(i).path("id").asLong() == id) {
                    ObjectNode saved = policy.deepCopy();
                    saved.put("id", id);
                    policies.set(i, saved);
                    updated++;
                    return saved;
                }
            }
            throw new AssertionError("Unknown policy id: " + id);
        }

        @Override
        public void deletePolicy(long id) {
            policies.removeIf(policy -> policy.path("id").asLong() == id);
            deleted++;
            operations.add("delete:" + id);
        }
    }
}
