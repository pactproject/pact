package io.github.pactproject.app.config;

import java.util.List;

public record PactConfig(
        StateProviderConfig stateProvider,
        List<BackendConfig> backends,
        StateStoreConfig stateStore
) {
    public PactConfig(StateProviderConfig stateProvider, List<BackendConfig> backends) {
        this(stateProvider, backends, null);
    }

    public PactConfig {
        backends = List.copyOf(backends);
    }
}
