package io.github.pactproject.api;

import io.github.pactproject.api.exception.BackendException;

/** Read-only planning against the live service for one backend instance. */
public interface PreviewBackend extends Backend {
    BackendPreview preview(PactState current, PactState proposed) throws BackendException;
}
