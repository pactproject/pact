package io.github.pactproject.postgresql.api;

import io.github.pactproject.postgresql.model.Grant;
import io.github.pactproject.postgresql.model.Ownership;
import io.github.pactproject.postgresql.model.DefaultPrivilegeGrant;
import io.github.pactproject.postgresql.model.DefaultPrivilegeOverride;
import io.github.pactproject.postgresql.model.DefaultPrivilegeScope;
import io.github.pactproject.postgresql.model.ForeignDataWrapperScope;
import io.github.pactproject.postgresql.model.ForeignServerScope;
import io.github.pactproject.api.Identity;
import io.github.pactproject.api.WriteScopeVerifier;
import io.github.pactproject.api.exception.BackendException;
import io.github.pactproject.postgresql.client.PostgreSqlDatabasePlan;
import io.github.pactproject.postgresql.compile.PostgreSqlPolicy;

import java.util.List;
import java.util.Map;
import java.util.Set;

public interface PostgreSqlClient {
    default java.util.Map<String, io.github.pactproject.postgresql.client.PostgreSqlDatabasePlan> planPolicy(
            io.github.pactproject.postgresql.compile.PostgreSqlPolicy policy, Set<Identity> identities)
            throws PostgreSqlClientException {
        throw new PostgreSqlClientException("PostgreSQL client does not support policy planning");
    }

    record PolicyPreview(Map<String, PostgreSqlDatabasePlan> databases,
            Map<String, Boolean> roleLoginAttributes, List<String> incompleteReasons) {
        public PolicyPreview {
            databases = Map.copyOf(databases);
            roleLoginAttributes = Map.copyOf(roleLoginAttributes);
            incompleteReasons = List.copyOf(incompleteReasons);
        }
    }

    default PolicyPreview previewPolicy(PostgreSqlPolicy policy, Set<Identity> previous, Set<Identity> identities)
            throws PostgreSqlClientException {
        return new PolicyPreview(planPolicy(policy, identities), Map.of(), identities.isEmpty() ? List.of()
                : List.of("The PostgreSQL client did not verify identity or role membership effects"));
    }

    default void synchronizePolicyDatabase(String database,
            java.util.List<io.github.pactproject.postgresql.compile.PostgreSqlPolicy.Rule> rules,
            String physicalScope, io.github.pactproject.api.WriteScopeVerifier verifier)
            throws PostgreSqlClientException, io.github.pactproject.api.exception.BackendException {
        throw new PostgreSqlClientException("PostgreSQL client does not support policy synchronization");
    }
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

    /** Read-only validation for foreign-server and foreign-data-wrapper USAGE references. */
    default void validateForeignServerAccess(Set<ForeignServerScope> usages,
            Set<ForeignServerScope> transitionScope, Set<ForeignDataWrapperScope> wrapperUsages,
            Set<ForeignDataWrapperScope> wrapperScope, Set<Identity> identities,
            ForeignServerWriteProgress progress) throws PostgreSqlClientException {
        if (!usages.isEmpty() || !transitionScope.isEmpty() || !wrapperUsages.isEmpty() || !wrapperScope.isEmpty()) {
            throw new PostgreSqlClientException("PostgreSQL client does not support foreign-server access");
        }
    }

    /** Reconcile only the exact foreign-server and foreign-data-wrapper/role pairs in scope. */
    default void synchronizeForeignServerAccess(Set<ForeignServerScope> transitionScope,
            Set<ForeignServerScope> usages, Set<ForeignDataWrapperScope> wrapperScope,
            Set<ForeignDataWrapperScope> wrapperUsages, ForeignServerWriteProgress progress)
            throws PostgreSqlClientException {
        if (!transitionScope.isEmpty() || !usages.isEmpty() || !wrapperScope.isEmpty() || !wrapperUsages.isEmpty()) {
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

    /** Returns true when identity writes ran or the client cannot prove otherwise. */
    default boolean reconcileIdentities(Set<Identity> previous, Set<Identity> desired, WriteScopeVerifier verifier)
            throws PostgreSqlClientException, BackendException {
        verifier.verify();
        reconcileIdentities(previous, desired);
        return true;
    }

    /** Reapply explicit cluster memberships without changing accounts or passwords. */
    default void restoreRoleMemberships(Set<Identity> identities) throws PostgreSqlClientException {
        if (!identities.isEmpty()) {
            throw new PostgreSqlClientException("PostgreSQL client does not support role membership restoration");
        }
    }

    default void restoreRoleMemberships(Set<Identity> identities, WriteScopeVerifier verifier)
            throws PostgreSqlClientException, BackendException {
        restoreRoleMemberships(identities);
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
