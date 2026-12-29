package io.github.pactproject.artifactkeeper;

import io.github.pactproject.core.UnitSession;

import io.github.pactproject.api.PactState;
import io.github.pactproject.api.Resource;
import io.github.pactproject.api.Access;
import io.github.pactproject.artifactkeeper.api.ArtifactKeeperApiPermission;
import io.github.pactproject.artifactkeeper.api.ArtifactKeeperApiRepository;
import io.github.pactproject.artifactkeeper.api.ArtifactKeeperApiUser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.github.pactproject.api.value.Value;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ArtifactKeeperBackendTest {
    @Test
    void ensuresOneAccountForMultiplePermissionsWithoutKeepingWorkingStateOnBackend() throws Exception {
        var another = new ArtifactKeeperApiRepository("repo-b", "other-repository");
        var client = client(List.of(), List.of(REPOSITORY, another), List.of());
        var backend = new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));
        var desired = state(access("svc-build", REPOSITORY.name(), Set.of("read")),
                access("svc-build", another.name(), Set.of("read")));
        backend.apply(desired);
        assertEquals(1, client.createServiceAccountCalls());
        assertEquals(2, client.getPermissions().size());
        backend.apply(PactState.empty());
        assertTrue(client.getPermissions().isEmpty());
        backend.apply(desired);
        assertEquals(1, client.createServiceAccountCalls(), "Each call reloads actual users rather than retaining an old snapshot");
    }

    @Test
    void previewDoesNotEnsureAccountsAndApplyRechecksChangedReferences() throws Exception {
        var client = new FakeArtifactKeeperClient(List.of(ALICE), List.of(REPOSITORY), List.of());
        var backend = new UnitSession(new ArtifactKeeperUnits("registry", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));
        var desired = new PactState(Set.of(new Access("svc-build",
                new Resource("registry", Map.of("repository", REPOSITORY.name())),
                Map.of("actions", Value.set(Set.of(Value.string("read")))))));
        backend.preview(desired);
        assertEquals(0, client.createServiceAccountCalls());
        assertEquals(0, client.createPermissionCalls());
        backend.apply(desired);
        assertEquals(1, client.createServiceAccountCalls());
        assertEquals(1, client.createPermissionCalls());

        var namedGroup = new PactState(Set.of(new Access("developers",
                new Resource("registry", Map.of("repository", REPOSITORY.name())),
                Map.of("actions", Value.set(Set.of(Value.string("read"))), "principal-type", Value.string("group")))));
        client.groups(List.of(new io.github.pactproject.artifactkeeper.api.ArtifactKeeperApiNamedObject(
                "11111111-1111-1111-1111-111111111111", "developers", "developers")));
        backend.preview(namedGroup);
        client.groups(List.of());
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(namedGroup));
        assertEquals(0, client.deletePermissionCalls());
    }

    @Test
    void rejectsExplicitIdentitiesAsNotImplementedBeforeReadingState() {
        var client = new FakeArtifactKeeperClient(List.of(), List.of(), List.of());
        var backend = new UnitSession(new ArtifactKeeperUnits("registry", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));
        var desired = new PactState(Set.of(), Set.of(new io.github.pactproject.api.Identity(
                "registry", "app", true, null, null, null)));
        assertThrows(io.github.pactproject.spi.BackendException.class,
                () -> backend.apply(desired));
        assertEquals(0, client.createServiceAccountCalls());
    }

    private static final ArtifactKeeperApiUser ALICE =
            new ArtifactKeeperApiUser("user-1", "alice");

    private static final ArtifactKeeperApiUser BOB =
            new ArtifactKeeperApiUser("user-2", "bob");

    private static final ArtifactKeeperApiRepository REPOSITORY =
            new ArtifactKeeperApiRepository("repo-1", "repository-a");

    @Test
    void doesNothingWhenStateAlreadyMatches()
            throws Exception {

        ArtifactKeeperApiPermission permission =
                permission(
                        "permission-1",
                        "user-1",
                        "repo-1",
                        Set.of("read")
                );

        FakeArtifactKeeperClient client =
                client(
                        List.of(ALICE),
                        List.of(REPOSITORY),
                        List.of(permission)
                );

        UnitSession backend =
                new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));

        backend.apply(
                state(
                        access(
                                "alice",
                                "repository-a",
                                Set.of("read")
                        )
                )
        );

        assertEquals(0, client.deletePermissionCalls());
        assertEquals(0, client.createPermissionCalls());
        assertEquals(0, client.createServiceAccountCalls());

        assertEquals(
                List.of(permission),
                client.getPermissions()
        );
    }

    @Test
    void createsMissingPermission()
            throws Exception {

        FakeArtifactKeeperClient client =
                client(
                        List.of(ALICE),
                        List.of(REPOSITORY),
                        List.of()
                );

        UnitSession backend =
                new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));

        backend.apply(
                state(
                        access(
                                "alice",
                                "repository-a",
                                Set.of("read")
                        )
                )
        );

        assertEquals(0, client.deletePermissionCalls());
        assertEquals(1, client.createPermissionCalls());

        assertEquals(1, client.getPermissions().size());

        ArtifactKeeperApiPermission permission =
                client.getPermissions().get(0);

        assertEquals("user", permission.principalType());
        assertEquals("user-1", permission.principalId());
        assertEquals("repository", permission.targetType());
        assertEquals("repo-1", permission.targetId());
        assertEquals(Set.of("read"), permission.actions());
    }

    @Test
    void deletesExtraPermission()
            throws Exception {

        ArtifactKeeperApiPermission permission =
                permission(
                        "permission-1",
                        "user-1",
                        "repo-1",
                        Set.of("read")
                );

        FakeArtifactKeeperClient client =
                client(
                        List.of(ALICE),
                        List.of(REPOSITORY),
                        List.of(permission)
                );

        UnitSession backend =
                new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));

        backend.apply(state(access("alice", "absent-*", Set.of("read"))));

        assertEquals(1, client.deletePermissionCalls());
        assertEquals(0, client.createPermissionCalls());

        assertTrue(client.getPermissions().isEmpty());
    }

    @Test
    void replacesPermissionWhenActionsChange()
            throws Exception {

        ArtifactKeeperApiPermission permission =
                permission(
                        "permission-1",
                        "user-1",
                        "repo-1",
                        Set.of("read")
                );

        FakeArtifactKeeperClient client =
                client(
                        List.of(ALICE),
                        List.of(REPOSITORY),
                        List.of(permission)
                );

        UnitSession backend =
                new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));

        backend.apply(
                state(
                        access(
                                "alice",
                                "repository-a",
                                Set.of("read", "write")
                        )
                )
        );

        assertEquals(1, client.deletePermissionCalls());
        assertEquals(1, client.createPermissionCalls());

        assertEquals(1, client.getPermissions().size());

        ArtifactKeeperApiPermission result =
                client.getPermissions().get(0);

        assertEquals(
                Set.of("read", "write"),
                result.actions()
        );
    }

    @Test
    void throwsValidationExceptionForMissingUser()
            throws Exception {

        FakeArtifactKeeperClient client =
                client(
                        List.of(),
                        List.of(REPOSITORY),
                        List.of()
                );

        UnitSession backend =
                new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));

        var exception =
                assertThrows(
                        io.github.pactproject.spi.BackendException.class,
                        () -> backend.apply(
                                state(
                                        access(
                                                "alice",
                                                "repository-a",
                                                Set.of("read")
                                        )
                                )
                        )
                );

        assertTrue(!exception.getMessage().isBlank());

        assertEquals(0, client.deletePermissionCalls());
        assertEquals(0, client.createPermissionCalls());
        assertEquals(0, client.createServiceAccountCalls());
    }

    @Test
    void createsServiceAccountForMissingSvcUser()
            throws Exception {

        FakeArtifactKeeperClient client =
                client(
                        List.of(),
                        List.of(REPOSITORY),
                        List.of()
                );

        UnitSession backend =
                new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));

        backend.apply(
                state(
                        access(
                                "svc-build",
                                "repository-a",
                                Set.of("read")
                        )
                )
        );

        assertEquals(1, client.createServiceAccountCalls());
        assertEquals(1, client.createPermissionCalls());

        assertEquals(1, client.getUsers().size());
        assertEquals("svc-build", client.getUsers().get(0).username());

        assertEquals(1, client.getPermissions().size());

        ArtifactKeeperApiPermission permission =
                client.getPermissions().get(0);

        assertEquals(
                client.getUsers().get(0).id(),
                permission.principalId()
        );
        assertEquals("service_account", permission.principalType());
    }

    @Test
    void throwsValidationExceptionForMissingExplicitRepositoryId()
            throws Exception {

        FakeArtifactKeeperClient client =
                client(
                        List.of(ALICE),
                        List.of(),
                        List.of()
                );

        UnitSession backend =
                new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));

        var exception =
                assertThrows(
                        io.github.pactproject.spi.BackendException.class,
                        () -> backend.apply(
                                state(
                                        access(
                                                "alice",
                                                new Resource("ak", Map.of("type", "repository",
                                                        "id", "44444444-4444-4444-4444-444444444444")),
                                                Set.of("read")
                                        )
                                )
                        )
                );

        assertTrue(!exception.getMessage().isBlank());

        assertEquals(0, client.deletePermissionCalls());
        assertEquals(0, client.createPermissionCalls());
    }

    @Test
    void throwsBackendOperationExceptionWhenDeletingPermissionFails()
            throws Exception {

        ArtifactKeeperApiPermission permission =
                permission(
                        "permission-1",
                        "user-1",
                        "repo-1",
                        Set.of("read")
                );

        FakeArtifactKeeperClient client =
                client(
                        List.of(ALICE),
                        List.of(REPOSITORY),
                        List.of(permission)
                );

        client.failOnDeletePermission("permission-1");

        UnitSession backend =
                new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));

        var exception =
                assertThrows(
                        io.github.pactproject.spi.BackendException.class,
                        () -> backend.apply(state(access("alice", "absent-*", Set.of("read"))))
                );

        assertTrue(!exception.getMessage().isBlank());

        assertEquals(1, client.deletePermissionCalls());
        assertEquals(0, client.createPermissionCalls());
    }

    @Test
    void throwsBackendOperationExceptionWhenCreatingPermissionFails()
            throws Exception {

        FakeArtifactKeeperClient client =
                client(
                        List.of(ALICE),
                        List.of(REPOSITORY),
                        List.of()
                );

        client.failOnCreatePermission();

        UnitSession backend =
                new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));

        var exception =
                assertThrows(
                        io.github.pactproject.spi.BackendException.class,
                        () -> backend.apply(
                                state(
                                        access(
                                                "alice",
                                                "repository-a",
                                                Set.of("read")
                                        )
                                )
                        )
                );

        assertTrue(!exception.getMessage().isBlank());

        assertEquals(1, client.createPermissionCalls());
        assertTrue(client.getPermissions().isEmpty());
    }

    @Test
    void throwsBackendOperationExceptionWhenCreatingServiceAccountFails()
            throws Exception {

        FakeArtifactKeeperClient client =
                client(
                        List.of(),
                        List.of(REPOSITORY),
                        List.of()
                );

        client.failOnCreateServiceAccount();

        UnitSession backend =
                new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));

        var exception =
                assertThrows(
                        io.github.pactproject.spi.BackendException.class,
                        () -> backend.apply(
                                state(
                                        access(
                                                "svc-build",
                                                "repository-a",
                                                Set.of("read")
                                        )
                                )
                        )
                );

        assertTrue(!exception.getMessage().isBlank());

        assertEquals(1, client.createServiceAccountCalls());
        assertEquals(0, client.createPermissionCalls());
    }

    @Test
    void createsServiceAccountsIdempotentlyWithCurrentWireType()
            throws Exception {
        var client = client(List.of(), List.of(REPOSITORY), List.of());
        var backend = new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));
        var desired = state(access("svc-build", "repository-a", Set.of("read")));

        backend.apply(desired);
        var created = client.getPermissions().getFirst();
        assertEquals("service_account",
                created.principalType());
        assertTrue(client.getUsers().getFirst().serviceAccount());

        backend.apply(desired);
        assertEquals(List.of(created), client.getPermissions());
        assertEquals(1, client.createServiceAccountCalls());
        assertEquals(1, client.createPermissionCalls());
        assertEquals(0, client.deletePermissionCalls());

        backend.apply(PactState.empty());
        assertTrue(client.getPermissions().isEmpty());
        assertEquals(1, client.getUsers().size());
    }

    @Test
    void currentProfilePreservesLegacyGrantsAndRevokesEveryPhysicalRow() throws Exception {
        var account = new ArtifactKeeperApiUser("sa-1", "svc-build", true);
        var legacy = permission("legacy", account.id(), REPOSITORY.id(), Set.of("read"));
        var current = new ArtifactKeeperApiPermission(
                "current", "service_account", account.id(), "repository", REPOSITORY.id(), Set.of("read"));
        var client = client(List.of(account), List.of(REPOSITORY), List.of(legacy, current));
        var backend = new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));

        backend.apply(state(access(account.username(), REPOSITORY.name(), Set.of("read"))));
        assertEquals(List.of(legacy, current), client.getPermissions());
        assertEquals(0, client.createPermissionCalls());
        assertEquals(0, client.deletePermissionCalls());

        backend.apply(PactState.empty());
        assertTrue(client.getPermissions().isEmpty());
        assertEquals(2, client.deletePermissionCalls());
    }

    @Test
    void resolvesExistingPrincipalTypesFromMetadataInsteadOfName() throws Exception {
        var human = new ArtifactKeeperApiUser("human", "svc-human", false);
        var account = new ArtifactKeeperApiUser("machine", "imported-bot", true);
        var client = client(List.of(human, account), List.of(REPOSITORY), List.of());
        var backend = new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));

        backend.apply(state(
                access(human.username(), REPOSITORY.name(), Set.of("read")),
                access(account.username(), REPOSITORY.name(), Set.of("read"))
        ));
        assertTrue(client.getPermissions().stream().anyMatch(p ->
                p.principalId().equals(human.id()) && p.principalType().equals("user")));
        assertTrue(client.getPermissions().stream().anyMatch(p ->
                p.principalId().equals(account.id()) && p.principalType().equals("service_account")));
        assertEquals(0, client.createServiceAccountCalls());
    }

    @Test
    void retryRestoresServiceAccountGrantAfterPartialFailure()
            throws Exception {
        var client = client(List.of(), List.of(REPOSITORY), List.of());
        var backend = new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));
        var previous = state(access("svc-build", REPOSITORY.name(), Set.of("read")));
        backend.apply(previous);
        var accountId = client.getUsers().getFirst().id();
        var next =
                state(access("svc-build", REPOSITORY.name(), Set.of("write")));
        backend.preview(next);

        client.failNextCreatePermission();
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(next));
        assertTrue(client.getPermissions().isEmpty(), "old grant was deleted before create failed");
        backend.apply(previous);

        var restored = client.getPermissions().getFirst();
        assertEquals(accountId, restored.principalId());
        assertEquals("service_account",
                restored.principalType());
        assertEquals(Set.of("read"), restored.actions());
        assertEquals(1, client.createServiceAccountCalls());
        backend.apply(previous);
        assertEquals(List.of(restored), client.getPermissions());
    }

    @Test
    void validatesAllDesiredReferencesBeforeDeletingGrants() {
        var existing = permission("keep", ALICE.id(), REPOSITORY.id(), Set.of("read"));
        var client = client(List.of(ALICE), List.of(REPOSITORY), List.of(existing));
        var backend = new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));

        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(
                state(access("missing-human", REPOSITORY.name(), Set.of("read")))));
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(
                typedState("svc-build", "service_account", "repository",
                        "11111111-1111-1111-1111-111111111111", Set.of("read"), Map.of())));
        assertEquals(List.of(existing), client.getPermissions());
        assertEquals(0, client.deletePermissionCalls());
        assertEquals(0, client.createServiceAccountCalls());
    }

    @ParameterizedTest
    @ValueSource(strings = {"repository", "artifact", "project", "group", "system", "global", "future_scope"})
    void reconcilesEveryTargetTypeWithoutReinterpretingItsId(String targetType) throws Exception {
        String targetId = "11111111-1111-1111-1111-111111111111";
        var repository = new ArtifactKeeperApiRepository(targetId, "repository-a");
        var grant = new ArtifactKeeperApiPermission("existing", "user", ALICE.id(), targetType,
                targetId, Set.of("read"));
        var client = client(List.of(ALICE), List.of(repository), List.of(grant));
        var backend = new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));
        var desired = typedState("alice", "user", targetType, targetId, Set.of("read"), Map.of());

        backend.apply(desired);
        assertEquals(List.of(grant), client.getPermissions());
        assertEquals(0, client.deletePermissionCalls());

        backend.apply(typedState("alice", "user", targetType, targetId, Set.of("read", "write"), Map.of()));
        assertEquals(targetType, client.getPermissions().getFirst().targetType());
        assertEquals(targetId, client.getPermissions().getFirst().targetId());
        backend.apply(PactState.empty());
        assertTrue(client.getPermissions().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"group", "anonymous"})
    void reconcilesNonUserPrincipals(String type) throws Exception {
        String id = type.equals("anonymous") ? "00000000-0000-0000-0000-000000000000"
                : "22222222-2222-2222-2222-222222222222";
        String targetId = "11111111-1111-1111-1111-111111111111";
        var client = client(List.of(), List.of(new ArtifactKeeperApiRepository(targetId, "repository-a")), List.of());
        var backend = new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));
        var desired = typedState(id, type, "repository", targetId, Set.of("read"), Map.of());
        backend.apply(desired);
        var grant = client.getPermissions().getFirst();
        assertEquals(type, grant.principalType());
        assertEquals(id, grant.principalId());
        backend.apply(desired);
        assertEquals(List.of(grant), client.getPermissions());
        backend.apply(PactState.empty());
        assertTrue(client.getPermissions().isEmpty());
    }

    @Test
    void conditionalPermissionIsDistinctFromUnconditionalGrant() throws Exception {
        String targetId = "11111111-1111-1111-1111-111111111111";
        var conditions = Map.of("allowed_cidrs", Value.set(Set.of(Value.string("10.0.0.0/8"))));
        var grant = new ArtifactKeeperApiPermission("old", "user", ALICE.id(), "artifact", targetId,
                Set.of("read"), Map.copyOf(conditions));
        var client = client(List.of(ALICE), List.of(), List.of(grant));
        var backend = new UnitSession(new ArtifactKeeperUnits("ak", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));
        var previous = typedState("alice", "user", "artifact", targetId, Set.of("read"), Map.copyOf(conditions));
        backend.apply(previous);
        assertEquals(0, client.deletePermissionCalls());
        var next = typedState("alice", "user", "artifact", targetId, Set.of("read"), Map.of());
        client.failNextCreatePermission();
        assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(next));
        backend.apply(previous);
        assertEquals(conditions, client.getPermissions().getFirst().conditions());
    }

    @Test
    void preservesNamedRepositoryAndMixedUsersForCustomBackendId() throws Exception {
        var client = client(List.of(ALICE), List.of(REPOSITORY), List.of());
        var backend = new UnitSession(new ArtifactKeeperUnits("company-registry", new ArtifactKeeperConfig(java.net.URI.create("https://registry.test"), "token", 100), client));
        var desired = new PactState(Set.of("alice", "svc-build").stream().map(principal -> new Access(
                principal, new Resource("company-registry", Map.of("name", REPOSITORY.name())),
                Map.of("permissions", Value.set(Set.of(Value.string("read"))))
        )).collect(java.util.stream.Collectors.toSet()));
        backend.apply(desired);
        assertEquals(1, client.createServiceAccountCalls());
        var grants = client.getPermissions();
        assertEquals(2, grants.size());
        assertTrue(grants.stream().allMatch(p -> p.targetType().equals("repository")
                && p.targetId().equals(REPOSITORY.id())));
        assertEquals("user", grants.stream().filter(p -> p.principalId().equals(ALICE.id()))
                .findFirst().orElseThrow().principalType());
        var account = client.getUsers().stream().filter(u -> u.username().equals("svc-build")).findFirst().orElseThrow();
        assertEquals("service_account", grants.stream()
                .filter(p -> p.principalId().equals(account.id())).findFirst().orElseThrow().principalType());
        backend.apply(desired);
        assertEquals(grants, client.getPermissions());
        assertEquals(1, client.createServiceAccountCalls());
        backend.apply(PactState.empty());
        assertTrue(client.getPermissions().isEmpty());
    }

    private static PactState typedState(String principal, String principalType, String type, String id,
                                        Set<String> actions, Map<String, Value> conditions) {
        var attributes = new java.util.HashMap<String, Value>(Map.of(
                "principal-type", Value.string(principalType),
                "actions", Value.set(actions.stream().map(Value::string).collect(java.util.stream.Collectors.toSet()))
        ));
        attributes.putAll(conditions);
        return state(new Access(principal, new Resource("ak", Map.of("type", type, "id", id)), attributes));
    }

    private static FakeArtifactKeeperClient client(
            List<ArtifactKeeperApiUser> users,
            List<ArtifactKeeperApiRepository> repositories,
            List<ArtifactKeeperApiPermission> permissions
    ) {
        return new FakeArtifactKeeperClient(
                users,
                repositories,
                permissions
        );
    }

    private static ArtifactKeeperApiPermission permission(
            String id,
            String userId,
            String repositoryId,
            Set<String> actions
    ) {
        return new ArtifactKeeperApiPermission(
                id,
                "user",
                userId,
                "repository",
                repositoryId,
                actions
        );
    }

    private static PactState state(
            Access... accesses
    ) {
        return new PactState(Set.of(accesses));
    }

    private static Access access(
            String principal,
            String repository,
            Set<String> actions
    ) {
        return new Access(
                principal,
                new Resource(
                        "ak",
                        Map.of("repository", repository)
                ),
                Map.of(
                        "actions",
                        new io.github.pactproject.api.value.SetValue(
                                actions.stream()
                                        .map(
                                                io.github.pactproject.api.value.StringValue::new
                                        )
                                        .collect(java.util.stream.Collectors.toSet())
                        )
                )
        );
    }

    private static Access access(String principal, Resource resource, Set<String> actions) {
        return new Access(principal, resource, Map.of("actions", Value.set(actions.stream()
                .map(Value::string).collect(java.util.stream.Collectors.toSet()))));
    }
}
