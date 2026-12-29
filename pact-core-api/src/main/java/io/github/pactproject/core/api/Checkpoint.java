package io.github.pactproject.core.api;

import java.util.Objects;

public record Checkpoint(long revision, StoredState state) {
    public Checkpoint {
        if (revision <= 0) throw new IllegalArgumentException("Invalid checkpoint");
        Objects.requireNonNull(state);
    }
}
