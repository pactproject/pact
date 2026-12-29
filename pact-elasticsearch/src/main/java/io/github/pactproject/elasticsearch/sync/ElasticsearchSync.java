package io.github.pactproject.elasticsearch.sync;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.pactproject.api.Identity;
import io.github.pactproject.api.exception.ValidationException;
import io.github.pactproject.elasticsearch.ElasticsearchConfig;
import io.github.pactproject.elasticsearch.api.ElasticsearchClient;
import io.github.pactproject.elasticsearch.api.ElasticsearchClientException;
import io.github.pactproject.elasticsearch.api.ElasticsearchPrivileges;
import io.github.pactproject.elasticsearch.model.ElasticsearchRole;
import java.security.SecureRandom;
import java.util.*;

/** Shared native-user validation and password generation. */
final class ElasticsearchSync {
    private ElasticsearchSync() { }
    private static final SecureRandom RANDOM = new SecureRandom();

    static void validatePrivileges(ElasticsearchRole role, ElasticsearchPrivileges supported)
            throws ValidationException {
        if (!supported.cluster().containsAll(role.cluster()) || role.indices().values().stream()
                .anyMatch(values -> !supported.indices().containsAll(values))) {
            throw new ValidationException("Unknown Elasticsearch privilege in declaration for '" + role.principal() + "'");
        }
    }

    static void validateAssignments(ElasticsearchClient client, Set<String> referenced)
            throws ElasticsearchClientException, ValidationException {
        for (String name : referenced) {
            var role = client.getRole(name);
            if (role == null) throw new ValidationException("Elasticsearch role does not exist: " + name);
            if (role.path("metadata").path("pact_managed_by").asText().equals("pact")) {
                throw new ValidationException("Generated Pact roles cannot be referenced through roles: " + name + "; declare permissions instead");
            }
        }
    }

    static void validateUser(String principal, JsonNode user, ElasticsearchConfig config, boolean desired, Identity identity)
            throws ValidationException {
        if (user != null && user.path("metadata").path("_reserved").asBoolean()) {
            throw new ValidationException("Elasticsearch built-in user cannot be managed by PACT: " + principal);
        }
        if (desired && user == null && (!config.principalMode().equals("ensure") || identity == null || !identity.ensure())) {
            throw new ValidationException("Elasticsearch native user does not exist: " + principal + "; explicit ensure identity and principal-mode=ensure are required");
        }
    }

    static String generatedPassword() {
        byte[] bytes = new byte[36];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
