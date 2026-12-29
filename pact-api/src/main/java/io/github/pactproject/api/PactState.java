package io.github.pactproject.api;

import java.util.Set;
import java.util.HashMap;
import java.util.Map;
import java.util.HashSet;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toSet;

public record PactState(
        Set<Access> accesses,
        Set<Identity> identities,
        Set<Resource> resourceScopes
) {
    public PactState(Set<Access> accesses) {
        this(accesses, Set.of());
    }

    public PactState(Set<Access> accesses, Set<Identity> identities) {
        this(accesses, identities, Set.of());
    }

    public PactState(Set<Access> accesses, Set<Identity> identities, Set<Resource> resourceScopes) {
        this.accesses = Set.copyOf(accesses);
        this.resourceScopes = Set.copyOf(resourceScopes);
        Map<String, Identity> byPrincipal = new HashMap<>();
        for (Identity identity : identities) {
            String key = identity.backendId() + "\u0000" + identity.principal();
            Identity previous = byPrincipal.putIfAbsent(key, identity);
            if (previous != null && !previous.equals(identity)) {
                throw new IllegalArgumentException(
                        "Conflicting identity declarations for backend '"
                                + identity.backendId() + "' and principal '"
                                + identity.principal() + "'"
                );
            }
        }
        this.identities = Set.copyOf(byPrincipal.values());
    }

    public static PactState empty() {
        return new PactState(Set.of(), Set.of());
    }

    public Map<String, PactState> byBackend() {
        var grants = accesses.stream().collect(groupingBy(a -> a.resource().backendId(), toSet()));
        var accounts = identities.stream().collect(groupingBy(Identity::backendId, toSet()));
        var scopes = resourceScopes.stream().collect(groupingBy(Resource::backendId, toSet()));
        var ids = new HashSet<>(grants.keySet());
        ids.addAll(accounts.keySet());
        ids.addAll(scopes.keySet());
        var result = new HashMap<String, PactState>();
        for (String id : ids) {
            result.put(id, new PactState(grants.getOrDefault(id, Set.of()), accounts.getOrDefault(id, Set.of()),
                    scopes.getOrDefault(id, Set.of())));
        }
        return Map.copyOf(result);
    }

    public PactState withoutSecrets() {
        return new PactState(
                accesses,
                identities.stream()
                        .map(Identity::withoutPassword)
                        .collect(java.util.stream.Collectors.toUnmodifiableSet()),
                resourceScopes
        );
    }
}
