package io.github.pactproject.api;

import java.util.Map;

/** ServiceLoader entry point for one type of PACT 14 backend. */
public interface BackendFactory {
    String type();
    io.github.pactproject.spi.Backend<PactState> create(String id, Map<String, String> config);

    default boolean tracksEmptyTargets() { return false; }
}
