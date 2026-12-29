package io.github.pactproject.spi;

import java.util.Objects;

/** Bump version when a persisted binding becomes incompatible. */
public record StateType<S>(int version, Class<S> type) {
    public StateType {
        if (version < 1) throw new IllegalArgumentException("Invalid state version");
        Objects.requireNonNull(type);
    }
}
