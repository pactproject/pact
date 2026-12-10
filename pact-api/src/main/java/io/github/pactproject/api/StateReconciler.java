package io.github.pactproject.api;

import io.github.pactproject.api.exception.StateReconciliationException;

import java.util.Set;
import java.util.Map;

public interface StateReconciler
{
    default Set<String> configuredBackendIds() {
        return Set.of();
    }

    default Set<String> currentSourceBackends() {
        return Set.of();
    }

    default Map<String, String> appliedStateFormats() {
        return Map.of();
    }

    default PactState restoreAppliedSnapshot(String backendId, PactState snapshot, String format)
            throws StateReconciliationException
    {
        return snapshot;
    }

    default void reconcile(PactState desiredState, Set<String> deferredBackends, boolean force,
            WriteScopeVerifier verifier) throws StateReconciliationException
    {
        reconcile(desiredState, deferredBackends, force);
    }

    /** Bypass equality for the specified participating backend IDs. Other changes still reconcile. */
    default void reconcile(PactState desiredState, Set<String> deferredBackends, Set<String> forcedBackends,
            WriteScopeVerifier verifier) throws StateReconciliationException
    {
        if (!forcedBackends.isEmpty()) {
            throw new StateReconciliationException("Selective forced reconciliation is not supported", null);
        }
        reconcile(desiredState, deferredBackends, false, verifier);
    }
    void restoreAppliedState(PactState state)
            throws StateReconciliationException;

    void apply(PactState desiredState)
            throws StateReconciliationException;

    /** Reconcile current source state even when its declaration is unchanged. */
    default void reapply(PactState desiredState)
            throws StateReconciliationException
    {
        throw new StateReconciliationException("Forced reconciliation is not supported by this reconciler", null);
    }

    /** Preserve the agreed state and pending recovery of deferred backend instances. */
    default void reconcile(PactState desiredState, Set<String> deferredBackends, boolean force)
            throws StateReconciliationException
    {
        if (!deferredBackends.isEmpty()) {
            throw new StateReconciliationException("Deferring backend reconciliation is not supported", null);
        }
        if (force) {
            reapply(desiredState);
        } else {
            apply(desiredState);
        }
    }
}
