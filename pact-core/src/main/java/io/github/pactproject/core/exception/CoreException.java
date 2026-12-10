package io.github.pactproject.core.exception;

public class CoreException extends Exception {
    private final String backendId;

    public CoreException(String message) {
        this(message, null);
    }

    public CoreException(String message, Throwable cause) {
        this(message, cause, null);
    }

    protected CoreException(String message, Throwable cause, String backendId) {
        super(message, cause);
        this.backendId = backendId;
    }

    public String backendId() {
        return backendId;
    }
}
