package io.github.pactproject.kubernetes;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.github.pactproject.api.exception.StateProviderException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnableKubernetesMockClient(crud = true)
class KubernetesStateProviderTest
{
    private static final ResourceDefinitionContext DATA_ACCESS =
            new ResourceDefinitionContext.Builder()
                    .withGroup("com.example.ru")
                    .withVersion("v1")
                    .withPlural("dataaccesses")
                    .withKind("DataAccess")
                    .withNamespaced(true)
                    .build();

    private KubernetesClient kubernetesClient;

    @TempDir
    private Path tempDir;

    @Test
    void previewsClusterAggregateWithReplacementAndDeletionWithoutWriting() throws Exception {
        createDataAccess("default", "replace-me", registrySpec("alice", "read", "repository-old"));
        createDataAccess("other", "delete-me", registrySpec("bob", "write", "repository-b"));
        Path replacement = tempDir.resolve("replacement.yaml");
        Files.writeString(replacement, """
                apiVersion: com.example.ru/v1
                kind: DataAccess
                metadata:
                  namespace: default
                  name: replace-me
                spec:
                  resources:
                    - registry:
                        name: repository-new
                      access:
                        - users: [carol]
                          permissions: [read]
                """);

        try (var provider = new KubernetesStateProvider(kubernetesClient)) {
            var preview = provider.previewUnits(List.of(replacement), List.of("other/delete-me"), java.util.Set.of("registry"), java.util.Set.of());
            assertEquals(2, preview.currentResources().size());
            assertEquals(1, preview.proposed().accesses().size());
            var access = preview.proposed().accesses().iterator().next();
            assertEquals("carol", access.principal());
            assertEquals("repository-new", access.resource().target().get("repository"));
            var resources = kubernetesClient.genericKubernetesResources(DATA_ACCESS).inAnyNamespace().list().getItems();
            assertEquals(2, resources.size());
            assertEquals(registrySpec("alice", "read", "repository-old"),
                resources.stream().filter(resource -> resource.getMetadata().getName().equals("replace-me"))
                        .findFirst().orElseThrow().getAdditionalProperties().get("spec"));
            assertEquals(registrySpec("bob", "write", "repository-b"),
                resources.stream().filter(resource -> resource.getMetadata().getName().equals("delete-me"))
                        .findFirst().orElseThrow().getAdditionalProperties().get("spec"));
        }
    }

    @Test
    void previewsRepairBeforeCompilingAndResolvingSecrets() throws Exception {
        createDataAccess("default", "broken", Map.of("resources", "invalid"));
        createDataAccess("other", "obsolete", Map.of("resources", List.of(), "identities", List.of(Map.of(
                "backend", "postgres", "name", "alice", "passwordSecretRef", Map.of("name", "missing", "key", "pw")))));
        var replacement = tempDir.resolve("repair.yaml");
        Files.writeString(replacement, """
                apiVersion: com.example.ru/v1
                kind: DataAccess
                metadata: {namespace: default, name: broken}
                spec:
                  resources: []
                  identities:
                    - backend: postgres
                      name: alice
                      passwordSecretRef: {name: valid, key: pw}
                """);
        var ids = Set.of("postgres");
        var deletes = List.of("other/obsolete");
        var upserts = List.of(replacement);
        try (var provider = new KubernetesStateProvider(kubernetesClient)) {
            assertThrows(StateProviderException.class, () -> provider.previewUnits(upserts, deletes, ids, Set.of()));
            String version = createSecret("default", "valid", "pw", "secret-value");
            assertThrows(StateProviderException.class, () -> provider.previewUnits(List.of(), deletes, ids, Set.of()));
            assertThrows(StateProviderException.class, () -> provider.previewUnits(upserts, List.of(), ids, Set.of()));
            var preview = provider.previewUnits(upserts, deletes, ids, Set.of());
            assertEquals(Set.of("default/broken", "other/obsolete"), preview.currentResources().stream()
                    .map(resource -> resource.namespace() + "/" + resource.name()).collect(java.util.stream.Collectors.toSet()));
            var identity = preview.proposed().identities().iterator().next();
            assertEquals("default/valid/pw", identity.passwordSource());
            assertEquals(version, identity.passwordVersion());
            assertNull(identity.password());
        }
    }

