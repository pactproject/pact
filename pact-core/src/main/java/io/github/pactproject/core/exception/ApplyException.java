package io.github.pactproject.core.exception;

public class ApplyException extends CoreException {
    public ApplyException(String message) {
        super(message);
    }

    public ApplyException(String message, Throwable cause) {
        super(message, cause);
    }

    public ApplyException(String message, Throwable cause, String backendId) {
        super(message, cause, backendId);
    }
}
