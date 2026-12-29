package io.github.pactproject.artifactkeeper;

import io.github.pactproject.artifactkeeper.api.ArtifactKeeperApiPermission;
import io.github.pactproject.artifactkeeper.api.ArtifactKeeperApiRepository;
import io.github.pactproject.artifactkeeper.api.ArtifactKeeperApiUser;
import io.github.pactproject.artifactkeeper.api.ArtifactKeeperApiNamedObject;
import io.github.pactproject.artifactkeeper.api.ArtifactKeeperClient;
import io.github.pactproject.artifactkeeper.client.ArtifactKeeperClientException;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.Map;
import io.github.pactproject.api.value.Value;

final class FakeArtifactKeeperClient implements ArtifactKeeperClient {
    @Override public String peerId() { return "test-peer"; }

    private final List<ArtifactKeeperApiUser> users;
    private final List<ArtifactKeeperApiRepository> repositories;
    private final List<ArtifactKeeperApiPermission> permissions;
    private List<ArtifactKeeperApiNamedObject> groups = List.of();
    private List<ArtifactKeeperApiNamedObject> projects = List.of();
    private final Map<ArtifactKey, String> artifacts = new java.util.HashMap<>();
    private int artifactReads;
    private int groupReads;
    private boolean failCatalogReads;
    private boolean failRepositoryReads;

    private int createPermissionCalls;
    private int deletePermissionCalls;
    private int createServiceAccountCalls;

    private String failOnCreatePermission;
    private String failOnDeletePermission;
    private String failOnCreateServiceAccount;
    private boolean failNextCreatePermission;
    boolean loseNextCreateResponse;
    boolean ignoreDeletes;
    ArtifactKeeperApiUser nextCreatedAccountResponse;
    int permissionReads;

    FakeArtifactKeeperClient(
            List<ArtifactKeeperApiUser> users,
            List<ArtifactKeeperApiRepository> repositories,
            List<ArtifactKeeperApiPermission> permissions
    ) {
        this.users = new ArrayList<>(users);
        this.repositories = new ArrayList<>(repositories);
        this.permissions = new ArrayList<>(permissions);
    }

    @Override
    public List<ArtifactKeeperApiUser> getUsers() {
        return List.copyOf(users);
    }

    @Override
    public List<ArtifactKeeperApiRepository> getRepositories() throws ArtifactKeeperClientException {
        if (failRepositoryReads) throw new ArtifactKeeperClientException("Repository catalog unavailable");
        return List.copyOf(repositories);
    }

    @Override
    public List<ArtifactKeeperApiPermission> getPermissions() {
        permissionReads++;
        return List.copyOf(permissions);
    }

    @Override
    public List<ArtifactKeeperApiNamedObject> getGroups() throws ArtifactKeeperClientException {
        groupReads++;
        if (failCatalogReads) throw new ArtifactKeeperClientException("Catalog unavailable");
        return groups;
    }

    @Override
    public List<ArtifactKeeperApiNamedObject> getProjects() throws ArtifactKeeperClientException {
        if (failCatalogReads) throw new ArtifactKeeperClientException("Catalog unavailable");
        return projects;
    }

    @Override
    public String getArtifactId(String repository, String path, String version) throws ArtifactKeeperClientException {
        artifactReads++;
        String id = artifacts.get(new ArtifactKey(repository, path, version));
        if (id == null || failCatalogReads) throw new ArtifactKeeperClientException("Artifact not found or unavailable");
        return id;
    }

    void groups(List<ArtifactKeeperApiNamedObject> values) { groups = List.copyOf(values); }
    void repositories(List<ArtifactKeeperApiRepository> values) {
        repositories.clear();
        repositories.addAll(values);
    }
    void failRepositoryReads() { failRepositoryReads = true; }
    void projects(List<ArtifactKeeperApiNamedObject> values) { projects = List.copyOf(values); }
    void artifact(String repository, String path, String version, String id) {
        artifacts.put(new ArtifactKey(repository, path, version), id);
    }
    int artifactReads() { return artifactReads; }
    int groupReads() { return groupReads; }
    void failCatalogReads() { failCatalogReads = true; }
    private record ArtifactKey(String repository, String path, String version) { }

    @Override
    public ArtifactKeeperApiPermission createPermission(
            String principalType,
            String principalId,
            String targetType,
            String targetId,
            Set<String> actions
    ) throws ArtifactKeeperClientException {
        return createPermission(principalType, principalId, targetType, targetId, actions, Map.of());
    }

    @Override
    public ArtifactKeeperApiPermission createPermission(
            String principalType, String principalId, String targetType, String targetId,
            Set<String> actions, Map<String, Value> conditions) throws ArtifactKeeperClientException {
        createPermissionCalls++;

        if (failNextCreatePermission) {
            failNextCreatePermission = false;
            throw new ArtifactKeeperClientException("Simulated one-time permission creation failure");
        }

        if (failOnCreatePermission != null) {
            throw new ArtifactKeeperClientException(
                    "Simulated permission creation failure: "
                            + failOnCreatePermission
            );
        }

        ArtifactKeeperApiPermission permission =
                new ArtifactKeeperApiPermission(
                        UUID.randomUUID().toString(),
                        principalType,
                        principalId,
                        targetType,
                        targetId,
                        Set.copyOf(actions), conditions
                );

        permissions.add(permission);
        if (loseNextCreateResponse) {
            loseNextCreateResponse = false;
            throw new ArtifactKeeperClientException("Lost response after create");
        }

        return permission;
    }

    @Override
    public void deletePermission(
            String id
    ) throws ArtifactKeeperClientException {
        deletePermissionCalls++;
        if (ignoreDeletes) return;

        if (id.equals(failOnDeletePermission)) {
            throw new ArtifactKeeperClientException(
                    "Simulated permission deletion failure: " + id
            );
        }

        permissions.removeIf(permission ->
                permission.id().equals(id)
        );
    }

    @Override
    public ArtifactKeeperApiUser createServiceAccount(
            String name
    ) throws ArtifactKeeperClientException {
        createServiceAccountCalls++;

        if (failOnCreateServiceAccount != null) {
            throw new ArtifactKeeperClientException(
                    "Simulated service account creation failure: "
                            + failOnCreateServiceAccount
            );
        }

        ArtifactKeeperApiUser user =
                new ArtifactKeeperApiUser(
                        UUID.randomUUID().toString(),
                        "svc-" + name,
                        true
                );

        users.add(user);

        return nextCreatedAccountResponse == null ? user : nextCreatedAccountResponse;
    }

    int createPermissionCalls() {
        return createPermissionCalls;
    }

    int deletePermissionCalls() {
        return deletePermissionCalls;
    }

    int createServiceAccountCalls() {
        return createServiceAccountCalls;
    }

    void failOnCreatePermission() {
        failOnCreatePermission = "createPermission";
    }

    void failNextCreatePermission() {
        failNextCreatePermission = true;
    }

    void failOnDeletePermission(String id) {
        failOnDeletePermission = id;
    }

    void failOnCreateServiceAccount() {
        failOnCreateServiceAccount = "createServiceAccount";
    }
}
