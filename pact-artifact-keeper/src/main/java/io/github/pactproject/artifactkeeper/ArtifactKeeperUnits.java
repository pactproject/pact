package io.github.pactproject.artifactkeeper;

import io.github.pactproject.api.PactState;
import io.github.pactproject.artifactkeeper.api.ArtifactKeeperClient;
import io.github.pactproject.artifactkeeper.model.ArtifactKeeperPermission;
import io.github.pactproject.artifactkeeper.sync.ArtifactKeeperCompiler;
import io.github.pactproject.spi.Backend;
import io.github.pactproject.spi.BackendException;
import io.github.pactproject.spi.Declaration;
import io.github.pactproject.spi.UnitContext;
import io.github.pactproject.spi.SimpleUnit;
import io.github.pactproject.spi.Reconciliation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** All permission types share the same authoritative collection and catalog. */
public final class ArtifactKeeperUnits implements Backend<PactState> {
    private static final String PERMISSIONS = "permissions";
    private final String id;
    private final ArtifactKeeperSync sync;
    private final ArtifactKeeperClient client;

    @Override public String scopeId() throws BackendException {
        try {
            return client.peerId();
        } catch (io.github.pactproject.artifactkeeper.client.ArtifactKeeperClientException failure) {
            throw new BackendException("Cannot verify Artifact Keeper peer");
        }
    }

    public ArtifactKeeperUnits(String id, ArtifactKeeperConfig config, ArtifactKeeperClient client) {
        if (id.isBlank()) throw new IllegalArgumentException("Missing Artifact Keeper backend ID");
        this.id = id;
        this.client = Objects.requireNonNull(client);
        sync = new ArtifactKeeperSync(id, client, config.apiProfile());
    }

    @Override public String id() { return id; }
    @Override public String type() { return "artifact-keeper"; }
    @Override public void close() { client.close(); }

    @Override
    public void reconcile(List<Declaration<PactState>> declarations, Reconciliation reconciliation)
            throws BackendException {
        var previous = reconciliation.previousUnits();
        if (!Set.of(PERMISSIONS).containsAll(previous)) {
            throw new BackendException("Unknown Artifact Keeper recovery unit");
        }
        if (declarations.isEmpty() && previous.isEmpty()) return;

        var compiled = new ArrayList<ArtifactKeeperPermission>();
        for (var declaration : declarations) {
            var state = declaration.value();
            if (!state.identities().isEmpty()) {
                throw BackendException.invalid(declaration.origin(), "Artifact Keeper does not support explicit identities");
            }
            if (!state.resourceScopes().isEmpty() || state.accesses().isEmpty()) {
                throw BackendException.invalid(declaration.origin(), "Replace empty Artifact Keeper scopes with explicit accesses before migration");
            }
            for (var access : state.accesses()) {
                if (!id().equals(access.resource().backendId())) {
                    throw BackendException.invalid(declaration.origin(), "Access belongs to another Artifact Keeper backend");
                }
            }
            try {
                compiled.addAll(ArtifactKeeperCompiler.compile(state, true));
            } catch (IllegalArgumentException e) {
                throw BackendException.invalid(declaration.origin(),
                        "Invalid Artifact Keeper access. Check targets, principals and non-empty actions");
            }
        }
        try {
            reconciliation.unit(PERMISSIONS, new Permissions(ArtifactKeeperCompiler.merge(compiled)));
        } catch (IllegalArgumentException conflict) {
            throw new BackendException("Conflicting conditions for an Artifact Keeper permission");
        }
    }

    private final class Permissions implements SimpleUnit {
        private final List<ArtifactKeeperPermission> permissions;

        Permissions(List<ArtifactKeeperPermission> permissions) {
            this.permissions = List.copyOf(permissions);
        }

        @Override public boolean removing() { return permissions.isEmpty(); }

        private ArtifactKeeperSync.PermissionPlan plan() throws BackendException {
            try {
                return sync.plan(permissions);
            } catch (io.github.pactproject.api.exception.ValidationException e) {
                throw new BackendException("Artifact Keeper permission references could not be resolved");
            } catch (io.github.pactproject.api.exception.BackendException | RuntimeException e) {
                throw new BackendException("Could not read the complete Artifact Keeper catalog");
            }
        }

        @Override public String preview() throws BackendException {
            var plan = plan();
            var diff = plan.diff();
            long accounts = diff.create().stream()
                    .filter(permission -> permission.principalType().equals("service_account"))
                    .map(ArtifactKeeperPermission::principal).distinct()
                    .filter(name -> plan.state().findUserByReference(name).isEmpty()).count();
            var changes = new ArrayList<String>();
            if (!diff.delete().isEmpty()) changes.add("Delete permissions: " + diff.delete().size());
            if (accounts > 0) changes.add("Ensure service accounts: " + accounts);
            if (!diff.create().isEmpty()) changes.add("Create permissions: " + diff.create().size());
            return String.join("\n", changes);
        }

        @Override public void synchronize(UnitContext<Presence> context) throws BackendException {
            var observed = plan();
            context.begin(new Presence());
            // No writes or release are needed for an already tracked, matching scope.
            // A later pass still detects drift that occurs after this read.
            if (!removing() && context.previous().isPresent()
                    && observed.diff().create().isEmpty() && observed.diff().delete().isEmpty()) return;
            var current = plan();
            if (current.diff().create().isEmpty() && current.diff().delete().isEmpty()) return;
            try {
                sync.execute(current);
            } catch (io.github.pactproject.api.exception.BackendException | RuntimeException e) {
                throw new BackendException("Artifact Keeper permission update failed. Recheck live permissions");
            }
            var remaining = plan().diff();
            if (!remaining.create().isEmpty() || !remaining.delete().isEmpty()) {
                throw new BackendException("Artifact Keeper permission verification failed");
            }
        }
    }
}
