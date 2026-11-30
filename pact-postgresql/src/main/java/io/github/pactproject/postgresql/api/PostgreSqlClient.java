package io.github.pactproject.postgresql.api;

import io.github.pactproject.postgresql.model.Grant;
import io.github.pactproject.postgresql.model.Ownership;
import io.github.pactproject.postgresql.model.DefaultPrivilegeGrant;
import io.github.pactproject.postgresql.model.DefaultPrivilegeOverride;
import io.github.pactproject.postgresql.model.DefaultPrivilegeScope;
import io.github.pactproject.postgresql.model.ForeignServerMapping;
import io.github.pactproject.postgresql.model.ForeignServerScope;
import io.github.pactproject.api.Identity;

import java.util.Set;

public interface PostgreSqlClient {
    /** Read-only validation before any identities or permissions are written. */
    default void validateReferences(Set<Grant> grants, Set<DefaultPrivilegeGrant> defaults,
            Set<Identity> identities) throws PostgreSqlClientException {
        if (!grants.isEmpty() || !defaults.isEmpty() || !identities.isEmpty()) {
            throw new PostgreSqlClientException("PostgreSQL client does not implement read-only reference validation");
        }
    }

    /** Read-only ownership validation; ensured roles may be created during apply. */
    default void validateOwnerships(Set<Ownership> desired, Set<String> ensuredRoles)
            throws PostgreSqlClientException {
        if (!desired.isEmpty()) {
            throw new PostgreSqlClientException("PostgreSQL client does not support ownership");
        }
    }

    /** Read-only validation for foreign-server references and ownership collisions. */
    default void validateForeignServerAccess(Set<ForeignServerMapping> mappings, Set<ForeignServerScope> usages,
            Set<ForeignServerScope> transitionScope, Set<Identity> identities,
            Set<ForeignServerMapping> knownOwnedMappings, ForeignServerWriteProgress progress) throws PostgreSqlClientException {
        if (!mappings.isEmpty() || !usages.isEmpty() || !transitionScope.isEmpty()) {
            throw new PostgreSqlClientException("PostgreSQL client does not support foreign-server access");
        }
    }

    /** Reconcile only the exact foreign-server/role pairs in scope. */
    default void synchronizeForeignServerAccess(Set<ForeignServerScope> transitionScope,
            Set<ForeignServerMapping> mappings, Set<ForeignServerScope> usages,
            Set<ForeignServerMapping> knownOwnedMappings, ForeignServerWriteProgress progress)
            throws PostgreSqlClientException {
        if (!transitionScope.isEmpty() || !mappings.isEmpty() || !usages.isEmpty()) {
            throw new PostgreSqlClientException("PostgreSQL client does not support foreign-server access");
        }
    }

    default void synchronize(Set<String> databases, Set<Grant> desired,
            Set<DefaultPrivilegeGrant> desiredDefaults, Set<DefaultPrivilegeScope> defaultScopes,
            Set<DefaultPrivilegeOverride> overrides, Set<Ownership> ownerships)
            throws PostgreSqlClientException {
        if (!ownerships.isEmpty()) {
            throw new PostgreSqlClientException("PostgreSQL client does not support ownership");
        }
        synchronize(databases, desired, desiredDefaults, defaultScopes, overrides);
    }

    Set<Grant> getManagedGrants(Set<String> databases)
            throws PostgreSqlClientException;

    Set<DefaultPrivilegeGrant> getManagedDefaultPrivileges(
            Set<DefaultPrivilegeScope> scopes
    ) throws PostgreSqlClientException;

    void reconcileIdentities(
            Set<Identity> previous,
            Set<Identity> desired
    ) throws PostgreSqlClientException;

    /** Reapply explicit cluster memberships without changing accounts or passwords. */
    default void restoreRoleMemberships(Set<Identity> identities) throws PostgreSqlClientException {
        if (!identities.isEmpty()) {
            throw new PostgreSqlClientException("PostgreSQL client does not support role membership restoration");
        }
    }

    void synchronize(
            Set<String> databases,
            Set<Grant> desired,
            Set<DefaultPrivilegeGrant> desiredDefaults,
            Set<DefaultPrivilegeScope> defaultScopes,
            Set<DefaultPrivilegeOverride> overrides
    )
            throws PostgreSqlClientException;
}
