package io.github.pactproject.postgresql.client;

import io.github.pactproject.postgresql.model.Grant;
import io.github.pactproject.postgresql.model.DefaultPrivilegeGrant;
import io.github.pactproject.postgresql.policy.AclPolicy;
import io.github.pactproject.postgresql.model.GrantTarget;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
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
            return statements(List.of());
        }

        List<String> statements(List<String> defaults) {
            if (ownership.isEmpty() && revocations.isEmpty() && additions.isEmpty() && defaults.isEmpty()) return List.of();
            List<String> statements = new ArrayList<>();
            statements.add(JdbcPostgreSqlClient.POLICY_SEARCH_PATH);
            statements.addAll(ownership);
            statements.addAll(revocations);
            statements.addAll(additions);
            statements.addAll(defaults);
            return List.copyOf(statements);
        }
    }

    static List<String> defaults(Set<DefaultPrivilegeGrant> desired, Set<AclDefaultPrivilege> actual) throws SQLException {
        var commands = new ArrayList<String>();
        var missing = new java.util.HashSet<>(desired);
        for (var entry : actual.stream().sorted(java.util.Comparator.comparing(AclDefaultPrivilege::toString)).toList()) {
            if (entry.granteeIsOwner()) continue;
            var grant = entry.grant();
            missing.remove(grant);
            boolean keep = desired.contains(grant);
            if (keep && !entry.grantable()) continue;
            commands.add("SET LOCAL ROLE " + JdbcPostgreSqlClient.quoteIdentifier(entry.grantor()));
            commands.add(JdbcPostgreSqlClient.defaultPrivilegeStatement("REVOKE", grant, keep));
            commands.add("SET LOCAL ROLE NONE");
        }
        for (var grant : missing.stream().sorted(java.util.Comparator.comparing(DefaultPrivilegeGrant::toString)).toList()) {
            if (grant.scope().creator().equals(grant.role())) {
                throw new SQLException("Creator's own default privileges are outside managed scope");
            }
            commands.add(JdbcPostgreSqlClient.defaultPrivilegeStatement("GRANT", grant, false));
        }
        return List.copyOf(commands);
    }

    static Plan plan(Connection connection, JdbcPolicyCatalog catalog, JdbcPolicyCatalog.Materialized desired,
            List<JdbcOwnership.Resolved> ownership, Set<AclGrant> actual) throws SQLException {
        Map<GrantTarget, String> changes = catalog.projectOwners(desired.ownerships());
        var objects = catalog.objects();
        changes.entrySet().removeIf(entry -> entry.getValue().equals(objects.get(entry.getKey()).owner()));
        return planAcl(connection, desired.grants(), actual, changes, ownershipCommands(catalog, ownership));
    }

    static List<String> ownershipCommands(JdbcPolicyCatalog catalog, List<JdbcOwnership.Resolved> ownership) {
        List<String> ownershipSql = new ArrayList<>();
        for (JdbcOwnership.Resolved owner : ownership) {
            var target = owner.desired().target();
            if (!owner.actualOwner().equals(owner.desired().role()) && !catalog.followsTableOwner(target)) {
                ownershipSql.add(JdbcOwnership.statement(owner.desired()));
            }
        }
        return List.copyOf(ownershipSql);
    }

    static Plan planAcl(Connection connection, Set<Grant> desired, Set<AclGrant> actual,
            Map<GrantTarget, String> changes, List<String> ownershipSql) throws SQLException {
        var projection = AclPolicy.project(desired, actual, changes);
        if (projection.incompleteReason() != null) return Plan.incomplete(projection.incompleteReason());
        return new Plan(List.copyOf(ownershipSql), JdbcPostgreSqlClient.revokeCommands(connection, projection.revocations()),
                JdbcPostgreSqlClient.grantCommands(desired, projection.grantsAfterRevocations()),
                Map.copyOf(changes), projection.aclAfterOwnership(), projection.grantsAfterRevocations(), null);
    }
}
