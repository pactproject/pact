package io.github.pactproject.api;

import io.github.pactproject.api.exception.StateReconciliationException;

import java.util.Set;

public interface StateReconciler
{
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
