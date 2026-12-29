package io.github.pactproject.spi;

import java.util.Optional;

/** Valid only inside one apply call. Validate first, then begin once before any external write.
 * Saving the checkpoint accepts cleanup authority even if the first write never happens.
 * After begin returns the unit finishes even when a newer source snapshot arrives. */
public interface UnitContext<S> {
    Optional<S> previous();
    void begin(S state) throws BackendException;
}
