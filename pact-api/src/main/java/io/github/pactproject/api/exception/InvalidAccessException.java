package io.github.pactproject.api.exception;

import io.github.pactproject.api.Access;

import java.util.Map;

/** Read-only preparation identified invalid individual access declarations. */
public final class InvalidAccessException extends ValidationException {
    private final Map<Access, String> errors;

    public InvalidAccessException(Map<Access, String> errors, ValidationException cause) {
        super(cause.getMessage(), cause);
        this.errors = Map.copyOf(errors);
    }

    public Map<Access, String> errors() {
        return errors;
    }
}
