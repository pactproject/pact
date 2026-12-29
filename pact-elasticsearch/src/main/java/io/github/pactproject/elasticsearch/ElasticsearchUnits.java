package io.github.pactproject.elasticsearch;

import io.github.pactproject.api.Access;
import io.github.pactproject.api.Identity;
import io.github.pactproject.api.PactState;
import io.github.pactproject.elasticsearch.api.ElasticsearchClient;
import io.github.pactproject.elasticsearch.api.ElasticsearchClientException;
import io.github.pactproject.elasticsearch.compile.ElasticsearchRoleCompiler;
import io.github.pactproject.elasticsearch.sync.ElasticsearchUserUnit;
import io.github.pactproject.spi.*;

import java.util.*;

public final class ElasticsearchUnits implements Backend<PactState> {
    private final String id;
    private final ElasticsearchConfig config;
    private final ElasticsearchClient client;

    public ElasticsearchUnits(String id, ElasticsearchConfig config, ElasticsearchClient client) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("Elasticsearch backend id must not be blank");
        this.id = id;
        this.config = Objects.requireNonNull(config);
        this.client = Objects.requireNonNull(client);
    }

    @Override public String id() { return id; }
    @Override public String type() { return "elasticsearch"; }

    @Override public String scopeId() throws BackendException {
        try {
            return client.clusterUuid();
        } catch (ElasticsearchClientException failure) {
            throw new BackendException("Cannot identify Elasticsearch cluster");
        }
    }

    @Override public void reconcile(List<Declaration<PactState>> declarations, Reconciliation reconciliation)
            throws BackendException {
        var previous = reconciliation.previousUnits();
        var accesses = new HashSet<Access>();
        var identities = new TreeMap<String, Identity>();
        for (var declaration : declarations) {
            var state = declaration.value();
            if (!state.resourceScopes().isEmpty()) throw BackendException.invalid(declaration.origin(), "Unsupported empty Elasticsearch resource");
            accesses.addAll(state.accesses());
            for (var identity : state.identities()) {
                if (!id.equals(identity.backendId()) || identity.roleMemberships().isPresent()) {
                    throw BackendException.invalid(declaration.origin(), "Invalid Elasticsearch identity backend or roleMemberships");
                }
                if (identities.putIfAbsent(identity.principal(), identity) != null) {
                    throw new BackendException("Multiple identity owners for " + identity.principal());
                }
            }
        }
        try {
            var roles = ElasticsearchRoleCompiler.compile(new PactState(accesses), id);
            var users = new TreeSet<>(roles.keySet());
            users.addAll(identities.keySet());
            for (var key : previous) {
                if (!key.startsWith("user/") || key.substring(5).isBlank()) {
                    throw new BackendException("Invalid Elasticsearch checkpoint key");
                }
                users.add(key.substring(5));
            }
            if (config.username() != null && users.contains(config.username())) {
                throw new BackendException("Cannot manage the Elasticsearch connecting user");
            }
            var catalog = new ElasticsearchUserUnit.Catalog();
            for (var user : users) {
                reconciliation.unit("user/" + user, new ElasticsearchUserUnit(id, config, client, catalog,
                        user, roles.get(user), identities.get(user)));
            }
        } catch (IllegalArgumentException e) {
            // Only pay for per-source compilation on invalid aggregates.
            for (var declaration : declarations) {
                try {
                    ElasticsearchRoleCompiler.compile(declaration.value(), id);
                } catch (IllegalArgumentException invalid) {
                    throw BackendException.invalid(declaration.origin(), "Invalid Elasticsearch target, roles or permissions");
                }
            }
            throw new BackendException("Invalid Elasticsearch declaration");
        }
    }

    @Override public void close() throws BackendException {
        try {
            client.close();
        } catch (ElasticsearchClientException e) {
            throw new BackendException("Failed to close Elasticsearch client", e);
        }
    }
}
