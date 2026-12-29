package io.github.pactproject.spi;

import java.util.Optional;

/** One target in one pass. Only apply may mutate the service. */
public interface Unit<S> {
    StateType<S> stateType();

    /** Read-only, secret-free text for the operator. Empty means nothing to report. */
    String preview(Optional<S> previous) throws BackendException;

    /** Return the verified checkpoint. Empty releases the unit only after verified cleanup. */
    Optional<S> apply(UnitContext<S> context) throws BackendException;
}
