package io.github.pactproject.postgresql.policy;

import io.github.pactproject.postgresql.client.AclGrant;
import io.github.pactproject.postgresql.model.Grant;
import io.github.pactproject.postgresql.model.GrantLevel;
import io.github.pactproject.postgresql.model.GrantTarget;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Authoritative direct ACL rules for one resolved database. */
public final class AclPolicy {
    private AclPolicy() { }

    public record Revocation(AclGrant entry, boolean grantOptionOnly) { }

    public record Projection(Set<AclGrant> aclAfterOwnership, List<Revocation> revocations,
            Set<Grant> grantsAfterRevocations, String incompleteReason) {
        public Projection {
            aclAfterOwnership = Set.copyOf(aclAfterOwnership);
            revocations = List.copyOf(revocations);
            grantsAfterRevocations = Set.copyOf(grantsAfterRevocations);
        }

        private static Projection incomplete(String reason) {
            return new Projection(Set.of(), List.of(), Set.of(), reason);
        }
    }

    /** Changes must include only targets whose owner will actually change. */
    public static Projection project(Set<Grant> desired, Set<AclGrant> actual, Map<GrantTarget, String> changes) {
        boolean databaseOwnerChanges = changes.keySet().stream().anyMatch(target -> target.level() == GrantLevel.DATABASE);
        Set<AclGrant> projected = new HashSet<>();
        for (AclGrant acl : actual) {
            String nextOwner = changes.get(acl.grant().target());
            if (nextOwner == null) {
                projected.add(acl);
                continue;
            }
            if (!acl.grantorIsOwner() || nextOwner.equals(acl.grant().role())) {
                return Projection.incomplete("Ownership transfer can merge or rewrite delegated ACL entries");
            }
            Grant grant = acl.granteeIsOwner()
                    ? new Grant(acl.grant().target(), nextOwner, acl.grant().privilege()) : acl.grant();
            projected.add(new AclGrant(grant, nextOwner, acl.grantable(), true, acl.granteeIsOwner()));
        }

        List<Revocation> revocations = revocations(projected, desired);
        if (revocations.isEmpty()) {
            return new Projection(projected, revocations, authoritativeGrants(projected, desired), null);
        }
        // A table revoke can cascade to its columns, never to an unrelated table.
        Map<GrantTarget, Set<AclGrant>> byObject = new HashMap<>();
        for (AclGrant entry : projected) {
            byObject.computeIfAbsent(owningObject(entry.grant()), ignored -> new HashSet<>()).add(entry);
        }
        for (Revocation action : revocations) {
            AclGrant acl = action.entry();
            Grant grant = acl.grant();
            GrantTarget target = grant.target();
            var remaining = byObject.get(owningObject(grant));
            if (!acl.grantorIsOwner() || remaining.stream().anyMatch(other -> requiresNativeCascade(acl, other))) {
                return Projection.incomplete("Revocation requires native delegated grant or column cascade resolution");
            }
            if (target.schema() != null && target.level() != GrantLevel.SCHEMA
                    && (databaseOwnerChanges || changes.containsKey(target.pathTo(GrantLevel.SCHEMA)))) {
                return Projection.incomplete("Ownership transfer can change schema lookup privileges for an ACL grantor");
            }
            remaining.remove(acl);
            if (action.grantOptionOnly()) remaining.add(new AclGrant(grant, acl.grantor(), false, true, false));
        }
        Set<AclGrant> remaining = new HashSet<>();
        byObject.values().forEach(remaining::addAll);
        Set<Grant> afterRevocations = authoritativeGrants(remaining, desired);
        return new Projection(projected, revocations, afterRevocations, null);
    }

    public record Difference(Set<Grant> missing, Set<Grant> stale, long grantOptions) {
        public Difference {
            missing = Set.copyOf(missing);
            stale = Set.copyOf(stale);
        }

        public boolean matches() {
            return missing.isEmpty() && stale.isEmpty() && grantOptions == 0;
        }
    }

    public static Difference compare(Set<Grant> desired, Set<AclGrant> actual) {
        Set<Grant> present = authoritativeGrants(actual, desired);
        Set<Grant> missing = additions(desired, present);
        Set<Grant> stale = new HashSet<>(present);
        stale.removeAll(desired);
        long options = actual.stream().filter(acl -> !acl.granteeIsOwner() && acl.grantable()).count();
        return new Difference(missing, stale, options);
    }

    public static Set<Grant> additions(Set<Grant> desired, Set<Grant> present) {
        Set<Grant> missing = new HashSet<>(desired);
        missing.removeAll(present);
        return Set.copyOf(missing);
    }

    public static List<Revocation> revocations(Set<AclGrant> actual, Set<Grant> wanted) {
        return actual.stream()
            .filter(acl -> !acl.granteeIsOwner())
            .filter(acl -> !wanted.contains(acl.grant())
                    || acl.grantable())
            .map(acl -> new Revocation(acl, wanted.contains(acl.grant())))
            .sorted(revocationOrder())
            .toList();
    }

    /** Stable DDL order shared by the SQL and in-memory comparisons. */
    public static java.util.Comparator<Revocation> revocationOrder() {
        return java.util.Comparator.comparingInt((Revocation r) -> revokeOrder(r.entry().grant().target().level()))
                .reversed()
                .thenComparing(r -> r.entry().grantor())
                .thenComparing(r -> r.entry().grant().toString());
    }

    private static int revokeOrder(GrantLevel level) {
        return switch (level) {
            case COLUMN -> 4;
            case TABLE, SEQUENCE, FUNCTION, PROCEDURE, FOREIGN_SERVER, FOREIGN_DATA_WRAPPER -> 3;
            case SCHEMA -> 2;
            case DATABASE -> 1;
        };
    }

    public static Set<Grant> authoritativeGrants(
            Set<AclGrant> aclGrants,
            Set<Grant> wanted
    ) {
        Set<Grant> result = new HashSet<>();
        Map<GrantTarget, Set<String>> ownerGranteesByTarget = new HashMap<>();
        for (AclGrant acl : aclGrants) {
            if (!acl.granteeIsOwner()) {
                result.add(acl.grant());
            } else {
                ownerGranteesByTarget.computeIfAbsent(acl.grant().target(), ignored -> new HashSet<>())
                        .add(acl.grant().role());
            }
        }
        for (Grant grant : wanted) {
            GrantTarget ownedTarget = owningObject(grant);
            if (ownerGranteesByTarget.getOrDefault(ownedTarget, Set.of()).contains(grant.role())) {
                result.add(grant);
            }
        }
        return Set.copyOf(result);
    }

    private static GrantTarget owningObject(Grant grant) {
        return grant.target().level() == GrantLevel.COLUMN ? grant.target().pathTo(GrantLevel.TABLE) : grant.target();
    }

    private static boolean requiresNativeCascade(AclGrant revoked, AclGrant other) {
        Grant source = revoked.grant();
        Grant candidate = other.grant();
        if (source.privilege() != candidate.privilege()) return false;
        boolean column = source.target().level() == GrantLevel.TABLE
                && candidate.target().level() == GrantLevel.COLUMN
                && source.target().equals(candidate.target().pathTo(GrantLevel.TABLE));
        if (column && source.role().equals(candidate.role())) return true;
        return revoked.grantable() && source.role().equals(other.grantor())
                && (column || source.target().equals(candidate.target()));
    }
}
