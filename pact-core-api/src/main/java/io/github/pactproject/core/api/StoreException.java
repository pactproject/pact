package io.github.pactproject.core.api;

/** The message must be safe for operator logs. Keep raw driver diagnostics out of it. */
public class StoreException extends Exception {
    public StoreException(String message) {
        super(message);
    }

    public StoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
