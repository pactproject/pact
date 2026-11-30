package io.github.pactproject.postgresql.compile;

import io.github.pactproject.postgresql.model.DefaultPrivilegeGrant;
import io.github.pactproject.postgresql.model.DefaultPrivilegeOverride;
import io.github.pactproject.postgresql.model.DefaultPrivilegeScope;
import io.github.pactproject.postgresql.model.Grant;
import io.github.pactproject.postgresql.model.Ownership;
import io.github.pactproject.postgresql.model.ForeignServerMapping;
import io.github.pactproject.postgresql.model.ForeignServerScope;

import java.util.Set;

public record CompiledPostgreSqlState(
        Set<Grant> grants,
        Set<DefaultPrivilegeGrant> defaultPrivileges,
        Set<DefaultPrivilegeScope> defaultPrivilegeScopes,
        Set<DefaultPrivilegeOverride> defaultPrivilegeOverrides,
        Set<Ownership> ownerships,
        Set<ForeignServerMapping> foreignServerMappings,
        Set<ForeignServerScope> foreignServerUsages,
        Set<ForeignServerScope> foreignServerScope
) {
    public CompiledPostgreSqlState {
        grants = Set.copyOf(grants);
        defaultPrivileges = Set.copyOf(defaultPrivileges);
        defaultPrivilegeScopes = Set.copyOf(defaultPrivilegeScopes);
        defaultPrivilegeOverrides = Set.copyOf(defaultPrivilegeOverrides);
        ownerships = Set.copyOf(ownerships);
        foreignServerMappings = Set.copyOf(foreignServerMappings);
        foreignServerUsages = Set.copyOf(foreignServerUsages);
        foreignServerScope = Set.copyOf(foreignServerScope);
    }
}
