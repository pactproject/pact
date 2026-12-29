package io.github.pactproject.grafana.sync;

import io.github.pactproject.grafana.api.*;
import io.github.pactproject.grafana.model.*;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GrafanaSynchronizer {
    private static final Logger log = LoggerFactory.getLogger(GrafanaSynchronizer.class);
    private GrafanaSynchronizer() { }

    public static boolean matches(GrafanaClient client, GrafanaResource resource,
            List<GrafanaPermission> wanted) throws GrafanaClientException {
        return client.permissions(resource).stream().sorted().toList().equals(wanted);
    }

    public static void replace(String backendId, GrafanaClient client, GrafanaResource resource,
                               List<GrafanaPermission> desired) throws GrafanaClientException {
        log.debug("backend={} action=replace_acl result=started resource={}", backendId, resource);
        try {
            client.replacePermissions(resource, desired);
            if (!matches(client, resource, desired)) {
                throw new GrafanaClientException("Grafana ACL verification failed");
            }
            log.debug("backend={} action=replace_acl result=completed resource={}", backendId, resource);
        } catch (GrafanaClientException | RuntimeException e) {
            log.warn("backend={} action=replace_acl result=failed resource={}", backendId, resource);
            throw e;
        }
    }
}
