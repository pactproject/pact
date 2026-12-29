package io.github.pactproject.postgresql;

import io.github.pactproject.api.Identity;
import io.github.pactproject.postgresql.api.PostgreSqlClient;
import io.github.pactproject.postgresql.api.PostgreSqlClientException;
import io.github.pactproject.postgresql.compile.PostgreSqlPolicy;
import io.github.pactproject.spi.*;

import java.util.*;

/** Shared only by the databases registered in this pass. */
final class PostgreSqlClusterUnit implements Unit<PostgreSqlClusterUnit.Binding> {
    static final String KEY = "cluster";
    private static final PostgreSqlPolicy NO_DATABASES = new PostgreSqlPolicy(Map.of());

    record Credential(String source, String version) {
        Credential {
            if (source.isBlank() || version.isBlank()) throw new IllegalArgumentException("Invalid password reference");
        }
    }

    record Binding(String cluster, Map<String, Credential> credentials) {
        Binding {
            if (cluster.isBlank()) throw new IllegalArgumentException("Missing PostgreSQL cluster");
            credentials = Map.copyOf(credentials);
        }
    }

    private final String cluster;

    private final PostgreSqlClient client;
    private final Set<Identity> identities;
    private boolean ready;

    PostgreSqlClusterUnit(PostgreSqlClient client, String cluster, Set<Identity> identities) {
        this.cluster = cluster;
        this.client = client;
        this.identities = Set.copyOf(identities);
    }

    @Override public StateType<Binding> stateType() { return new StateType<>(1, Binding.class); }

    Set<String> ensuredRoles() {
        return identities.stream().filter(Identity::ensure).map(Identity::principal)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    void requireReady() throws BackendException {
        if (!ready) throw new BackendException("PostgreSQL role reconciliation did not complete");
    }

    private Binding previous(Optional<Binding> state) throws BackendException {
        var binding = state.orElseGet(() -> new Binding(cluster, Map.of()));
        if (!cluster.equals(binding.cluster())) throw new BackendException("PostgreSQL cluster changed");
        return binding;
    }

    private Set<Identity> previousIdentities(Binding binding) {
        var previous = new HashSet<Identity>();
        for (var identity : identities) {
            var ref = binding.credentials().get(identity.principal());
            if (ref != null) previous.add(new Identity(identity.backendId(), identity.principal(),
                    identity.ensure(), ref.source(), ref.version(), null));
        }
        return previous;
    }

    @Override public String preview(Optional<Binding> state) throws BackendException {
        var previous = previous(state);
        try {
            var report = client.previewPolicy(NO_DATABASES, previousIdentities(previous), identities);
            return String.join("\n", report.incompleteReasons());
        } catch (PostgreSqlClientException e) {
            throw new BackendException("Cannot preview PostgreSQL identities");
        }
    }

    @Override public Optional<Binding> apply(UnitContext<Binding> context) throws BackendException {
        ready = false;
        var previous = previous(context.previous());
        for (var identity : identities) {
            if (identity.passwordSource() != null && (identity.passwordSource().isBlank() || identity.password() == null)) {
                throw new BackendException("Missing PostgreSQL password Secret for " + identity.principal());
            }
        }
        try {
            client.planPolicy(NO_DATABASES, identities);
        } catch (PostgreSqlClientException e) {
            throw new BackendException("Cannot validate PostgreSQL identities or memberships");
        }
        // Keep only credentials known to match. Lost responses force a retry even after a Secret reversion.
        var stable = new TreeMap<String, Credential>();
        for (var identity : identities) {
            var old = previous.credentials().get(identity.principal());
            if (old != null && old.source().equals(identity.passwordSource()) && old.version().equals(identity.passwordVersion())) {
                stable.put(identity.principal(), old);
            }
        }
        context.begin(new Binding(cluster, stable));
        // Removing the declaration relinquishes management. Accounts and memberships survive.
        if (identities.isEmpty()) {
            ready = true;
            return Optional.empty();
        }
        try {
            client.applyCluster(cluster, previousIdentities(previous), identities);
        } catch (PostgreSqlClientException e) {
            throw new BackendException("Cannot confirm PostgreSQL identities or memberships");
        }
        var credentials = new TreeMap<String, Credential>();
        for (var identity : identities) {
            if (identity.passwordSource() != null) credentials.put(identity.principal(),
                    new Credential(identity.passwordSource(), identity.passwordVersion()));
        }
        ready = true;
        return Optional.of(new Binding(cluster, credentials));
    }
}
