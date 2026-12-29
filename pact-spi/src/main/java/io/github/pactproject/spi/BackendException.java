package io.github.pactproject.spi;

/** Only include diagnostics safe for the operator, including the cause chain. */
public class BackendException extends Exception {
    private final java.util.Set<String> origins;

    public BackendException(String message) {
        this(message, null);
    }

    public BackendException(String message, Throwable cause) {
        super(message, cause);
        origins = java.util.Set.of();
    }

    /** Explicitly opt into source diagnostics. Message must be safe for every named origin. */
    public static BackendException invalid(String origin, String message) {
        return new BackendException(java.util.Set.of(origin), message);
    }

    public BackendException(java.util.Set<String> origins, String message) {
        super(java.util.Objects.requireNonNull(message));
        this.origins = java.util.Set.copyOf(origins);
    }

    public java.util.Set<String> origins() { return origins; }
}
