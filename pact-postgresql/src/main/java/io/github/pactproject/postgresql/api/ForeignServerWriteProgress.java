package io.github.pactproject.postgresql.api;

import io.github.pactproject.postgresql.model.ForeignServerScope;
import io.github.pactproject.postgresql.model.ForeignDataWrapperScope;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Per-transaction reference and attempted-scope tracking for ACL compensation. */
public final class ForeignServerWriteProgress {
    private final Set<ForeignServerScope> attemptedScopes = new java.util.HashSet<>();
    private final Set<ForeignDataWrapperScope> attemptedWrapperScopes = new java.util.HashSet<>();
    private final Map<ForeignServerScope, ReferenceIds> references = new HashMap<>();
    private final Map<ForeignDataWrapperScope, ReferenceIds> wrapperReferences = new HashMap<>();

    public void scopeAttempted(ForeignServerScope scope) {
        attemptedScopes.add(scope);
    }

    public Set<ForeignServerScope> attemptedScopes() {
        return Set.copyOf(attemptedScopes);
    }

    public void wrapperScopeAttempted(ForeignDataWrapperScope scope) {
        attemptedWrapperScopes.add(scope);
    }

    public Set<ForeignDataWrapperScope> attemptedWrapperScopes() {
        return Set.copyOf(attemptedWrapperScopes);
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

    public void wrapperReferenceObserved(ForeignDataWrapperScope scope, long wrapperOid, long roleOid,
            boolean roleMayBeEnsured, boolean required) throws java.sql.SQLException {
        ReferenceIds observed = new ReferenceIds(wrapperOid, roleOid, roleMayBeEnsured);
        ReferenceIds expected = wrapperReferences.putIfAbsent(scope, observed);
        if (expected == null) return;
        if (!required && (wrapperOid == 0 || roleOid == 0)) return;
        if (expected.serverOid() != observed.serverOid()) {
            throw new java.sql.SQLException("PostgreSQL foreign-data-wrapper object identity changed during reconciliation: " + scope);
        }
        if (expected.roleOid() == observed.roleOid()) return;
        if (expected.roleOid() == 0 && expected.roleMayBeEnsured() && observed.roleOid() > 0) {
            wrapperReferences.put(scope, new ReferenceIds(expected.serverOid(), observed.roleOid(), false));
            return;
        }
        throw new java.sql.SQLException("PostgreSQL role object identity changed during reconciliation: " + scope);
    }

    private record ReferenceIds(long serverOid, long roleOid, boolean roleMayBeEnsured) { }
}
