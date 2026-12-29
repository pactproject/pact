package io.github.pactproject.spi;

import java.util.Optional;

/** Stable keys for which the live service alone suffices to converge after interruption. */
public interface SimpleUnit extends Unit<SimpleUnit.Presence> {
    record Presence() {}

    boolean removing();
    String preview() throws BackendException;

    /** Read and validate before calling context.begin(new Presence()). */
    void synchronize(UnitContext<Presence> context) throws BackendException;

    @Override default StateType<Presence> stateType() {
        return new StateType<>(1, Presence.class);
    }

    private void checkRemoval(Optional<Presence> previous) throws BackendException {
        if (removing() && previous.isEmpty()) throw new BackendException("Unknown cleanup target");
    }

    @Override default String preview(Optional<Presence> previous) throws BackendException {
        checkRemoval(previous);
        return preview();
    }

    @Override default Optional<Presence> apply(UnitContext<Presence> context) throws BackendException {
        checkRemoval(context.previous());
        synchronize(context);
        return removing() ? Optional.empty() : Optional.of(new Presence());
    }
}
