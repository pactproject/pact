package io.github.pactproject.kubernetes;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.github.pactproject.api.exception.BackendOperationException;
import io.github.pactproject.api.Identity;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.exception.StateProviderException;
import io.github.pactproject.api.exception.StateReconciliationException;
import io.github.pactproject.api.StateReconciler;
import io.github.pactproject.api.Backend;
import io.github.pactproject.artifactkeeper.ArtifactKeeperBackend;
import io.github.pactproject.artifactkeeper.api.ArtifactKeeperApiPermission;
import io.github.pactproject.artifactkeeper.api.ArtifactKeeperApiRepository;
import io.github.pactproject.artifactkeeper.api.ArtifactKeeperApiUser;
import io.github.pactproject.artifactkeeper.api.ArtifactKeeperClient;
import io.github.pactproject.core.PactCore;
import io.github.pactproject.kubernetes.compile.DataAccessCompiler;
import io.github.pactproject.kubernetes.config.KubernetesConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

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
            var preview = provider.preview(List.of(replacement), List.of("other/delete-me"));
            assertEquals(2, preview.current().accesses().size());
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
            assertThrows(StateProviderException.class, () -> provider.preview(List.of(wrongKind), List.of()));
            assertThrows(StateProviderException.class, () -> provider.preview(List.of(unsupportedField), List.of()));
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
    void watchesResourcesAndAppliesRegistryPermissions()
            throws Exception
    {
        var reconciler = new RecordingReconciler();
        var provider = new KubernetesStateProvider(kubernetesClient);
        Map<String, ?> spec = registrySpec("alice", "read");

        provider.start(reconciler);
        createDataAccess("default", "watched", spec);

        GenericKubernetesResource updated =
                awaitDataAccess("default", "watched", resource ->
                        !hasFinalizer(resource)
                                && statusPhase(resource).equals("Ready"));

        awaitAppliedStateCount(reconciler, 1);
        assertEquals(1, reconciler.appliedStates.size());
        PactState expected = new DataAccessCompiler().compile(List.of(spec));
        assertTrue(reconciler.appliedStates.stream()
                .allMatch(expected::equals));
        assertEquals(
                spec,
                updated.getAdditionalProperties()
                        .get("status") instanceof Map<?, ?> status
                        ? status.get("lastAppliedSpec")
                        : null
        );
        provider.close();
    }

    @Test
    void startupAppliesCompleteCurrentStateInsteadOfMixingRestoredSnapshots() throws Exception {
        var oldA = registrySpec("old-a", "read");
        var oldB = registrySpec("old-b", "read");
        var currentA = registrySpec("current-a", "write");
        var currentB = registrySpec("current-b", "write");
        for (var entry : List.of(
                Map.entry("startup-a", List.of(oldA, currentA)),
                Map.entry("startup-b", List.of(oldB, currentB)))) {
            var resource = dataAccess("default", entry.getKey(), entry.getValue().get(1));
            resource.setAdditionalProperty("status", Map.of(
                    "phase", "Applying", "observedGeneration", 1,
                    "lastAppliedSpec", entry.getValue().get(0)));
            kubernetesClient.genericKubernetesResources(DATA_ACCESS)
                    .inNamespace("default").resource(resource).create();
        }
        var reconciler = new RecordingReconciler();
        try (var provider = new KubernetesStateProvider(kubernetesClient)) {
            provider.start(reconciler);
            var expected = new DataAccessCompiler().compile(List.of(currentA, currentB));
            assertEquals(new DataAccessCompiler().compile(List.of(oldA, oldB)), reconciler.restoredState);
            assertEquals(expected, reconciler.appliedStates.getFirst());
            for (String name : List.of("startup-a", "startup-b")) {
                awaitDataAccess("default", name, resource -> statusPhase(resource).equals("Ready"));
            }
            assertTrue(reconciler.appliedStates.stream().allMatch(expected::equals));
        }
    }

    @Test
    void startupAppliesValidResourceAlongsideInvalidSpec() throws Exception {
        createDataAccess("default", "valid", registrySpec("alice", "read"));
        createDataAccess("default", "invalid", Map.of("resources", "not-an-array"));
        var reconciler = new RecordingReconciler();
        try (var provider = new KubernetesStateProvider(kubernetesClient)) {
            provider.start(reconciler);
            awaitDataAccess("default", "invalid", resource -> statusPhase(resource).equals("Error"));
            awaitDataAccess("default", "valid", resource -> statusPhase(resource).equals("Ready"));
            assertEquals(new DataAccessCompiler().compile(List.of(registrySpec("alice", "read"))),
                    reconciler.appliedStates.getFirst());
        }
    }

    @Test
    void startupIsolatesMissingPrincipalAndRetainsItsLastSuccessfulAccess() throws Exception {
        var previous = registrySpec("bob", "read");
        var bad = dataAccess("default", "bad", registrySpec("missing", "write"));
        bad.setAdditionalProperty("status", Map.of("lastAppliedSpec", previous));
        kubernetesClient.genericKubernetesResources(DATA_ACCESS).inNamespace("default").resource(bad).create();
        createDataAccess("default", "good", registrySpec("alice", "write"));
        var client = new RegistryClient();
        try (var core = new PactCore(List.of(new ArtifactKeeperBackend("registry", client)));
             var provider = new KubernetesStateProvider(kubernetesClient)) {
            provider.start(new ArtifactKeeperControllerProcess.CoreReconciler(core));
            var failed = awaitDataAccess("default", "bad", resource -> statusPhase(resource).equals("Error"));
            var ready = awaitDataAccess("default", "good", resource -> statusPhase(resource).equals("Ready"));
            assertTrue(status(failed).get("lastError").toString().contains("user not found: missing"));
            assertEquals(previous, status(failed).get("lastAppliedSpec"));
            assertNull(status(ready).get("lastError"));
            assertEquals(Set.of(Set.of("read"), Set.of("write")), client.getPermissions().stream()
                    .map(ArtifactKeeperApiPermission::actions).collect(java.util.stream.Collectors.toSet()));
        }
    }

    @Test
    void missingPreviouslyAppliedSecretDoesNotFailAnUnrelatedBackendEvent() throws Exception {
        var registryStates = new CopyOnWriteArrayList<PactState>();
        Backend registry = new Backend() {
            public String id() { return "registry"; }
            public void apply(PactState state) { registryStates.add(state); }
        };
        Backend search = new Backend() {
            public String id() { return "postgres"; }
            public void validateIdentities(Set<Identity> identities) { }
            public void apply(PactState state) {
                assertTrue(state.identities().stream().allMatch(identity -> identity.password() != null));
            }
        };
        createSecret("default", "app-credentials", "password", "private-password");
        createDataAccess("default", "identity", identitySpec(false));
        try (var core = new PactCore(List.of(registry, search));
             var provider = new KubernetesStateProvider(kubernetesClient)) {
            provider.start(new ArtifactKeeperControllerProcess.CoreReconciler(core));
            awaitDataAccess("default", "identity", resource -> statusPhase(resource).equals("Ready"));
            kubernetesClient.secrets().inNamespace("default").withName("app-credentials").delete();
            createDataAccess("default", "independent", registrySpec("alice", "write"));
            var ready = awaitDataAccess("default", "independent", resource -> statusPhase(resource).equals("Ready"));
            assertNull(status(ready).get("lastError"));
            assertEquals(new DataAccessCompiler().compile(List.of(registrySpec("alice", "write"))), registryStates.getLast());
            var failed = awaitDataAccess("default", "identity", resource -> statusPhase(resource).equals("Error"));
            assertEquals(identitySpec(false), status(failed).get("lastAppliedSpec"));
        }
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
        createDataAccess("denied", "identity", deniedSpec);
        var reconciler = new RecordingReconciler();
        try (var provider = new KubernetesStateProvider(kubernetesClient)) {
            provider.start(reconciler);
            var ready = awaitDataAccess("allowed", "identity", resource -> statusPhase(resource).equals("Ready"));
            var error = awaitDataAccess("denied", "identity", resource -> statusPhase(resource).equals("Error"));
            assertTrue(status(error).get("lastError").toString().contains("does not allow DataAccess references"));
            var identity = reconciler.appliedStates.getFirst().identities().iterator().next();
            assertEquals("remote-value", identity.password().reveal());
            assertEquals("credentials/app-credentials/password", identity.passwordSource());
            assertEquals(updated.getMetadata().getResourceVersion(), lastIdentitySecretVersion(ready));
            assertTrue(!status(ready).toString().contains("remote-value"));
            var restored = new RecordingReconciler();
            try (var restarted = new KubernetesStateProvider(kubernetesClient)) {
                restarted.start(restored);
                var previous = restored.restoredState.identities().iterator().next();
                assertEquals(identity, previous);
                assertNull(previous.password());
            }
        }
    }

    @Test
    void startupApplyFailureKeepsLastSuccessfulStatusAndRemovesLegacyFinalizer() throws Exception {
        var previous = registrySpec("alice", "read");
        var current = registrySpec("alice", "write");
        var resource = dataAccess("default", "startup-failure", current);
        resource.getMetadata().setFinalizers(List.of("com.example.ru/data-access", "other.example/cleanup"));
        resource.setAdditionalProperty("status", Map.of(
                "phase", "Applying", "observedGeneration", 1, "lastAppliedSpec", previous));
        kubernetesClient.genericKubernetesResources(DATA_ACCESS)
                .inNamespace("default").resource(resource).create();
        var reconciler = new RecordingReconciler();
        reconciler.failure = new StateReconciliationException("Backend unavailable",
                new BackendOperationException("Synthetic startup failure"));
        try (var provider = new KubernetesStateProvider(kubernetesClient)) {
            assertThrows(StateProviderException.class, () -> provider.start(reconciler));
            var retained = kubernetesClient.genericKubernetesResources(DATA_ACCESS)
                    .inNamespace("default").withName("startup-failure").get();
            assertEquals(previous, status(retained).get("lastAppliedSpec"));
            assertEquals(List.of("other.example/cleanup"), retained.getMetadata().getFinalizers());
        }
    }

    @Test
    void restoresLastAppliedSnapshotBeforeInformerEvents()
            throws Exception
    {
        var reconciler = new RecordingReconciler();
        var provider = new KubernetesStateProvider(kubernetesClient);
        Map<String, ?> spec = registrySpec("alice", "read");
        GenericKubernetesResource resource = dataAccess(
                "default",
                "restored",
                spec
        );
        resource.setAdditionalProperty(
                "status",
                Map.of(
                        "phase", "Ready",
                        "observedGeneration", 1,
                        "lastAppliedSpec", spec
                )
        );
        kubernetesClient.genericKubernetesResources(DATA_ACCESS)
                .inNamespace("default")
                .resource(resource)
                .create();

        provider.start(reconciler);
        awaitDataAccess("default", "restored", candidate ->
                !hasFinalizer(candidate)
                        && statusPhase(candidate).equals("Ready"));

        awaitAppliedStateCount(reconciler, 1);
        assertEquals(
                new DataAccessCompiler().compile(List.of(spec)),
                reconciler.restoredState
        );
        assertTrue(reconciler.appliedStates.stream()
                .allMatch(reconciler.restoredState::equals));
        provider.close();
    }

    @Test
    void resolvesSharedIdentityPasswordAndRestoresEachBackendVersion()
            throws Exception
    {
        var reconciler = new RecordingReconciler();
        var provider = new KubernetesStateProvider(kubernetesClient);
        Map<String, ?> spec = Map.of("resources", List.of(), "identities", List.of(Map.of(
                "backends", List.of("postgres", "search"), "name", "app",
                "passwordSecretRef", Map.of("name", "app-credentials", "key", "password"))));
        String secretVersion = createSecret(
                "default",
                "app-credentials",
                "password",
                "s3cret"
        );

        provider.start(reconciler);
        createDataAccess("default", "identity", spec);
        GenericKubernetesResource applied = awaitDataAccess(
                "default",
                "identity",
                resource -> statusPhase(resource).equals("Ready")
        );

        Identity identity = reconciler.appliedStates.getFirst()
                .identities()
                .iterator()
                .next();
        assertEquals("s3cret", identity.password().reveal());
        assertEquals(secretVersion, identity.passwordVersion());
        assertEquals(
                "default/app-credentials/password",
                identity.passwordSource()
        );
        assertEquals(Set.of("postgres", "search"), reconciler.appliedStates.getFirst().identities()
                .stream().map(Identity::backendId).collect(java.util.stream.Collectors.toSet()));
        for (var resolved : reconciler.appliedStates.getFirst().identities()) {
            assertTrue(resolved.ensure());
            assertEquals("s3cret", resolved.password().reveal());
            assertEquals(secretVersion, resolved.passwordVersion());
        }
        assertEquals(spec, status(applied).get("lastAppliedSpec"));
        assertTrue(!status(applied).toString().contains("s3cret"));

        var restoreReconciler = new RecordingReconciler();
        var restarted = new KubernetesStateProvider(kubernetesClient);
        restarted.start(restoreReconciler);

        Identity restored = restoreReconciler.restoredState
                .identities()
                .iterator()
                .next();
        assertEquals(secretVersion, restored.passwordVersion());
        assertEquals(null, restored.password());
        assertEquals(2, restoreReconciler.restoredState.identities().size());
        for (var restoredIdentity : restoreReconciler.restoredState.identities()) {
            assertEquals(secretVersion, restoredIdentity.passwordVersion());
            assertEquals(null, restoredIdentity.password());
        }
        assertTrue(!restoreReconciler.restoredState.toString().contains("s3cret"));
        restarted.close();
        provider.close();
    }

    @Test
    void removingBackendFromIdentityListKeepsOtherBackendIdentity() throws Exception {
        var reconciler = new RecordingReconciler();
        var provider = new KubernetesStateProvider(kubernetesClient);
        try {
            provider.start(reconciler);
            createDataAccess("default", "identity-list", Map.of("resources", List.of(),
                    "identities", List.of(Map.of("backends", List.of("postgres", "search"), "name", "app"))));
            awaitAppliedStateCount(reconciler, 1);
            assertEquals(2, reconciler.appliedStates.getLast().identities().size());
            awaitDataAccess("default", "identity-list", resource -> "Ready".equals(statusPhase(resource)));

            kubernetesClient.genericKubernetesResources(DATA_ACCESS)
                    .inNamespace("default").withName("identity-list").edit(resource -> {
                        Long generation = resource.getMetadata().getGeneration();
                        resource.getMetadata().setGeneration(generation == null ? 1L : generation + 1L);
                        resource.setAdditionalProperty("spec", Map.of("resources", List.of(),
                                "identities", List.of(Map.of("backends", List.of("search"), "name", "app"))));
                        return resource;
                    });
            awaitAppliedStateCount(reconciler, 2);
            assertEquals(java.util.Set.of("search"), reconciler.appliedStates.getLast().identities()
                    .stream().map(Identity::backendId).collect(java.util.stream.Collectors.toSet()));
        } finally {
            provider.close();
        }
    }

    @Test
    void secretChangesTriggerReconciliationDuringInformerResync()
            throws Exception
    {
        var reconciler = new RecordingReconciler();
        var provider = new KubernetesStateProvider(
                kubernetesClient,
                new KubernetesConfig(
                        "com.example.ru",
                        "v1",
                        "dataaccesses",
                        100L,
                        10L,
                        List.of(10L)
                )
        );
        createSecret("default", "app-credentials", "password", "first");
        provider.start(reconciler);
        createDataAccess("default", "identity", identitySpec(false));
        GenericKubernetesResource initial = awaitDataAccess(
                "default",
                "identity",
                resource -> statusPhase(resource).equals("Ready")
        );
        awaitAppliedStateCount(reconciler, 1);

        String rotatedVersion = replaceSecret(
                "default",
                "app-credentials",
                "password",
                "rotated"
        );

        GenericKubernetesResource applied = awaitDataAccess(
                "default",
                "identity",
                candidate -> statusPhase(candidate).equals("Ready")
                        && lastIdentitySecretVersion(candidate)
                        .equals(rotatedVersion)
        );
        awaitAppliedStateCount(reconciler, 2);
        Identity identity = reconciler.appliedStates.getLast()
                .identities()
                .iterator()
                .next();
        assertEquals("rotated", identity.password().reveal());
        assertEquals(rotatedVersion, identity.passwordVersion());
        assertEquals(
                initial.getMetadata().getGeneration(),
                applied.getMetadata().getGeneration()
        );
        assertTrue(!status(applied).toString().contains("rotated"));

        kubernetesClient.secrets()
                .inNamespace("default")
                .withName("app-credentials")
                .delete();
        GenericKubernetesResource secretMissing = awaitDataAccess(
                "default",
                "identity",
                candidate -> statusPhase(candidate).equals("Error")
        );
        assertTrue(status(secretMissing).get("lastError").toString()
                .contains("does not exist"));
        assertEquals(2, reconciler.appliedStates.size());

        String restoredVersion = createSecret(
                "default",
                "app-credentials",
                "password",
                "restored"
        );
        awaitDataAccess(
                "default",
                "identity",
                candidate -> statusPhase(candidate).equals("Ready")
                        && lastIdentitySecretVersion(candidate)
                        .equals(restoredVersion)
        );
        awaitAppliedStateCount(reconciler, 3);
        assertEquals(
                "restored",
                reconciler.appliedStates.getLast().identities()
                        .iterator()
                        .next()
                        .password()
                        .reveal()
        );
        provider.close();
    }

    @Test
    void missingPasswordSecretMarksDataAccessErrorWithoutApplying()
            throws Exception
    {
        var reconciler = new RecordingReconciler();
        var provider = new KubernetesStateProvider(kubernetesClient);
        provider.start(reconciler);
        createDataAccess(
                "default",
                "missing-identity-secret",
                Map.of(
                        "resources", List.of(),
                        "identities", List.of(Map.of(
                                "backend", "postgres",
                                "name", "app",
                                "passwordSecretRef", Map.of(
                                        "name", "missing",
                                        "key", "password"
                                )
                        ))
                )
        );

        GenericKubernetesResource failed = awaitDataAccess(
                "default",
                "missing-identity-secret",
                resource -> statusPhase(resource).equals("Error")
        );
        assertTrue(status(failed).get("lastError").toString()
                .contains("does not exist"));
        assertTrue(reconciler.appliedStates.isEmpty());
        assertTrue(!status(failed).toString().contains("password"));
        provider.close();
    }

    @Test
    void rejectsIdentityDeclaredByMultipleDataAccessResources()
    {
        Map<String, ?> spec = Map.of(
                "resources", List.of(),
                "identities", List.of(Map.of(
                        "backend", "postgres",
                        "name", "app"
                ))
        );
        createDataAccess("default", "identity-a", spec);
        createDataAccess("default", "identity-b", spec);
        KubernetesStateProvider provider =
                new KubernetesStateProvider(kubernetesClient);

        assertThrows(StateProviderException.class, provider::load);
    }

    private Map<String, ?> identitySpec(boolean ensure)
    {
        return Map.of(
                "resources", List.of(),
                "identities", List.of(Map.of(
                        "backend", "postgres",
                        "name", "app",
                        "ensure", ensure,
                        "passwordSecretRef", Map.of(
                                "name", "app-credentials",
                                "key", "password"
                        )
                ))
        );
    }

    @Test
    void validationFailureSetsErrorWithoutApplying()
            throws Exception
    {
        var reconciler = new RecordingReconciler();
        var provider = new KubernetesStateProvider(kubernetesClient);
        Map<String, ?> invalidSpec = Map.of(
                "resources",
                List.of(
                        Map.of(
                                "registry",
                                Map.of("name", "repository-a"),
                                "access",
                                List.of(
                                        Map.of(
                                                "users",
                                                List.of("alice"),
                                                "denyPermissions",
                                                Map.of("delete", true)
                                        )
                                )
                        )
                )
        );

        provider.start(reconciler);
        createDataAccess("default", "invalid-registry", invalidSpec);

        GenericKubernetesResource resource =
                awaitDataAccess("default", "invalid-registry", candidate ->
                        !hasFinalizer(candidate)
                                && statusPhase(candidate).equals("Error"));

        assertTrue(reconciler.appliedStates.isEmpty());
        assertEquals(
                1L,
                statusNumber(resource, "observedGeneration")
        );
        assertTrue(
                !status(resource).containsKey("lastAppliedSpec")
        );
        provider.close();
    }

    @Test
    void preservesNestedBackendFailureDetailsInStatus()
            throws Exception
    {
        var reconciler = new RecordingReconciler();
        reconciler.failure = new StateReconciliationException(
                "reconciliation failed",
                new BackendOperationException("backend rejected policy")
        );
        var provider = new KubernetesStateProvider(kubernetesClient);
        provider.start(reconciler);
        createDataAccess(
                "default",
                "backend-failure",
                registrySpec("alice", "read")
        );

        GenericKubernetesResource failed = awaitDataAccess(
                "default",
                "backend-failure",
                resource -> statusPhase(resource).equals("Error")
        );
        String lastError = status(failed).get("lastError").toString();
        assertTrue(lastError.contains("StateReconciliationException"));
        assertTrue(lastError.contains("reconciliation failed"));
        assertTrue(lastError.contains("BackendOperationException"));
        assertTrue(lastError.contains("backend rejected policy"));
        assertTrue(reconciler.appliedStates.isEmpty());
        provider.close();
    }

    @Test
    void cleansUpOnDeleteEvent()
            throws Exception
    {
        var reconciler = new RecordingReconciler();
        var provider = new KubernetesStateProvider(kubernetesClient);
        provider.start(reconciler);
        createDataAccess(
                "default",
                "deleting",
                registrySpec("alice", "read")
        );
        awaitDataAccess("default", "deleting", candidate ->
                !hasFinalizer(candidate)
                        && statusPhase(candidate).equals("Ready"));

        kubernetesClient.genericKubernetesResources(DATA_ACCESS)
                .inNamespace("default")
                .withName("deleting")
                .delete();

        awaitAppliedStateCount(reconciler, 2);
        assertEquals(
                PactState.empty(),
                reconciler.appliedStates.getLast()
        );
        provider.close();
        assertEquals(2, reconciler.appliedStates.size());
    }

    @Test
    void reconcilesStartupAndDeleteWithSharedAccessWithoutFinalizers() throws Exception
    {
        var spec = registrySpec("alice", "read");
        createDataAccess("default", "first", spec);
        var reconciler = new RecordingReconciler();
        try (var provider = new KubernetesStateProvider(kubernetesClient)) {
            provider.start(reconciler);
            var first = awaitDataAccess("default", "first",
                    resource -> statusPhase(resource).equals("Ready"));
            assertTrue(!hasFinalizer(first));
            createDataAccess("default", "second", spec);
            var second = awaitDataAccess("default", "second",
                    resource -> statusPhase(resource).equals("Ready"));
            assertTrue(!hasFinalizer(second));

            int beforeDelete = reconciler.appliedStates.size();
            kubernetesClient.genericKubernetesResources(DATA_ACCESS)
                    .inNamespace("default").withName("first").delete();
            awaitAppliedStateCount(reconciler, beforeDelete + 1);
            assertEquals(new DataAccessCompiler().compile(List.of(spec)),
                    reconciler.appliedStates.getLast());

            beforeDelete = reconciler.appliedStates.size();
            kubernetesClient.genericKubernetesResources(DATA_ACCESS)
                    .inNamespace("default").withName("second").delete();
            awaitAppliedStateCount(reconciler, beforeDelete + 1);
            assertEquals(PactState.empty(), reconciler.appliedStates.getLast());
        }
    }

    @Test
    void removesLegacyFinalizerBeforeFailedStartupCleanup() throws Exception
    {
        var spec = registrySpec("alice", "read");
        var resource = dataAccess("default", "stuck", spec);
        resource.getMetadata().setFinalizers(List.of(
                "com.example.ru/data-access", "other.example/cleanup"));
        resource.setAdditionalProperty("status", Map.of("lastAppliedSpec", spec));
        kubernetesClient.genericKubernetesResources(DATA_ACCESS)
                .inNamespace("default").resource(resource).create();
        kubernetesClient.genericKubernetesResources(DATA_ACCESS)
                .inNamespace("default").withName("stuck").patch(
                        PatchContext.of(PatchType.JSON), """
                        [{"op":"add","path":"/metadata/deletionTimestamp","value":"2026-11-05T00:00:00Z"}]
                        """);
        var reconciler = new RecordingReconciler();
        reconciler.failure = new StateReconciliationException("Backend unavailable",
                new BackendOperationException("Synthetic cleanup failure"));
        try (var provider = new KubernetesStateProvider(kubernetesClient)) {
            assertThrows(StateProviderException.class, () -> provider.start(reconciler));
            var retained = kubernetesClient.genericKubernetesResources(DATA_ACCESS)
                    .inNamespace("default").withName("stuck").get();
            assertEquals(List.of("other.example/cleanup"), retained.getMetadata().getFinalizers());
            assertEquals("2026-11-05T00:00:00Z", retained.getMetadata().getDeletionTimestamp());
            assertEquals(spec, status(retained).get("lastAppliedSpec"));
            assertEquals(new DataAccessCompiler().compile(List.of(spec)), reconciler.restoredState);
        }
    }

    @Test
    void removesLegacyFinalizerOnAddAndBeforeFailedDeleteCleanup() throws Exception
    {
        var reconciler = new RecordingReconciler();
        try (var provider = new KubernetesStateProvider(kubernetesClient)) {
            provider.start(reconciler);
            var resource = dataAccess("default", "existing-marker", registrySpec("alice", "read"));
            resource.getMetadata().setFinalizers(List.of(
                    "com.example.ru/data-access", "other.example/cleanup"));
            kubernetesClient.genericKubernetesResources(DATA_ACCESS)
                    .inNamespace("default").resource(resource).create();
            var ready = awaitDataAccess("default", "existing-marker",
                    candidate -> statusPhase(candidate).equals("Ready") && !hasFinalizer(candidate));
            assertEquals(List.of("other.example/cleanup"), ready.getMetadata().getFinalizers());

            reconciler.failure = new StateReconciliationException("Backend unavailable",
                    new BackendOperationException("Synthetic cleanup failure"));
            // Simulate the API server's deletion update. Fabric8's object
            // patch omits deletionTimestamp because it is a read-only field.
            kubernetesClient.genericKubernetesResources(DATA_ACCESS)
                    .inNamespace("default").withName("existing-marker").patch(
                            PatchContext.of(PatchType.JSON), """
                            [
                              {"op":"add","path":"/metadata/deletionTimestamp","value":"2026-11-05T00:00:00Z"},
                              {"op":"replace","path":"/metadata/finalizers","value":["com.example.ru/data-access","other.example/cleanup"]}
                            ]
                            """);
            var failed = awaitDataAccess("default", "existing-marker",
                    candidate -> statusPhase(candidate).equals("Error") && !hasFinalizer(candidate));
            assertEquals(List.of("other.example/cleanup"), failed.getMetadata().getFinalizers());
            assertEquals(registrySpec("alice", "read"), status(failed).get("lastAppliedSpec"));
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

    @Test
    void preservesIdentityCredentialsWhenAnotherDataAccessIsApplied()
            throws Exception
    {
        var reconciler = new RecordingReconciler();
        var provider = new KubernetesStateProvider(kubernetesClient);

        createSecret(
                "default",
                "app-credentials",
                "password",
                "s3cret"
        );

        provider.start(reconciler);

        createDataAccess(
                "default",
                "identity",
                identitySpec(false)
        );

        awaitDataAccess(
                "default",
                "identity",
                resource -> statusPhase(resource).equals("Ready")
        );
        awaitAppliedStateCount(reconciler, 1);

        Identity initialIdentity = reconciler.appliedStates.getLast()
                .identities()
                .iterator()
                .next();

        assertEquals("s3cret", initialIdentity.password().reveal());

        createDataAccess(
                "default",
                "registry",
                registrySpec("alice", "read")
        );

        awaitDataAccess(
                "default",
                "registry",
                resource -> statusPhase(resource).equals("Ready")
        );
        awaitAppliedStateCount(reconciler, 2);

        PactState updatedState = reconciler.appliedStates.getLast();

        assertEquals(1, updatedState.identities().size());

        Identity updatedIdentity = updatedState.identities()
                .iterator()
                .next();

        assertEquals("app", updatedIdentity.principal());
        assertEquals("s3cret", updatedIdentity.password().reveal());

        assertEquals(1, updatedState.accesses().size());

        provider.close();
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

    private GenericKubernetesResource awaitDataAccess(
            String namespace,
            String name,
            java.util.function.Predicate<GenericKubernetesResource> condition)
            throws InterruptedException
    {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            GenericKubernetesResource resource =
                    kubernetesClient.genericKubernetesResources(DATA_ACCESS)
                            .inNamespace(namespace)
                            .withName(name)
                            .get();
            if (resource != null && condition.test(resource)) {
                return resource;
            }
            Thread.sleep(25L);
        }
        throw new AssertionError(
                "DataAccess did not reach the expected state: "
                        + namespace + "/" + name
        );
    }

    private void awaitAppliedStateCount(
            RecordingReconciler reconciler,
            int expectedMinimum)
            throws InterruptedException
    {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadline) {
            if (reconciler.appliedStates.size() >= expectedMinimum) {
                return;
            }
            Thread.sleep(25L);
        }
        throw new AssertionError(
                "Expected at least "
                        + expectedMinimum
                        + " reconciliation event(s)"
        );
    }

    private boolean hasFinalizer(GenericKubernetesResource resource)
    {
        return resource.getMetadata().getFinalizers() != null
                && resource.getMetadata().getFinalizers()
                .contains("com.example.ru/data-access");
    }

    private String statusPhase(GenericKubernetesResource resource)
    {
        Object phase = status(resource).get("phase");
        return phase instanceof String string ? string : "";
    }

    private Map<?, ?> status(GenericKubernetesResource resource)
    {
        Object value = resource.getAdditionalProperties().get("status");
        return value instanceof Map<?, ?> map ? map : Map.of();
    }

    private long statusNumber(
            GenericKubernetesResource resource,
            String field)
    {
        Object value = status(resource).get(field);
        return value instanceof Number number ? number.longValue() : -1L;
    }

    private String lastIdentitySecretVersion(
            GenericKubernetesResource resource)
    {
        Object value = status(resource).get("lastAppliedIdentityVersions");
        if (!(value instanceof List<?> versions) || versions.isEmpty()
                || !(versions.getLast() instanceof Map<?, ?> version)) {
            return "";
        }
        Object resourceVersion = version.get("resourceVersion");
        return resourceVersion instanceof String string ? string : "";
    }

    private static final class RecordingReconciler
            implements StateReconciler
    {
        private volatile PactState restoredState;
        private volatile StateReconciliationException failure;
        private final List<PactState> appliedStates =
                new CopyOnWriteArrayList<>();

        @Override
        public void restoreAppliedState(PactState state)
        {
            restoredState = state;
        }

        @Override
        public void apply(PactState desiredState)
                throws StateReconciliationException
        {
            if (failure != null) {
                throw failure;
            }
            appliedStates.add(desiredState);
        }
    }

    private static final class RegistryClient implements ArtifactKeeperClient {
        private final List<ArtifactKeeperApiPermission> permissions = new CopyOnWriteArrayList<>();

        @Override public List<ArtifactKeeperApiUser> getUsers() {
            return List.of(new ArtifactKeeperApiUser("alice-id", "alice"), new ArtifactKeeperApiUser("bob-id", "bob"));
        }

        @Override public List<ArtifactKeeperApiRepository> getRepositories() {
            return List.of(new ArtifactKeeperApiRepository("repo-id", "repository-a"));
        }

        @Override public List<ArtifactKeeperApiPermission> getPermissions() {
            return List.copyOf(permissions);
        }

        @Override public ArtifactKeeperApiPermission createPermission(String principalType, String principalId,
                String targetType, String targetId, Set<String> actions) {
            var permission = new ArtifactKeeperApiPermission(principalId, principalType, principalId, targetType, targetId, actions);
            permissions.add(permission);
            return permission;
        }

        @Override public void deletePermission(String permissionId) {
            permissions.removeIf(permission -> permission.id().equals(permissionId));
        }

        @Override public ArtifactKeeperApiUser createServiceAccount(String name) {
            throw new AssertionError("Unexpected account creation for " + name);
        }
    }

}
