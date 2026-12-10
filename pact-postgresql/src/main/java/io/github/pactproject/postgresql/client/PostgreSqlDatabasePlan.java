package io.github.pactproject.postgresql.client;

import io.github.pactproject.postgresql.model.Grant;
import io.github.pactproject.postgresql.model.GrantTarget;
import io.github.pactproject.postgresql.model.Ownership;

import java.util.Map;
import java.util.List;
import java.util.Set;

public record PostgreSqlDatabasePlan(String physicalScope, Map<GrantTarget, String> actualOwners,
        Set<AclGrant> actualAcl, Set<Grant> desiredGrants, Set<Ownership> desiredOwners,
        List<String> sql, String incompleteReason, boolean unchanged) {
    public PostgreSqlDatabasePlan(String physicalScope, Map<GrantTarget, String> actualOwners,
            Set<AclGrant> actualAcl, Set<Grant> desiredGrants, Set<Ownership> desiredOwners,
            List<String> sql, String incompleteReason) {
        this(physicalScope, actualOwners, actualAcl, desiredGrants, desiredOwners, sql, incompleteReason, false);
    }

    public PostgreSqlDatabasePlan(String physicalScope, Map<GrantTarget, String> actualOwners,
            Set<AclGrant> actualAcl, Set<Grant> desiredGrants, Set<Ownership> desiredOwners) {
        this(physicalScope, actualOwners, actualAcl, desiredGrants, desiredOwners, List.of(),
                "The PostgreSQL client did not provide an executable SQL plan");
    }

    public PostgreSqlDatabasePlan {
        actualOwners = Map.copyOf(actualOwners);
        actualAcl = Set.copyOf(actualAcl);
        desiredGrants = Set.copyOf(desiredGrants);
        desiredOwners = Set.copyOf(desiredOwners);
        sql = List.copyOf(sql);
    }
}
