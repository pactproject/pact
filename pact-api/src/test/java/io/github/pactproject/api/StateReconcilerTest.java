package io.github.pactproject.api;

import io.github.pactproject.api.exception.StateReconciliationException;
import org.junit.jupiter.api.Test;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class StateReconcilerTest {
    @Test
    void unsupportedForcedReconciliationFailsInsteadOfSilentlyUsingOrdinaryApply() {
        StateReconciler reconciler = new StateReconciler() {
            public void restoreAppliedState(PactState state) { }
            public void apply(PactState state) { fail("Ordinary apply does not establish forced semantics"); }
        };
        assertThrows(StateReconciliationException.class, () -> reconciler.reapply(PactState.empty()));
        assertThrows(StateReconciliationException.class, () -> reconciler.reconcile(
                PactState.empty(), Set.of(), Set.of("backend"), () -> {}));
    }
}
