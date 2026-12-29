package io.github.pactproject.ranger.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.pactproject.ranger.api.RangerClient;
import io.github.pactproject.ranger.api.RangerClientException;


import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

public final class RangerPolicySync {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RangerPolicySync.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> POLICY_ITEM_FIELDS = List.of(
            "policyItems", "denyPolicyItems", "dataMaskPolicyItems", "rowFilterPolicyItems");
    private static final List<String> SEMANTIC_FIELDS = List.of(
            "name",
            "service",
            "serviceType",
            "resources",
            "policyType",
            "policyPriority",
            "isEnabled",
            "isAuditEnabled",
            "isOverride",
            "isDenyAllElse",
            "policyLabels",
            "policyItems",
            "denyPolicyItems",
            "allowExceptions",
            "denyExceptions",
            "additionalResources",
            "dataMaskPolicyItems",
            "rowFilterPolicyItems",
            "conditions",
            "validitySchedules"
    );

    private final RangerClient client;
    private final String serviceName;
    private final int pageSize;
    private final String backendId;

    public RangerPolicySync(RangerClient client, String serviceName, int pageSize) {
        this(client, serviceName, pageSize, serviceName);
    }

    public RangerPolicySync(RangerClient client, String serviceName, int pageSize, String backendId) {
        this.client = client;
        this.serviceName = serviceName;
        this.pageSize = pageSize;
        this.backendId = backendId;
    }

    public List<JsonNode> getPolicies()
            throws RangerClientException {
        List<JsonNode> policies = client.getPolicies(serviceName, pageSize);
        validateService(policies);
        return List.copyOf(policies);
    }

    private record Diff(List<JsonNode> creates, List<Update> updates, List<JsonNode> deletes, Set<String> users) {}

    public boolean matches(List<JsonNode> actual, List<? extends JsonNode> desired) {
        var diff = diff(actual, desired);
        return diff.creates().isEmpty() && diff.updates().isEmpty() && diff.deletes().isEmpty();
    }

    public String preview(List<JsonNode> actual, List<? extends JsonNode> desired) {
        var diff = diff(actual, desired);
        var changes = new ArrayList<String>();
        diff.creates().forEach(p -> changes.add("create policy " + p.path("name").asText()));
        diff.updates().forEach(u -> changes.add("update policy " + u.policy().path("name").asText()));
        diff.deletes().forEach(p -> changes.add("delete policy " + p.path("name").asText()));
        if (!diff.users().isEmpty()) {
            changes.add("Ranger may create missing users for " + diff.users().size() + " referenced principals");
        }
        return String.join("\n", changes);
    }

    private Diff diff(List<JsonNode> actual, List<? extends JsonNode> desired) {
        validateService(actual);
        Map<String, JsonNode> actualByName =
                indexByName(actual);
        Map<String, JsonNode> desiredByName = indexByName(desired);
        List<JsonNode> creates = new ArrayList<>();
        List<Update> updates = new ArrayList<>();
        List<JsonNode> deletes = new ArrayList<>();

        for (Map.Entry<String, JsonNode> entry : desiredByName.entrySet()) {
            JsonNode current = actualByName.get(entry.getKey());
            if (current == null) {
                creates.add(entry.getValue());
            }
            else if (!semanticallyEqual(current, entry.getValue())) {
                long id = requiredId(current);
                updates.add(new Update(id, entry.getValue()));
            }
        }

        for (Map.Entry<String, JsonNode> entry : actualByName.entrySet()) {
            if (!desiredByName.containsKey(entry.getKey())) {
                requiredId(entry.getValue());
                deletes.add(entry.getValue());
            }
        }

        Set<String> users = new java.util.TreeSet<>();
        for (JsonNode policy : desired) {
            collectUsers(policy, users);
        }
        return new Diff(creates, updates, deletes, users);
    }

    private void validateService(List<JsonNode> policies) {
        for (JsonNode policy : policies) {
            if (!policy.path("service").isTextual() || !serviceName.equals(policy.path("service").asText())) {
                throw new IllegalArgumentException("Ranger policy catalog contains a missing or unexpected service");
            }
        }
    }

    public void synchronize(List<JsonNode> actual, List<? extends JsonNode> desired)
            throws RangerClientException {
        var diff = diff(actual, desired);
        for (String user : diff.users()) {
            log.debug("backend={} service={} action=ensure_user result=started principal={}", backendId, serviceName, user);
            client.ensureUser(user);
            log.debug("backend={} service={} action=ensure_user result=completed principal={}", backendId, serviceName, user);
        }

        log.info("backend={} service={} phase=diff planned_create={} planned_update={} planned_delete={}",
                backendId, serviceName, diff.creates().size(), diff.updates().size(), diff.deletes().size());
        for (JsonNode create : diff.creates()) {
            operation("create_policy", "started", create);
            client.createPolicy(asObject(stripServerFields(create)));
            operation("create_policy", "completed", create);
        }
        for (Update update : diff.updates()) {
            operation("update_policy", "started", update.policy());
            client.updatePolicy(
                    update.id(),
                    asObject(stripServerFields(update.policy()))
            );
            operation("update_policy", "completed", update.policy());
        }
        for (JsonNode delete : diff.deletes()) {
            operation("delete_policy", "started", delete);
            client.deletePolicy(requiredId(delete));
            operation("delete_policy", "completed", delete);
        }
    }

