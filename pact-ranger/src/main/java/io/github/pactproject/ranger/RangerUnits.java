package io.github.pactproject.ranger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.pactproject.api.Access;
import io.github.pactproject.api.PactState;
import io.github.pactproject.ranger.api.RangerClient;
import io.github.pactproject.ranger.api.RangerClientException;
import io.github.pactproject.ranger.compile.RangerPolicyCompiler;
import io.github.pactproject.ranger.compile.RangerServiceDefinition;
import io.github.pactproject.ranger.sync.RangerPolicySync;
import io.github.pactproject.spi.*;

import java.util.*;

public final class RangerUnits implements Backend<PactState> {
    private final String id;
    private final RangerConfig config;
    private final RangerClient client;
    private final RangerPolicySync sync;

    public RangerUnits(String id, RangerConfig config, RangerClient client) {
        this.id = id;
        this.config = config;
        this.client = client;
        this.sync = new RangerPolicySync(client, config.serviceName(), config.pageSize(), id);
    }

    @Override public String id() { return id; }
    @Override public String type() { return "ranger"; }

    @Override public String scopeId() throws BackendException {
        try {
            var guid = client.getService(config.serviceName()).guid();
            if (guid == null || guid.isBlank()) throw new BackendException("Missing Ranger service GUID");
            return guid;
        } catch (RangerClientException failure) {
            throw new BackendException("Cannot identify Ranger service");
        }
    }

    @Override public void reconcile(List<Declaration<PactState>> declarations, Reconciliation reconciliation)
            throws BackendException {
        var previous = reconciliation.previousUnits();
        if (declarations.isEmpty() && previous.isEmpty()) return;
        var accesses = new HashSet<Access>();
        var origins = new TreeSet<String>();
        for (var declaration : declarations) {
            var state = declaration.value();
            if (!state.identities().isEmpty() || !state.resourceScopes().isEmpty() || state.accesses().isEmpty()
                    || state.accesses().stream().anyMatch(a -> !id.equals(a.resource().backendId()))) {
                throw BackendException.invalid(declaration.origin(), "Expected Ranger accesses without explicit identities");
            }
            accesses.addAll(state.accesses());
            origins.add(declaration.origin());
        }
        try {
            var service = client.getService(config.serviceName());
            var definition = client.getServiceDefinition(service.type());
            var unit = new ServiceUnit(service, definition, declarations, new PactState(accesses));
            if (!previous.isEmpty() && !previous.equals(Set.of(unit.id()))) {
                throw new BackendException("Ranger checkpoint does not match the full service scope. Verify service identity and migrate any label-only checkpoint for " + id);
            }
            reconciliation.unit(unit.id(), unit);
        } catch (RangerClientException | RuntimeException e) {
            throw new BackendException("Cannot resolve Ranger service or definition for " + id + " from " + origins);
        }
    }

    private final class ServiceUnit implements SimpleUnit {
        private final RangerClient.Service service;
        private final JsonNode definition;
        private final PactState desired;
        private final List<Declaration<PactState>> sources;

        ServiceUnit(RangerClient.Service service, JsonNode definition, List<Declaration<PactState>> sources, PactState desired) {
            this.desired = desired;
            this.service = service;
            this.definition = definition.deepCopy();
            this.sources = List.copyOf(sources);
        }

        private String id() {
            return "service/" + service.id() + "/all/"
                    + service.type() + "/" + config.serviceName();
        }

        @Override public boolean removing() { return desired.accesses().isEmpty(); }

        private List<ObjectNode> policies() throws BackendException {
            try {
                var parsed = RangerServiceDefinition.parse(definition, service.type());
                List<ObjectNode> policies;
                try {
                    policies = RangerPolicyCompiler.compile(desired, parsed, RangerUnits.this.id,
                            service.type(), config.serviceName());
                } catch (IllegalArgumentException invalid) {
                    var rejected = new TreeSet<String>();
                    for (var source : sources) {
                        try {
                            RangerPolicyCompiler.compile(source.value(), parsed, RangerUnits.this.id,
                                    service.type(), config.serviceName());
                        } catch (IllegalArgumentException failure) {
                            rejected.add(source.origin());
                        }
                    }
                    throw new BackendException(rejected, "Invalid Ranger policy for the configured service");
                }
                if (!removing() && policies.isEmpty()) {
                    throw new BackendException("Empty Ranger policy set");
                }
                return policies;
            } catch (RuntimeException e) {
                throw new BackendException("Cannot compile Ranger policies for " + id());
            }
        }

        @Override public String preview() throws BackendException {
            try {
                var policies = policies();
                return sync.preview(sync.getPolicies(), policies);
            } catch (RangerClientException | RuntimeException e) {
                throw new BackendException("Cannot read or compile Ranger policies for " + id());
            }
        }

        @Override public void synchronize(UnitContext<Presence> context) throws BackendException {
            try {
                var policies = policies();
                var actual = sync.getPolicies();
                context.begin(new Presence());
                if (!service.equals(client.getService(config.serviceName()))
                        || !definition.equals(client.getServiceDefinition(service.type()))) {
                    throw new BackendException("Ranger service or definition changed before policy writes");
                }
                sync.synchronize(actual, policies);
                if (!sync.matches(sync.getPolicies(), policies)
                        || !service.equals(client.getService(config.serviceName()))) {
                    throw new BackendException("Ranger did not confirm the requested policies for " + id());
                }
            } catch (RangerClientException | RuntimeException e) {
                throw new BackendException("Cannot reconcile Ranger policies for " + id());
            }
        }
    }
}
