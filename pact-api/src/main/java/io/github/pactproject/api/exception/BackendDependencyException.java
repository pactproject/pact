package io.github.pactproject.api.exception;

import io.github.pactproject.api.Resource;

/** A failed dependency shared by declarations within the given target subset. */
public class BackendDependencyException extends BackendException {
    private final Resource scope;

    public BackendDependencyException(Resource scope, String message) {
        super(message);
        this.scope = scope;
    }

    public Resource scope() {
        return scope;
    }
}
