package io.github.pactproject.postgresql;

import io.github.pactproject.api.PactState;
import io.github.pactproject.api.Identity;
import io.github.pactproject.postgresql.api.PostgreSqlClient;
import io.github.pactproject.postgresql.api.PostgreSqlClientException;
import io.github.pactproject.postgresql.compile.PostgreSqlPolicy;
import io.github.pactproject.postgresql.compile.PostgreSqlPolicy.Rule;
import io.github.pactproject.postgresql.model.DefaultBinding;
import io.github.pactproject.spi.*;

import java.util.*;

/**
 * Database ACL pilot for an exclusive writer.
 * The caller supplies the complete set of per-source states for this instance.
 */
public final class PostgreSqlUnits implements Backend<PactState> {
    private static final String DATABASE = "database/";
    private static final StateType<Binding> FORMAT = new StateType<>(2, Binding.class);
    private final String id;
    private final PostgreSqlClient client;

    public PostgreSqlUnits(String id, PostgreSqlClient client) {
        if (id.isBlank()) throw new IllegalArgumentException("Missing PostgreSQL backend ID");
        this.id = id;
        this.client = Objects.requireNonNull(client);
    }

    @Override public String id() { return id; }
    @Override public String type() { return "postgresql"; }

    @Override public String scopeId() throws BackendException {
        try {
            return client.clusterBinding();
        } catch (PostgreSqlClientException e) {
            throw new BackendException("Cannot verify PostgreSQL cluster");
        }
    }

    public record Binding(String database, String physicalScope, Set<DefaultBinding> defaults) {
        public Binding {
            if (database.isBlank() || physicalScope.isBlank()) throw new IllegalArgumentException("Empty binding");
            defaults = Set.copyOf(defaults);
            if (defaults.stream().anyMatch(d -> !database.equals(d.scope().database()))) {
                throw new IllegalArgumentException("Default privilege belongs to another database");
            }
        }
    }

    private static final class Database {
        final Set<Rule> rules = new HashSet<>();
        final Set<String> origins = new TreeSet<>();
        final Map<String, Set<String>> roles = new HashMap<>();

        void reference(String role, String origin) {
            roles.computeIfAbsent(role, ignored -> new HashSet<>()).add(origin);
        }
    }

    @Override
    public void reconcile(List<Declaration<PactState>> declarations, Reconciliation reconciliation)
            throws BackendException {
        var previous = reconciliation.previousUnits();
        var databases = new TreeMap<String, Database>();
        var identities = new TreeMap<String, Identity>();
        for (var declaration : declarations) {
            var state = declaration.value();
            for (var identity : state.identities()) {
                if (!id.equals(identity.backendId()) || identities.putIfAbsent(identity.principal(), identity) != null) {
                    throw BackendException.invalid(declaration.origin(), "Wrong backend or duplicate identity owner");
                }
            }
            if (state.accesses().isEmpty() && state.resourceScopes().isEmpty() && state.identities().isEmpty()
                    || state.accesses().stream().anyMatch(a -> a.attributes().isEmpty())) {
                throw BackendException.invalid(declaration.origin(), "Empty PostgreSQL declaration");
            }
            try {
                PostgreSqlPolicy.compileUnits(state, id).databases().forEach((name, rules) -> {
                    var database = databases.computeIfAbsent(name, k -> new Database());
                    database.rules.addAll(rules);
                    database.origins.add(declaration.origin());
                    for (var rule : rules) {
                        database.reference(rule.principal(), declaration.origin());
                        if (rule.owner() != null) database.reference(rule.owner(), declaration.origin());
                        if (rule.defaults() != null && rule.defaults().creator() != null) {
                            database.reference(rule.defaults().creator(), declaration.origin());
                        }
                    }
                });
            } catch (IllegalArgumentException e) {
                throw BackendException.invalid(declaration.origin(), "Invalid PostgreSQL access");
            }
        }
        boolean hadCluster = previous.contains(PostgreSqlClusterUnit.KEY);
        for (String key : previous) {
            if (key.equals(PostgreSqlClusterUnit.KEY)) continue;
            if (!key.startsWith(DATABASE) || key.substring(DATABASE.length()).isBlank()) {
                throw new BackendException("Unknown PostgreSQL checkpoint " + key);
            }
            databases.computeIfAbsent(key.substring(DATABASE.length()), ignored -> new Database());
        }

        Map<String, String> bindings;
        PostgreSqlClusterUnit cluster = null;
        try {
            bindings = client.databaseBindings(databases.keySet());
            if (hadCluster || !identities.isEmpty()) {
                var clusterId = client.clusterBinding();
                if (bindings.values().stream().anyMatch(scope -> !scope.startsWith("postgresql:" + clusterId + ":"))) {
                    throw new BackendException("PostgreSQL databases belong to a different cluster");
                }
                var roles = Set.copyOf(identities.values());
                cluster = new PostgreSqlClusterUnit(client, clusterId, roles);
                reconciliation.unit(PostgreSqlClusterUnit.KEY, cluster);
            }
        } catch (PostgreSqlClientException e) {
            throw new BackendException("Failed to resolve PostgreSQL database bindings");
        }
        if (!bindings.keySet().equals(databases.keySet()) || new HashSet<>(bindings.values()).size() != databases.size()) {
            throw new BackendException("Incomplete or overlapping PostgreSQL database bindings");
        }
        for (var entry : databases.entrySet()) {
            var name = entry.getKey();
            var db = entry.getValue();
            reconciliation.unit(DATABASE + name, new DatabaseUnit(client, cluster, name, bindings.get(name), db));
        }
    }

