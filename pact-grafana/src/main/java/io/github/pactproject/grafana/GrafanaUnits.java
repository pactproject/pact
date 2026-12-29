package io.github.pactproject.grafana;

import io.github.pactproject.api.PactState;
import io.github.pactproject.api.exception.ValidationException;
import io.github.pactproject.grafana.api.GrafanaClient;
import io.github.pactproject.grafana.api.GrafanaClientException;
import io.github.pactproject.grafana.compile.GrafanaCompiler;
import io.github.pactproject.grafana.model.*;
import io.github.pactproject.grafana.model.GrafanaDeclaration.Target;
import io.github.pactproject.grafana.sync.GrafanaResolver;
import io.github.pactproject.grafana.sync.GrafanaSynchronizer;
import io.github.pactproject.spi.*;

import java.util.*;

/** One direct ACL per unit, with one shared read-only catalog for the complete input. */
public final class GrafanaUnits implements Backend<PactState> {
    private static final StateType<Binding> FORMAT = new StateType<>(1, Binding.class);
    private final String id;
    private final String endpoint;
    private final long organization;
    private final GrafanaClient client;

    public GrafanaUnits(String id, GrafanaConfig config, GrafanaClient client) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("Missing Grafana backend ID");
        this.id = id;
        this.endpoint = config.endpoint().toString();
        this.organization = config.organizationId();
        this.client = Objects.requireNonNull(client);
    }

    @Override public String id() { return id; }
    @Override public String type() { return "grafana"; }

    @Override public String scopeId() throws BackendException {
        try {
            client.verifyOrganization();
            var uri = java.net.URI.create(endpoint).normalize();
            var scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            int port = uri.getPort() < 0 ? (scheme.equals("https") ? 443 : 80) : uri.getPort();
            return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + ":" + port
                    + uri.getRawPath().replaceFirst("/+$", "") + "#" + organization;
        } catch (GrafanaClientException failure) {
            throw new BackendException("Cannot verify Grafana organization");
        }
    }

    // Keep the checkpoint schema independent of JavaBean getters such as Target.isDashboard().
    public record Selector(String folder, String folderUid, String title, String dashboardUid) {
        Selector(Target target) {
            this(target.folder(), target.folderUid(), target.dashboard(), target.dashboardUid());
        }

        Target target() { return new Target(folder, folderUid, title, dashboardUid); }
    }

    public record Binding(String endpoint, long organization, GrafanaResource resource, Set<Selector> selectors) {
        public Binding {
            if (endpoint.isBlank() || organization <= 0) throw new IllegalArgumentException("Invalid Grafana binding");
            Objects.requireNonNull(resource);
            selectors = Set.copyOf(selectors);
        }
    }

    private record Input(Binding binding, List<GrafanaPermission> permissions) { }
    private record Catalog(GrafanaResolver resolver, Map<GrafanaResource, Input> inputs) { }

    private Catalog resolve(List<GrafanaDeclaration> declarations) throws BackendException {
        try {
            var resolver = new GrafanaResolver(client);
            var inputs = new HashMap<GrafanaResource, Input>();
            resolver.resolve(declarations).forEach((resource, resolved) -> {
                var selectors = new HashSet<Selector>();
                resolved.targets().forEach(target -> selectors.add(new Selector(target)));
                inputs.put(resource, new Input(new Binding(endpoint, organization, resource, selectors), resolved.permissions()));
            });
            return new Catalog(resolver, Map.copyOf(inputs));
        } catch (ValidationException e) {
            throw new BackendException(e.getMessage());
        } catch (GrafanaClientException | RuntimeException e) {
            throw new BackendException("Cannot load Grafana catalog for " + id);
        }
    }

    @Override public void reconcile(List<Declaration<PactState>> declarations, Reconciliation reconciliation)
            throws BackendException {
        var previous = reconciliation.previousUnits();
        var compiled = new ArrayList<GrafanaDeclaration>();
        for (var source : declarations) {
            var state = source.value();
            if (!state.identities().isEmpty() || !state.resourceScopes().isEmpty()) {
                throw BackendException.invalid(source.origin(), "Unsupported Grafana identities or empty resource scopes");
            }
            try {
                compiled.addAll(GrafanaCompiler.compile(state, id));
            } catch (ValidationException e) {
                throw BackendException.invalid(source.origin(), "Invalid Grafana target or permission");
            }
        }
        if (compiled.isEmpty() && previous.isEmpty()) return;
        var rules = List.copyOf(compiled);
        var catalog = resolve(rules);
        var resources = new TreeSet<>(catalog.inputs().keySet());
        for (var key : previous) {
            int slash = key.indexOf('/');
            if (slash < 1 || key.substring(slash + 1).isBlank()) throw new BackendException("Invalid Grafana unit ID");
            var kind = switch (key.substring(0, slash)) {
                case "folder" -> GrafanaResource.Kind.FOLDER;
                case "dashboard" -> GrafanaResource.Kind.DASHBOARD;
                default -> throw new BackendException("Unknown Grafana unit kind");
            };
            resources.add(new GrafanaResource(kind, key.substring(slash + 1)));
        }
        var pass = new Pass(rules, catalog);
        for (var resource : resources) {
            var input = catalog.inputs().getOrDefault(resource,
                    new Input(new Binding(endpoint, organization, resource, Set.of()), List.of()));
            reconciliation.unit(key(resource), new AclUnit(pass, input));
        }
    }

    private static String key(GrafanaResource resource) {
        return resource.kind().name().toLowerCase(Locale.ROOT) + "/" + resource.uid();
    }

    /** Active units share a refresh. Each cleanup checks its own current selector binding. */
    private final class Pass {
        final Set<String> principals = new HashSet<>();
        final java.util.function.BiPredicate<GrafanaResource, String> active;
        final Catalog prepared;
        private Catalog refreshed;
        private BackendException failure;

        Pass(List<GrafanaDeclaration> rules, Catalog prepared) {
            rules.forEach(rule -> principals.add(rule.principal()));
            active = GrafanaResolver.candidates(rules.stream().map(GrafanaDeclaration::target).distinct().toList());
            this.prepared = prepared;
        }

        Catalog forApply() throws BackendException {
            if (failure != null) throw failure;
            if (refreshed != null) return refreshed;
            try {
                refreshed = forWrite((resource, title) -> true);
                return refreshed;
            } catch (BackendException e) {
                failure = e;
                throw e;
            }
        }

        // Cleanup can affect an object that moved after another unit wrote.
        // Never authorize a deletion using the shared, earlier refresh.
        Catalog forCleanup(Binding binding) throws BackendException {
            var removed = GrafanaResolver.candidates(binding.selectors().stream().map(Selector::target).toList());
            return forWrite(active.or(removed).or((resource, title) -> binding.resource().equals(resource)));
        }

        Catalog forWrite(java.util.function.BiPredicate<GrafanaResource, String> candidate) throws BackendException {
            try {
                var fresh = new GrafanaResolver(client, candidate);
                // Stable selector and login bindings imply the same aggregate ACLs.
                for (var input : prepared.inputs().values()) {
                    var binding = input.binding();
                    for (var selector : binding.selectors()) {
                        if (!binding.resource().equals(fresh.resource(selector.target(), false))) {
                            throw new BackendException("Grafana references changed for " + id);
                        }
                    }
                }
                if (principals.stream().anyMatch(login -> !prepared.resolver().sameUser(login, fresh))) {
                    throw new BackendException("Grafana references changed for " + id);
                }
                return new Catalog(fresh, prepared.inputs());
            } catch (ValidationException e) {
                throw new BackendException(e.getMessage());
            } catch (GrafanaClientException | RuntimeException e) {
                throw new BackendException("Cannot refresh Grafana catalog for " + id);
            }
        }

    }

    private final class AclUnit implements Unit<Binding> {
        private final Pass pass;
        private final Input desired;

        AclUnit(Pass pass, Input desired) {
            this.pass = pass;
            this.desired = desired;
        }

        @Override public StateType<Binding> stateType() { return FORMAT; }

        private void check(GrafanaResource resource, Binding binding) throws BackendException {
            if (!endpoint.equals(binding.endpoint()) || organization != binding.organization()
                    || !resource.equals(binding.resource())) {
                throw new BackendException("Grafana checkpoint does not match configured target " + key(resource));
            }
        }

        private Binding recovery(Optional<Binding> state) throws BackendException {
            var target = desired.binding();
            var previous = state.orElse(target);
            check(target.resource(), previous);
            var selectors = new HashSet<>(previous.selectors());
            selectors.addAll(target.selectors());
            return new Binding(endpoint, organization, target.resource(), selectors);
        }

        private boolean needsWrite(Catalog current, Binding binding) throws BackendException {
            var resource = desired.binding().resource();
            try {
                if (desired.permissions().isEmpty()) {
                    boolean selected = false;
                    for (var selector : binding.selectors()) {
                        var match = current.resolver().resource(selector.target(), true);
                        if (resource.equals(match)) selected = true;
                        else if (match != null && !current.inputs().containsKey(match)) {
                            throw new BackendException("Grafana selector now addresses another UID for " + key(resource));
                        }
                    }
                    if (!current.resolver().exists(resource)) return false;
                    if (binding.selectors().isEmpty()) {
                        if (GrafanaSynchronizer.matches(client, resource, List.of())) return false;
                        throw new BackendException("Unconfirmed Grafana ACL requires explicit reconciliation for " + key(resource));
                    }
                    if (!selected) return false;
                }
                return !GrafanaSynchronizer.matches(client, resource, desired.permissions());
            } catch (ValidationException | GrafanaClientException | RuntimeException e) {
                throw new BackendException("Cannot inspect Grafana ACL for " + key(resource));
            }
        }

        @Override public String preview(Optional<Binding> previous) throws BackendException {
            boolean replace = needsWrite(pass.prepared, recovery(previous));
            return replace ? "Replace direct ACL for " + key(desired.binding().resource()) + " with " + desired.permissions() : "";
        }

        @Override public Optional<Binding> apply(UnitContext<Binding> context) throws BackendException {
            var recovery = recovery(context.previous());
            var resource = desired.binding().resource();
            boolean matches = !needsWrite(pass.prepared, recovery);
            context.begin(recovery);
            if (matches && !desired.permissions().isEmpty() && desired.binding().equals(context.previous().orElse(null))) {
                return Optional.of(desired.binding());
            }
            var fresh = desired.permissions().isEmpty() ? pass.forCleanup(recovery) : pass.forApply();
            if (desired.permissions().isEmpty()) {
                try {
                    for (var selector : recovery.selectors()) {
                        var target = selector.target();
                        if (!Objects.equals(pass.prepared.resolver().resource(target, true), fresh.resolver().resource(target, true))) {
                            throw new BackendException("Grafana cleanup references changed for " + key(resource));
                        }
                    }
                } catch (ValidationException e) {
                    throw new BackendException("Cannot revalidate Grafana cleanup references");
                }
            }
            boolean replace = needsWrite(fresh, recovery);
            if (replace) {
                try {
                    GrafanaSynchronizer.replace(GrafanaUnits.this.id, client, resource, desired.permissions());
                } catch (GrafanaClientException | RuntimeException e) {
                    throw new BackendException("Grafana ACL replacement uncertain for " + key(resource));
                }
            }
            return desired.permissions().isEmpty() ? Optional.empty() : Optional.of(desired.binding());
        }
    }

    @Override public void close() throws BackendException {
        try { client.close(); }
        catch (GrafanaClientException | RuntimeException e) { throw new BackendException("Cannot close Grafana client for " + id); }
    }
}
