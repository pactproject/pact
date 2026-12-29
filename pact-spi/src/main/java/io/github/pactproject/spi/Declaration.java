package io.github.pactproject.spi;

import java.util.Objects;

public record Declaration<D>(String origin, D value) {
    public Declaration {
        if (origin.isBlank()) throw new IllegalArgumentException("Missing declaration origin");
        Objects.requireNonNull(value);
    }
}