    private record DatabaseUnit(PostgreSqlClient client, PostgreSqlClusterUnit cluster,
                                String name, String scope, Database db) implements Unit<Binding> {
        @Override public StateType<Binding> stateType() { return FORMAT; }

        private BackendException failure(String reason) {
            return new BackendException(reason + " for " + DATABASE + name + (db.origins.isEmpty()
                    ? " during final cleanup" : " from " + db.origins));
        }

        private Set<DefaultBinding> previous(Optional<Binding> state) throws BackendException {
            if (state.isEmpty()) return Set.of();
            var binding = state.get();
            if (!name.equals(binding.database()) || !scope.equals(binding.physicalScope())) {
                throw failure("Physical binding changed");
            }
            return binding.defaults();
        }

        @Override public String preview(Optional<Binding> state) throws BackendException {
            try {
                var projected = client.previewDatabase(name, List.copyOf(db.rules), scope,
                        cluster == null ? Set.of() : cluster.ensuredRoles(), previous(state));
                if (!scope.equals(projected.physicalScope())) throw failure("Database changed during preview");
                var warnings = new ArrayList<String>();
                if (projected.incompleteReason() != null) warnings.add(projected.incompleteReason());
                if (db.origins.isEmpty()) {
                    warnings.add("Last database reference removed. Revoke all managed direct grants, including manual "
                            + "and PUBLIC grants, and clear tracked default privileges before releasing " + name + ".");
                }
                if (db.rules.stream().anyMatch(rule -> rule.defaults() != null) && db.rules.stream().anyMatch(rule ->
                        !rule.denyPermissions().isEmpty() || rule.exact() && !rule.permissions().isEmpty())) {
                    warnings.add("PostgreSQL applies defaultPrivileges at creation. Exact overrides and denyPermissions "
                            + "take effect only on reconciliation. A new or recreated object may temporarily grant extra access.");
                }
                var text = new StringJoiner("\n");
                warnings.forEach(warning -> warning.lines().forEach(line -> text.add("-- " + line)));
                for (String statement : projected.sql()) {
                    if (projected.incompleteReason() == null) text.add(statement + ";");
                    else statement.lines().forEach(line -> text.add("-- " + line));
                }
                return text.toString();
            } catch (PostgreSqlClientException e) {
                throw failure("Failed to preview PostgreSQL policy");
            }
        }

        @Override public Optional<Binding> apply(UnitContext<Binding> context) throws BackendException {
            if (cluster != null) cluster.requireReady();
            try {
                var active = client.applyDatabase(name, List.copyOf(db.rules), scope, previous(context.previous()),
                        recovery -> context.begin(new Binding(name, scope, recovery)));
                if (db.origins.isEmpty()) return Optional.empty();
                return Optional.of(new Binding(name, scope, active));
            } catch (PostgreSqlClientException.MissingRole missing) {
                var origins = db.roles.getOrDefault(missing.role(), Set.of());
                throw new BackendException(origins, "Unknown PostgreSQL role " + missing.role() + " in " + name);
            } catch (PostgreSqlClientException e) {
                throw failure("Could not confirm PostgreSQL synchronization");
            }
        }
    }
}
