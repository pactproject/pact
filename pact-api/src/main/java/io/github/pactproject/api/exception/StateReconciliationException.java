package io.github.pactproject.api.exception;

public class StateReconciliationException extends Exception
{
    private final String backendId;

    public StateReconciliationException(String message, Throwable cause)
    {
        this(message, cause, null);
    }

    public StateReconciliationException(String message, Throwable cause, String backendId)
    {
        super(message, cause);
        this.backendId = backendId;
    }

    public String backendId()
    {
        return backendId;
    }
}
