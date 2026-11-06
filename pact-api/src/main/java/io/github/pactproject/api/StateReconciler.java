package io.github.pactproject.api;

import io.github.pactproject.api.exception.StateReconciliationException;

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
}
