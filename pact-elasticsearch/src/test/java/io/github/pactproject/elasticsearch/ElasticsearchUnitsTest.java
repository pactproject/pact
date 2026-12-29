package io.github.pactproject.elasticsearch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.pactproject.api.*;
import io.github.pactproject.api.value.Value;
import io.github.pactproject.core.InMemoryUnitStore;
import io.github.pactproject.core.UnitEngine;
import io.github.pactproject.core.api.StoredState;
import io.github.pactproject.core.api.UnitStore;
import io.github.pactproject.spi.BackendException;
import io.github.pactproject.elasticsearch.api.*;
import io.github.pactproject.elasticsearch.compile.ElasticsearchRoleCompiler;
import io.github.pactproject.spi.Declaration;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.*;

import static io.github.pactproject.core.UnitEngine.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class ElasticsearchUnitsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final InMemoryUnitStore store = new InMemoryUnitStore();
    private final Client client = new Client();
    private UnitEngine engine = new UnitEngine("dev", store);
    private final String generated = ElasticsearchRoleCompiler.roleName("west", "alice");

    private ElasticsearchUnits backend() {
        return new ElasticsearchUnits("west", new ElasticsearchConfig(
                URI.create("https://search"), "pact", "private", null, "ensure"), client);
    }

    private static Declaration<PactState> grant(String user, String shared) {
        Map<String, Value> attributes = shared == null
                ? Map.of("permissions", Value.object(Map.of("cluster", Value.set(Set.of(Value.string("monitor"))))))
                : Map.of("roles", Value.set(Set.of(Value.string(shared))));
        return new Declaration<>(user + "-grant-" + shared, new PactState(Set.of(
                new Access(user, new Resource("west", Map.of("cluster", "*")), attributes))));
    }

    private static Declaration<PactState> identity(String version) {
        var identity = new Identity("west", "alice", true, version == null ? null : "ns/secret#key",
                version, version == null ? null : new SecretValue("sensitive-" + version));
        return new Declaration<>("account", new PactState(Set.of(), Set.of(identity)));
    }

    @SafeVarargs private final List<UnitEngine.Status> run(Declaration<PactState>... input) throws Exception {
        return engine.reconcile(backend(), List.of(input), () -> {})
                .stream().map(UnitEngine.Result::status).toList();
    }

    @Test void rejectsOldCheckpointBeforeAnyUserWrites() throws Exception {
        store.bind("dev", "west", new UnitStore.Binding("elasticsearch", "cluster"));
        var old = new StoredState("elasticsearch", 1, "{}");
        store.put("dev", "west", "user/bob", 0, old);
        client.add("bob", "outside");
        var error = assertThrows(BackendException.class, () -> run(identity(null)));
        assertTrue(error.getMessage().contains("schema version"));
        assertEquals(0, client.writes);
        assertEquals(old, store.load("dev", "west").get("user/bob").state());
        assertEquals(Set.of("outside"), client.rolesOf("bob"));
    }

    @Test void checkpointBindsUsernameAndEndpointWithoutRoleHistory() throws Exception {
        client.add("alice");
        client.roles.put("shared", JSON.createObjectNode());
        assertEquals(List.of(APPLIED), run(grant("alice", "shared")));
        var row = store.load("dev", "west").get("user/alice");
        assertEquals(2, row.state().version());
        var json = JSON.readTree(row.state().json());
        assertEquals(3, json.size());
        assertEquals("alice", json.path("principal").asText());
        assertEquals("https://search", json.path("endpoint").asText());
        assertTrue(json.path("credential").isNull());

        for (String field : List.of("principal", "endpoint")) {
            var changed = ((ObjectNode) json.deepCopy()).put(field, "different");
            store.put("dev", "west", "user/alice", row.revision(),
                    new StoredState("elasticsearch", 2, changed.toString()));
            assertEquals(List.of(FAILED), run());
            assertEquals(Set.of("shared"), client.rolesOf("alice"));
            row = store.load("dev", "west").get("user/alice");
        }
    }

    @Test void previewRestartAndFinalRemovalPreserveSharedDefinitions() throws Exception {
        client.add("alice", "other");
        client.roles.put("shared", JSON.createObjectNode());
        var direct = grant("alice", null);
        var shared = grant("alice", "shared");
        var preview = engine.preview(backend(), List.of(direct, shared));
        assertEquals(2, preview.getFirst().report().orElseThrow().lines().count());
        assertEquals(0, client.writes);
        assertTrue(store.load("dev","west").isEmpty());
        assertEquals(List.of(APPLIED), run(direct, shared));
        assertEquals(Set.of("shared", generated), client.rolesOf("alice"));
        assertEquals(List.of(APPLIED), run(shared, direct));
        engine = new UnitEngine("dev", store);
        assertEquals(List.of(APPLIED), run(direct));
        assertEquals(Set.of(generated), client.rolesOf("alice"));
        assertEquals(List.of(RELEASED), run());
        assertEquals(Set.of(), client.rolesOf("alice"));
        assertFalse(client.users.get("alice").path("enabled").asBoolean());
        assertEquals(Set.of("shared"), client.roles.keySet());
        assertTrue(store.load("dev","west").isEmpty());
    }

    @Test void lostAssignmentResponseKeepsPeersAndAllowsCleanupAfterRestart() throws Exception {
        client.add("alice", "other");
        client.add("bob");
        client.roles.put("shared", JSON.createObjectNode());
        client.loseUser = true;
        var shared = grant("alice", "shared");
        var bob = grant("bob", null);
        assertEquals(List.of(FAILED, APPLIED), run(shared, bob));
        assertTrue(store.load("dev","west").containsKey("user/alice"));
        engine = new UnitEngine("dev", store);
        assertEquals(List.of(RELEASED, APPLIED), run(bob));
        assertEquals(Set.of(), client.rolesOf("alice"));
        assertTrue(client.roles.containsKey("shared"));
    }

    @Test void identityOnlyRotationRecoversRevertedVersionWithoutStoringPassword() throws Exception {
        var first = identity("one");
        assertEquals(List.of(APPLIED), run(first));
        assertEquals("sensitive-one", client.password);
        assertEquals(List.of(APPLIED), run(identity("one")));
        engine = new UnitEngine("dev", store);
        assertEquals(List.of(APPLIED), run(first));
        assertEquals(1, client.writes);
        client.losePassword = true;
        assertEquals(List.of(FAILED), run(identity("two")));
        assertEquals("sensitive-two", client.password);
        var row = store.load("dev","west").get("user/alice");
        assertFalse(row.state().json().contains("sensitive"));
        assertTrue(JSON.readTree(row.state().json()).path("credential").isNull());
        engine = new UnitEngine("dev", store);
        assertEquals(List.of(APPLIED), run(first));
        assertEquals("sensitive-one", client.password);
        var saved = store.load("dev", "west").get("user/alice").state();
        assertEquals("one", JSON.readTree(saved.json()).at("/credential/version").asText());
        assertFalse(saved.json().contains("sensitive"));
        assertEquals(List.of(RELEASED), run());
        assertTrue(client.users.containsKey("alice"));
    }

    @Test void generatedPasswordIsCreationOnlyAndAuthoritativeScopeIsLocal() throws Exception {
        run(identity(null));
        assertNotNull(client.password);
        client.password = "manual";
        client.add("alice", "undeclared");
        client.add("bob", "outside");
        engine = new UnitEngine("dev", store);
        assertEquals(List.of(APPLIED), run(identity(null)));
        assertEquals("manual", client.password);
        assertTrue(client.rolesOf("alice").isEmpty());
        assertEquals(Set.of("outside"), client.rolesOf("bob"));
    }

    @Test void invalidSiblingDoesNotPreventIndependentEnsure() throws Exception {
        client.add("bob");
        assertEquals(List.of(APPLIED, FAILED), run(identity(null), grant("bob","missing")));
        assertEquals(1, client.writes);
        assertTrue(client.users.containsKey("alice"));
        run(identity(null), grant("alice",null));
        int writes = client.writes;
        client.roles.put(generated, JSON.createObjectNode());
        assertEquals(List.of(FAILED), run());
        assertEquals(writes, client.writes);
    }

    @Test void readBackDetectsIgnoredUserUpdateAndRetryRepairsIt() throws Exception {
        client.add("alice");
        client.ignoreUser = true;
        assertEquals(List.of(FAILED), run(grant("alice", null)));
        client.ignoreUser = false;
        assertEquals(List.of(APPLIED), run(grant("alice", null)));
        assertEquals(Set.of(generated), client.rolesOf("alice"));
    }

    @Test void generatedRoleReplacedAfterPutIsNotAssignedAndRestartCanRetry() throws Exception {
        client.add("alice", "other");
        var foreign = JSON.createObjectNode().put("description", "other writer");
        var input = grant("alice", null);
        client.afterWrite = () -> client.roles.put(generated, foreign);
        var outcome = engine.reconcile(backend(), List.of(input), () -> {});
        assertEquals(FAILED, outcome.getFirst().status());
        assertEquals(1, client.writes);
        assertEquals(Set.of("other"), client.rolesOf("alice"));
        assertTrue(store.load("dev","west").containsKey("user/alice"));
        engine = new UnitEngine("dev", store);
        assertEquals(List.of(FAILED), run(input));
        assertEquals(foreign, client.roles.get(generated));
        client.roles.remove(generated);
        assertEquals(List.of(APPLIED), run(input));
        assertEquals(Set.of(generated), client.rolesOf("alice"));
    }

    @Test void sharedRoleRemovedAfterGeneratedRoleWriteBlocksAssignment() throws Exception {
        client.add("alice");
        client.roles.put("shared", JSON.createObjectNode());
        var inputs = List.of(grant("alice", null), grant("alice", "shared"));
        client.afterWrite = () -> client.roles.remove("shared");
        var result = engine.reconcile(backend(), inputs, () -> {});
        assertEquals(FAILED, result.getFirst().status());
        assertTrue(client.rolesOf("alice").isEmpty());
        assertEquals(1, client.writes);
        assertEquals(List.of(RELEASED), run());
        assertFalse(client.roles.containsKey(generated));
    }

    @Test void accountReplacementAfterAssignmentBlocksPasswordWrite() throws Exception {
        client.add("alice");
        var inputs = List.of(grant("alice", null), identity("one"));
        client.afterWrite = () -> client.add("alice", "other");
        var result = engine.reconcile(backend(), inputs, () -> {});
        assertEquals(FAILED, result.getFirst().status());
        assertNull(client.password);
        assertEquals(Set.of("other"), client.rolesOf("alice"));
        assertTrue(store.load("dev","west").containsKey("user/alice"));
    }

    @Test void roleReplacedDuringRevocationIsNeverDeleted() throws Exception {
        client.add("alice");
        assertEquals(List.of(APPLIED), run(grant("alice", null)));
        var foreign = JSON.createObjectNode().put("description", "other writer");
        client.afterWrite = () -> client.roles.put(generated, foreign);
        var outcome = engine.reconcile(backend(), List.of(), () -> {});
        assertEquals(FAILED, outcome.getFirst().status());
        assertEquals(foreign, client.roles.get(generated));
        assertTrue(store.load("dev","west").containsKey("user/alice"));
    }

    @Test void rechecksThousandUsersWithoutRewritingUnchangedGrants() throws Exception {
        var inputs = new ArrayList<Declaration<PactState>>();
        for (int i = 0; i < 1000; i++) {
            var name = "user-" + i;
            client.add(name);
            inputs.add(grant(name, null));
        }
        var target = backend();
        var initial = engine.reconcile(target, inputs, () -> {});
        assertEquals(1000, initial.size());
        assertTrue(initial.stream().allMatch(result -> result.status() == APPLIED));
        client.readUsers.clear();
        int writes = client.writes;
        client.userReads = client.roleReads = client.privilegeReads = 0;
        var repeated = engine.reconcile(target, inputs, () -> {});
        assertEquals(1000, repeated.stream().filter(result -> result.status() == APPLIED).count());
        assertEquals(1000, client.userReads);
        assertEquals(1000, client.roleReads);
        assertEquals(1, client.privilegeReads);
        assertEquals(1000, client.readUsers.size());
        assertEquals(writes, client.writes);
        client.readUsers.clear();

        client.roles.put("shared", JSON.createObjectNode());
        inputs.set(73, grant("user-73", "shared"));
        var changed = engine.reconcile(target, inputs, () -> {});
        assertEquals(1000, changed.stream().filter(result -> result.status() == APPLIED).count());
        assertEquals(1000, client.readUsers.size());
        assertEquals(Set.of("shared"), client.rolesOf("user-73"));
    }

    @Test void unchangedInputRepairsDriftAndVerifiesRemovalEvenWithoutWrites() throws Exception {
        client.add("alice");
        var input = grant("alice", null);
        assertEquals(List.of(APPLIED), run(input));
        client.add("alice");
        assertEquals(List.of(APPLIED), run(input));
        assertEquals(Set.of(generated), client.rolesOf("alice"));

        client.add("alice");
        client.roles.remove(generated);
        client.userReads = client.roleReads = 0;
        int writes = client.writes;
        assertEquals(List.of(RELEASED), run());
        assertEquals(3, client.userReads);
        assertEquals(3, client.roleReads);
        assertEquals(writes, client.writes);
    }

    @Test void privilegeReadsAreSharedWithinOnePassButNeverAcrossPasses() throws Exception {
        client.add("alice");
        client.add("bob");
        var inputs = List.of(grant("alice", null), grant("bob", null));
        var target = backend();
        engine.preview(target, inputs);
        assertEquals(1, client.privilegeReads);
        var results = engine.reconcile(target, inputs, () -> {});
        assertEquals(List.of(APPLIED, APPLIED), results.stream().map(UnitEngine.Result::status).toList());
        assertEquals(3, client.privilegeReads);
        engine.reconcile(target, inputs, () -> {});
        assertEquals(4, client.privilegeReads);
        engine.reconcile(target, inputs, () -> {});
        assertEquals(5, client.privilegeReads);
    }

    private static final class Client implements ElasticsearchClient {
        @Override public String clusterUuid() { return "cluster"; }
        final Map<String, JsonNode> users = new HashMap<>(), roles = new HashMap<>();
        boolean loseUser, losePassword, ignoreUser;
        String password;
        int writes;
        Runnable afterWrite = () -> {};
        private void written() {
            var action = afterWrite;
            afterWrite = () -> {};
            action.run();
        }

        void add(String user, String... names) {
            var body = JSON.createObjectNode().put("username", user).put("enabled", false);
            body.putObject("metadata");
            body.set("roles", JSON.valueToTree(names));
            users.put(user, body);
        }
        Set<String> rolesOf(String user) {
            var result = new HashSet<String>();
            users.get(user).path("roles").forEach(name -> result.add(name.asText()));
            return result;
        }
        int privilegeReads, userReads, roleReads;
        public ElasticsearchPrivileges getPrivileges() {
            privilegeReads++;
            return new ElasticsearchPrivileges(Set.of("monitor"), Set.of("read"));
        }
        public JsonNode getRole(String name) { roleReads++; return roles.get(name); }
        final Set<String> readUsers = new HashSet<>();
        public JsonNode getUser(String name) { userReads++; readUsers.add(name); return users.get(name); }
        public void putRole(String name, JsonNode body) { writes++; roles.put(name,body); written(); }
        public void deleteRole(String name) { writes++; roles.remove(name); }
        public void putUser(String name, JsonNode body) throws ElasticsearchClientException {
            writes++;
            if (ignoreUser) return;
            ObjectNode stored = body.deepCopy();
            if (stored.has("password")) password = stored.remove("password").asText();
            stored.put("username", name);
            if (!stored.has("metadata")) stored.putObject("metadata");
            users.put(name, stored);
            written();
            if (loseUser) {
                loseUser = false;
                throw new ElasticsearchClientException("Lost response");
            }
        }
        public void updatePassword(String name, String value) throws ElasticsearchClientException {
            writes++;
            password = value;
            if (losePassword) {
                losePassword = false;
                throw new ElasticsearchClientException("Lost response");
            }
        }
    }
}