    @Test
    void rejectsUnsupportedPreviewManifestKindsAndTopLevelFields() throws Exception {
        Path wrongKind = tempDir.resolve("wrong-kind.yaml");
        Files.writeString(wrongKind, """
                apiVersion: com.example.ru/v1
                kind: ConfigMap
                metadata:
                  namespace: default
                  name: not-a-dataaccess
                spec:
                  resources: []
                """);
        Path unsupportedField = tempDir.resolve("unsupported-field.yaml");
        Files.writeString(unsupportedField, """
                apiVersion: com.example.ru/v1
                kind: DataAccess
                metadata:
                  namespace: default
                  name: has-status
                spec:
                  resources: []
                status:
                  lastAppliedSpec: {}
                """);

        try (var provider = new KubernetesStateProvider(kubernetesClient)) {
            assertThrows(StateProviderException.class, () -> provider.previewUnits(List.of(wrongKind), List.of(), java.util.Set.of("registry"), java.util.Set.of()));
            assertThrows(StateProviderException.class, () -> provider.previewUnits(List.of(unsupportedField), List.of(), java.util.Set.of("registry"), java.util.Set.of()));
            assertTrue(kubernetesClient.genericKubernetesResources(DATA_ACCESS).inAnyNamespace().list().getItems().isEmpty());
        }
    }

    @Test
    void loadsDataAccessResources() throws StateProviderException {
        createDataAccess(
                "default",
                "alice-access",
                Map.of(
                        "resources",
                        List.of(
                                Map.of(
                                        "registry",
                                        Map.of(
                                                "name",
                                                "repository-a"
                                        ),
                                        "access",
                                        List.of(
                                                Map.of(
                                                        "users",
                                                        List.of("alice"),
                                                        "permissions",
                                                        List.of("read")
                                                )
                                        )
                                )
                        )
                )
        );

        KubernetesStateProvider provider =
                new KubernetesStateProvider(kubernetesClient);

        var state = provider.load();

        assertEquals(1, state.accesses().size());

        var access =
                state.accesses()
                        .iterator()
                        .next();

        assertEquals(
                "alice",
                access.principal()
        );

        assertEquals(
                "registry",
                access.resource().backendId()
        );

        assertEquals(
                "repository-a",
                access.resource()
                        .target()
                        .get("repository")
        );
    }

    @Test
    void loadsDataAccessResourcesFromAllNamespaces() throws StateProviderException {
        createDataAccess(
                "namespace-a",
                "alice-access",
                Map.of(
                        "resources",
                        List.of(
                                Map.of(
                                        "registry",
                                        Map.of(
                                                "name",
                                                "repository-a"
                                        ),
                                        "access",
                                        List.of(
                                                Map.of(
                                                        "users",
                                                        List.of("alice"),
                                                        "permissions",
                                                        List.of("read")
                                                )
                                        )
                                )
                        )
                )
        );

        createDataAccess(
                "namespace-b",
                "bob-access",
                Map.of(
                        "resources",
                        List.of(
                                Map.of(
                                        "registry",
                                        Map.of(
                                                "name",
                                                "repository-b"
                                        ),
                                        "access",
                                        List.of(
                                                Map.of(
                                                        "users",
                                                        List.of("bob"),
                                                        "permissions",
                                                        List.of("write")
                                                )
                                        )
                                )
                        )
                )
        );

        KubernetesStateProvider provider =
                new KubernetesStateProvider(kubernetesClient);

        var state = provider.load();

        assertEquals(2, state.accesses().size());
    }

    @Test
    void resolvesExplicitSecretNamespaceOnlyWhenTheSecretAllowsTheDataAccessNamespace() throws Exception {
        createSecret("allowed", "app-credentials", "password", "local-value");
        createSecret("credentials", "app-credentials", "password", "remote-value");
        var secret = kubernetesClient.secrets().inNamespace("credentials").withName("app-credentials").get();
        secret.getMetadata().setAnnotations(Map.of("com.example.ru/password-secret-from", "another, allowed"));
        var updated = kubernetesClient.secrets().inNamespace("credentials").resource(secret).update();
        var allowedSpec = Map.of("resources", List.of(), "identities", List.of(Map.of(
                "backend", "postgres", "name", "allowed", "passwordSecretRef",
                Map.of("namespace", "credentials", "name", "app-credentials", "key", "password"))));
        var deniedSpec = Map.of("resources", List.of(), "identities", List.of(Map.of(
                "backend", "postgres", "name", "denied", "passwordSecretRef",
                Map.of("namespace", "credentials", "name", "app-credentials", "key", "password"))));
        createDataAccess("allowed", "identity", allowedSpec);
        try (var provider = new KubernetesStateProvider(kubernetesClient)) {
            var identity = provider.load().identities().iterator().next();
            assertEquals("remote-value", identity.password().reveal());
            assertEquals("credentials/app-credentials/password", identity.passwordSource());
            assertEquals(updated.getMetadata().getResourceVersion(), identity.passwordVersion());
            createDataAccess("denied", "identity", deniedSpec);
            var failure = assertThrows(StateProviderException.class, provider::load);
            org.junit.jupiter.api.Assertions.assertFalse(failure.toString().contains("remote-value"));
        }
    }

