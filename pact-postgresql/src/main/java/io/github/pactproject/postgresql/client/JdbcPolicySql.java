package io.github.pactproject.postgresql.client;

import io.github.pactproject.postgresql.model.Grant;
import io.github.pactproject.postgresql.model.GrantLevel;
import io.github.pactproject.postgresql.model.GrantTarget;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class JdbcPolicySql {
    private JdbcPolicySql() { }

    record Plan(List<String> ownership, List<String> revocations, List<String> additions,
            Map<GrantTarget, String> ownersAfterOwnership, Set<AclGrant> aclAfterOwnership,
            Set<Grant> grantsAfterRevocations, String incompleteReason) {
        static Plan incomplete(String reason) {
            return new Plan(List.of(), List.of(), List.of(), Map.of(), Set.of(), Set.of(), reason);
        }

        List<String> statements() {
            if (ownership.isEmpty() && revocations.isEmpty() && additions.isEmpty()) return List.of();
            List<String> statements = new ArrayList<>();
            statements.add(JdbcPostgreSqlClient.POLICY_SEARCH_PATH);
            statements.addAll(ownership);
            statements.addAll(revocations);
            statements.addAll(additions);
            return List.copyOf(statements);
        }
    }

    static Plan plan(Connection connection, JdbcPolicyCatalog catalog, JdbcPolicyCatalog.Materialized desired,
            List<JdbcOwnership.Resolved> ownership, Set<AclGrant> actual) throws SQLException {
        Map<GrantTarget, String> changes = catalog.projectOwners(desired.ownerships());
        var objects = catalog.objects();
        changes.entrySet().removeIf(entry -> entry.getValue().equals(objects.get(entry.getKey()).owner()));
        List<String> ownershipSql = new ArrayList<>();
        for (JdbcOwnership.Resolved owner : ownership) {
            var target = owner.desired().target();
            if (!owner.actualOwner().equals(owner.desired().role()) && !catalog.followsTableOwner(target)) {
                ownershipSql.add(JdbcOwnership.statement(owner.desired()));
            }
        }
        return planAcl(connection, desired.grants(), actual, changes, ownershipSql);
    }

    static Plan planAcl(Connection connection, Set<Grant> desired, Set<AclGrant> actual,
            Map<GrantTarget, String> changes, List<String> ownershipSql) throws SQLException {
        boolean databaseOwnerChanges = changes.keySet().stream().anyMatch(target -> target.level() == GrantLevel.DATABASE);
        Set<AclGrant> projected = new HashSet<>();
        for (AclGrant acl : actual) {
            String nextOwner = changes.get(acl.grant().target());
            if (nextOwner == null) {
                projected.add(acl);
                continue;
            }
            if (!acl.grantorIsOwner() || nextOwner.equals(acl.grant().role())) {
                return Plan.incomplete("Ownership transfer can merge or rewrite delegated ACL entries");
            }
            Grant grant = acl.granteeIsOwner()
                    ? new Grant(acl.grant().target(), nextOwner, acl.grant().privilege()) : acl.grant();
            projected.add(new AclGrant(grant, nextOwner, acl.grantable(), true, acl.granteeIsOwner()));
        }

        Set<AclGrant> remaining = new HashSet<>(projected);
        List<String> revocations = new ArrayList<>();
        for (AclGrant acl : JdbcPostgreSqlClient.revocations(projected, desired)) {
            Grant grant = acl.grant();
            GrantTarget target = grant.target();
            boolean optionOnly = desired.contains(grant);
            if (!acl.grantorIsOwner() || remaining.stream().anyMatch(other -> requiresNativeCascade(acl, other))) {
                return Plan.incomplete("Revocation requires native delegated grant or column cascade resolution");
            }
            if (target.schema() != null && target.level() != GrantLevel.SCHEMA
                    && (databaseOwnerChanges || changes.containsKey(target.pathTo(GrantLevel.SCHEMA)))) {
                return Plan.incomplete("Ownership transfer can change schema lookup privileges for an ACL grantor");
            }
            revocations.addAll(JdbcPostgreSqlClient.revokeCommands(connection, acl, optionOnly));
            remaining.remove(acl);
            if (optionOnly) remaining.add(new AclGrant(grant, acl.grantor(), false, true, false));
        }
        Set<Grant> afterRevocations = JdbcPostgreSqlClient.authoritativeGrants(remaining, desired);
        return new Plan(List.copyOf(ownershipSql), List.copyOf(revocations),
                JdbcPostgreSqlClient.grantCommands(desired, afterRevocations),
                Map.copyOf(changes), Set.copyOf(projected), Set.copyOf(afterRevocations), null);
    }

    static boolean aclMatches(Set<Grant> desired, Set<AclGrant> actual) {
        return JdbcPostgreSqlClient.revocations(actual, desired).isEmpty()
                && JdbcPostgreSqlClient.authoritativeGrants(actual, desired).containsAll(desired);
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
