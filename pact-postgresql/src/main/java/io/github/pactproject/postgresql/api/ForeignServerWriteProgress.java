package io.github.pactproject.postgresql.api;

import io.github.pactproject.postgresql.model.ForeignServerMapping;
import io.github.pactproject.postgresql.model.ForeignServerScope;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Per-transaction uncertain foreign-server mapping writes used only for compensation scope. */
public final class ForeignServerWriteProgress {
    private final Set<ForeignServerMapping> attemptedMappings = new HashSet<>();
    private final Set<ForeignServerScope> attemptedScopes = new HashSet<>();
    private final Map<ForeignServerScope, ReferenceIds> references = new HashMap<>();

    public void scopeAttempted(ForeignServerScope scope) {
        attemptedScopes.add(scope);
    }

    public Set<ForeignServerScope> attemptedScopes() {
        return Set.copyOf(attemptedScopes);
    }

    public void mappingAttempted(ForeignServerMapping mapping) {
        attemptedMappings.add(mapping);
    }

    public Set<ForeignServerMapping> attemptedMappings() {
        return Set.copyOf(attemptedMappings);
    }

    public void referenceObserved(ForeignServerScope scope, long serverOid, long roleOid,
            boolean roleMayBeEnsured, boolean required) throws java.sql.SQLException {
        ReferenceIds observed = new ReferenceIds(serverOid, roleOid, roleMayBeEnsured);
        ReferenceIds expected = references.putIfAbsent(scope, observed);
        if (expected == null) return;
        if (!required && (serverOid == 0 || roleOid == 0)) return;
        if (expected.serverOid() != observed.serverOid()) {
            throw new java.sql.SQLException("PostgreSQL foreign-server object identity changed during reconciliation: " + scope);
        }
        if (expected.roleOid() == observed.roleOid()) return;
        if (expected.roleOid() == 0 && expected.roleMayBeEnsured() && observed.roleOid() > 0) {
            references.put(scope, new ReferenceIds(expected.serverOid(), observed.roleOid(), false));
            return;
        }
        throw new java.sql.SQLException("PostgreSQL role object identity changed during reconciliation: " + scope);
    }

    private record ReferenceIds(long serverOid, long roleOid, boolean roleMayBeEnsured) { }
}