    @Test
    void rejectsDataAccessWithoutSpec()
    {
        GenericKubernetesResource resource =
                new GenericKubernetesResource();

        resource.setApiVersion("com.example.ru/v1");
        resource.setKind("DataAccess");
        resource.setMetadata(
                new ObjectMetaBuilder()
                        .withName("invalid")
                        .withNamespace("default")
                        .build()
        );

        kubernetesClient
                .genericKubernetesResources(DATA_ACCESS)
                .inNamespace("default")
                .resource(resource)
                .create();

        KubernetesStateProvider provider =
                new KubernetesStateProvider(kubernetesClient);

        assertThrows(
                StateProviderException.class,
                provider::load
        );
    }

    @Test
    void wrapsInvalidDataAccessSpec()
    {
        createDataAccess(
                "default",
                "invalid",
                Map.of(
                        "resources",
                        "not-an-array"
                )
        );

        KubernetesStateProvider provider =
                new KubernetesStateProvider(kubernetesClient);

        assertThrows(
                StateProviderException.class,
                provider::load
        );
    }

    private void createDataAccess(
            String namespace,
            String name,
            Map<String, ?> spec)
    {
        kubernetesClient
                .genericKubernetesResources(DATA_ACCESS)
                .inNamespace(namespace)
                .resource(dataAccess(namespace, name, spec))
                .create();
    }

    private String createSecret(
            String namespace,
            String name,
            String key,
            String value)
    {
        Secret secret = new SecretBuilder()
                .withMetadata(new ObjectMetaBuilder()
                        .withName(name)
                        .withNamespace(namespace)
                        .build())
                .withData(Map.of(
                        key,
                        Base64.getEncoder().encodeToString(
                                value.getBytes(StandardCharsets.UTF_8)
                        )
                ))
                .build();
        kubernetesClient.secrets()
                .inNamespace(namespace)
                .resource(secret)
                .create();
        Secret created = kubernetesClient.secrets()
                .inNamespace(namespace)
                .withName(name)
                .get();
        return created.getMetadata().getResourceVersion();
    }

    private String replaceSecret(
            String namespace,
            String name,
            String key,
            String value)
    {
        Secret secret = kubernetesClient.secrets()
                .inNamespace(namespace)
                .withName(name)
                .get();
        secret.setData(Map.of(
                key,
                Base64.getEncoder().encodeToString(
                        value.getBytes(StandardCharsets.UTF_8)
                )
        ));
        kubernetesClient.secrets()
                .inNamespace(namespace)
                .resource(secret)
                .update();
        return kubernetesClient.secrets()
                .inNamespace(namespace)
                .withName(name)
                .get()
                .getMetadata()
                .getResourceVersion();
    }

    private GenericKubernetesResource dataAccess(
            String namespace,
            String name,
            Map<String, ?> spec)
    {
        GenericKubernetesResource resource =
                new GenericKubernetesResource();

        resource.setApiVersion("com.example.ru/v1");
        resource.setKind("DataAccess");
        resource.setMetadata(
                new ObjectMetaBuilder()
                        .withName(name)
                        .withNamespace(namespace)
                        .build()
        );
        resource.setAdditionalProperty("spec", spec);
        return resource;
    }

    @Test
    void deduplicatesAccessesFromDifferentDataAccessResources()
            throws StateProviderException
    {
        Map<String, ?> spec = Map.of(
                "resources",
                List.of(
                        Map.of(
                                "registry",
                                Map.of(
                                        "name",
                                        "repository-a"
                                ),
                                "access",
                                List.of(
                                        Map.of(
                                                "users",
                                                List.of("alice"),
                                                "permissions",
                                                List.of("read")
                                        )
                                )
                        )
                )
        );

        createDataAccess(
                "namespace-a",
                "access-a",
                spec
        );

        createDataAccess(
                "namespace-b",
                "access-b",
                spec
        );

        KubernetesStateProvider provider =
                new KubernetesStateProvider(kubernetesClient);

        var state = provider.load();

        assertEquals(1, state.accesses().size());
    }

    @Test
    void wrapsInvalidDataAccessResource()
    {
        createDataAccess(
                "default",
                "invalid",
                Map.of(
                        "resources",
                        List.of("not-an-object")
                )
        );

        KubernetesStateProvider provider =
                new KubernetesStateProvider(kubernetesClient);

        assertThrows(
                StateProviderException.class,
                provider::load
        );
    }

    private Map<String, ?> registrySpec(String user, String permission)
    {
        return registrySpec(user, permission, "repository-a");
    }

    private Map<String, ?> registrySpec(String user, String permission, String repository)
    {
        return Map.of(
                "resources",
                List.of(
                        Map.of(
                                "registry",
                                Map.of("name", repository),
                                "access",
                                List.of(
                                        Map.of(
                                                "users",
                                                List.of(user),
                                                "permissions",
                                                List.of(permission)
                                        )
                                )
                        )
                )
        );
    }
}