    private void operation(String action, String result, JsonNode policy) {
        if (log.isDebugEnabled()) log.debug("backend={} service={} action={} result={} policy={}", backendId, serviceName,
                action, result, io.github.pactproject.api.DiagnosticSanitizer.redact(policy.toString()));
    }

    private static void collectUsers(JsonNode policy, Set<String> users) {
        for (String field : POLICY_ITEM_FIELDS) {
            JsonNode items = policy.path(field);
            if (!items.isArray()) {
                continue;
            }
            for (JsonNode item : items) {
                JsonNode itemUsers = item.path("users");
                if (itemUsers.isArray()) {
                    itemUsers.forEach(user -> {
                        if (user.isTextual() && !user.asText().isBlank()) {
                            users.add(user.asText());
                        }
                    });
                }
            }
        }
    }

    private static boolean semanticallyEqual(JsonNode actual, JsonNode desired) {
        return semanticPolicy(actual).equals(semanticPolicy(desired));
    }

    private static JsonNode semanticPolicy(JsonNode policy) {
        ObjectNode result = MAPPER.createObjectNode();
        for (String field : SEMANTIC_FIELDS) {
            JsonNode value = policy.get(field);
            if (value == null || value.isNull()) {
                if (isArrayField(field)) {
                    value = MAPPER.createArrayNode();
                }
                else if (isBooleanField(field)) {
                    value = MAPPER.getNodeFactory().booleanNode(
                            "isEnabled".equals(field)
                                    || "isAuditEnabled".equals(field)
                    );
                }
                else if ("policyType".equals(field)
                        || "policyPriority".equals(field)) {
                    value = MAPPER.getNodeFactory().numberNode(0);
                }
                else {
                    continue;
                }
            }
            result.set(field, normalize(value, POLICY_ITEM_FIELDS.contains(field)));
        }
        return result;
    }

    private static JsonNode normalize(JsonNode node, boolean policyItems) {
        if (node.isObject()) {
            ObjectNode result = MAPPER.createObjectNode();
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            names.sort(String::compareTo);
            for (String name : names) {
                result.set(name, normalize(node.get(name), false));
            }
            return result;
        }
        if (node.isArray()) {
            List<JsonNode> items = new ArrayList<>();
            for (var item : node) {
                var normalized = normalize(item, false);
                // Ranger 2.9 omits empty subject lists on read. Canonicalize before sorting.
                if (policyItems && normalized instanceof ObjectNode object) {
                    for (String field : List.of("groups", "roles")) {
                        if (object.get(field) instanceof ArrayNode subjects && subjects.isEmpty()) {
                            object.remove(field);
                        }
                    }
                }
                items.add(normalized);
            }
            items.sort(Comparator.comparing(JsonNode::toString));
            ArrayNode result = MAPPER.createArrayNode();
            items.forEach(result::add);
            return result;
        }
        return node.deepCopy();
    }

    private static JsonNode stripServerFields(JsonNode policy) {
        ObjectNode result = asObject(policy.deepCopy());
        result.remove(List.of(
                "id",
                "createTime",
                "updateTime",
                "createdBy",
                "updatedBy",
                "version"
        ));
        return result;
    }

    private static Map<String, JsonNode> indexByName(
            List<? extends JsonNode> policies
    ) {
        Map<String, JsonNode> result = new TreeMap<>();
        for (JsonNode policy : policies) {
            String name = policy.path("name").asText();
            if (name.isBlank()) {
                throw new IllegalArgumentException(
                        "Ranger policy has no name"
                );
            }
            if (result.put(name, policy) != null) {
                throw new IllegalArgumentException(
                        "Duplicate Ranger policy name: " + name
                );
            }
        }
        return result;
    }

    private static long requiredId(JsonNode policy) {
        JsonNode id = policy.get("id");
        if (id == null || !id.canConvertToLong() || id.asLong() < 1) {
            throw new IllegalArgumentException(
                    "Ranger managed policy has no valid id"
            );
        }
        return id.asLong();
    }

    private static boolean isArrayField(String field) {
        return Set.of(
                "policyLabels",
                "policyItems",
                "denyPolicyItems",
                "allowExceptions",
                "denyExceptions",
                "additionalResources",
                "dataMaskPolicyItems",
                "rowFilterPolicyItems",
                "conditions",
                "validitySchedules"
        ).contains(field);
    }

    private static boolean isBooleanField(String field) {
        return Set.of(
                "isEnabled",
                "isAuditEnabled",
                "isOverride",
                "isDenyAllElse"
        ).contains(field);
    }

    private static ObjectNode asObject(JsonNode node) {
        if (!(node instanceof ObjectNode object)) {
            throw new IllegalArgumentException(
                    "Ranger policy must be a JSON object"
            );
        }
        return object;
    }

    private record Update(long id, JsonNode policy) {
    }
}
