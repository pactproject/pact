package io.github.pactproject.api;

import io.github.pactproject.api.exception.BackendException;

/** Revalidates the declarations authorizing a new write transaction. */
@FunctionalInterface
public interface WriteScopeVerifier {
    void verify() throws BackendException;
}
