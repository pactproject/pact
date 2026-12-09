package io.github.pactproject.postgresql.compile;

import io.github.pactproject.postgresql.model.DefaultPrivilegeGrant;
import io.github.pactproject.postgresql.model.DefaultPrivilegeOverride;
import io.github.pactproject.postgresql.model.DefaultPrivilegeScope;
import io.github.pactproject.postgresql.model.Grant;
import io.github.pactproject.postgresql.model.Ownership;
import io.github.pactproject.postgresql.model.ForeignServerScope;
import io.github.pactproject.postgresql.model.ForeignDataWrapperScope;

import java.util.Set;

public record CompiledPostgreSqlState(
        Set<Grant> grants,
        Set<DefaultPrivilegeGrant> defaultPrivileges,
        Set<DefaultPrivilegeScope> defaultPrivilegeScopes,
        Set<DefaultPrivilegeOverride> defaultPrivilegeOverrides,
        Set<Ownership> ownerships,
        Set<ForeignServerScope> foreignServerUsages,
        Set<ForeignServerScope> foreignServerScope,
        Set<ForeignDataWrapperScope> foreignDataWrapperUsages
) {
    public CompiledPostgreSqlState {
        grants = Set.copyOf(grants);
        defaultPrivileges = Set.copyOf(defaultPrivileges);
        defaultPrivilegeScopes = Set.copyOf(defaultPrivilegeScopes);
        defaultPrivilegeOverrides = Set.copyOf(defaultPrivilegeOverrides);
        ownerships = Set.copyOf(ownerships);
        foreignServerUsages = Set.copyOf(foreignServerUsages);
        foreignServerScope = Set.copyOf(foreignServerScope);
        foreignDataWrapperUsages = Set.copyOf(foreignDataWrapperUsages);
    }
}
