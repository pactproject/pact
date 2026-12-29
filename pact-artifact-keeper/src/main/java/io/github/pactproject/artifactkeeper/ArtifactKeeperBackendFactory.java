package io.github.pactproject.artifactkeeper;

import io.github.pactproject.api.PactState;
import io.github.pactproject.api.BackendFactory;
import io.github.pactproject.artifactkeeper.client.ArtifactKeeperHttpClient;

import java.util.Map;

public final class ArtifactKeeperBackendFactory
        implements BackendFactory
{
    @Override
    public io.github.pactproject.spi.Backend<PactState> create(String id, Map<String, String> config) {
        var settings = ArtifactKeeperConfig.from(config);
        var client = new ArtifactKeeperHttpClient(settings);
        try {
            return new ArtifactKeeperUnits(id, settings, client);
        } catch (RuntimeException failure) {
            client.close();
            throw failure;
        }
    }

    @Override
    public String type()
    {
        return "artifact-keeper";
    }
}
