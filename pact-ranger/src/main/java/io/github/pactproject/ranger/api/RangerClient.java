package io.github.pactproject.ranger.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

public interface RangerClient {
    record Service(long id, String type, String guid) {
        public Service {
            if (id <= 0 || type == null || type.isBlank()) throw new IllegalArgumentException("Invalid Ranger service");
        }
    }

    default Service getService(String name) throws RangerClientException {
        throw new RangerClientException("Ranger client cannot verify service identity");
    }

    void ensureUser(String username)
            throws RangerClientException;

    String getServiceType(String serviceName)
            throws RangerClientException;

    JsonNode getServiceDefinition(String serviceType)
            throws RangerClientException;

    List<JsonNode> getPolicies(String serviceName, int pageSize)
            throws RangerClientException;

    JsonNode createPolicy(ObjectNode policy)
            throws RangerClientException;

    JsonNode updatePolicy(long id, ObjectNode policy)
            throws RangerClientException;

    void deletePolicy(long id)
            throws RangerClientException;
}
