package io.github.pactproject.postgresql;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.github.pactproject.core.InMemoryUnitStore;
import io.github.pactproject.core.UnitEngine;
import io.github.pactproject.kubernetes.KubernetesStateProvider;
import io.github.pactproject.postgresql.client.JdbcPostgreSqlClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.util.*;

import static io.github.pactproject.postgresql.PostgreSqlLiveIntegrationTest.*;
import static org.junit.jupiter.api.Assertions.*;

@EnableKubernetesMockClient(crud = true)
@EnabledIfSystemProperty(named = "pact.integration", matches = "true")
class PostgreSqlUnitProviderLiveIntegrationTest {
    KubernetesClient client;

    @Test void finalDeletionRevokesTheDatabaseAndRetainsTheRole() throws Exception {
        var config = lifecycleConfig();
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String db = "unit_" + suffix, role = "reader_" + suffix, id = "warehouse-east";
        createDatabase(config, db);
        try {
            createFixture(config, db, "pact_it");
            var cr = new GenericKubernetesResource();
            cr.setApiVersion("com.example.ru/v1");
            cr.setKind("DataAccess");
            cr.setMetadata(new ObjectMetaBuilder().withName("reader").withNamespace("default").withGeneration(1L).build());
            cr.setAdditionalProperty("spec", Map.of(
                    "identities", List.of(Map.of("backend", id, "name", role)),
                    "resources", List.of(Map.of(id, Map.of("database", db, "schema", "pact_it"),
                            "access", List.of(Map.of("users", List.of(role), "defaultPrivileges",
                                    Map.of("permissions", Map.of("table", List.of("SELECT")))))))));
            var context = new ResourceDefinitionContext.Builder().withGroup("com.example.ru").withVersion("v1")
                    .withPlural("dataaccesses").withKind("DataAccess").withNamespaced(true).build();
            var api = client.genericKubernetesResources(context).inNamespace("default");
            api.resource(cr).create();
            var store = new InMemoryUnitStore();
            var backend = new PostgreSqlUnits(id, new JdbcPostgreSqlClient(config));
            try (var provider = new KubernetesStateProvider(client)) {
                provider.startUnits(new UnitEngine("it", store, List.of(backend), Set.of(id)));
                var status = (Map<?, ?>) api.withName("reader").get().getAdditionalProperties().get("status");
                assertTrue(status == null || status.isEmpty());
                assertTablePrivilege(config, db, role, "pact_it", "probe", "SELECT", true);
                assertTrue(store.load("it", id).containsKey("database/" + db));
                api.withName("reader").delete();
                long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
                while (!store.load("it", id).isEmpty() && System.nanoTime() < deadline) Thread.sleep(50);
                assertTrue(store.load("it", id).isEmpty());
                // has_table_privilege by name would fail if the login had been deleted.
                assertTablePrivilege(config, db, role, "pact_it", "probe", "SELECT", false);
            }
        } finally {
            dropDatabaseAndRole(config, db, role);
        }
    }
}
