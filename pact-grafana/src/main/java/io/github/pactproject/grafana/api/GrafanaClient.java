package io.github.pactproject.grafana.api;

import io.github.pactproject.grafana.model.*;
import java.util.List;
import java.util.function.BiPredicate;

public interface GrafanaClient extends AutoCloseable {
    /** Verifies the authenticated organization before any catalog read or mutation. */
    void verifyOrganization() throws GrafanaClientException;
    List<GrafanaUser> users() throws GrafanaClientException;
    List<GrafanaObject> objects() throws GrafanaClientException;
    /** Read complete search results, returning at least the candidates and their ancestor chains. */
    default List<GrafanaObject> objects(BiPredicate<GrafanaResource, String> candidate) throws GrafanaClientException {
        return objects();
    }
    List<GrafanaPermission> permissions(GrafanaResource resource) throws GrafanaClientException;
    void replacePermissions(GrafanaResource resource, List<GrafanaPermission> permissions) throws GrafanaClientException;
    @Override default void close() throws GrafanaClientException { }
}
