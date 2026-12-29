package io.github.pactproject.spi;

import java.util.Set;

/** Read-only registration for one complete source snapshot. Registration never executes a unit. */
public interface Reconciliation {
    Set<String> previousUnits();

    /** Register each target once. Each unit validates its own input before begin. */
    <S> void unit(String id, Unit<S> unit) throws BackendException;
}
