package io.github.pactproject.ranger;

import io.github.pactproject.api.BackendFactory;
import io.github.pactproject.ranger.client.RangerHttpClient;

import java.util.Map;

public final class RangerBackendFactory implements BackendFactory {
    @Override public RangerUnits create(String id, Map<String, String> config) {
        var parsed = RangerConfig.from(config);
        return new RangerUnits(id, parsed, new RangerHttpClient(parsed));
    }

    @Override
    public String type() {
        return "ranger";
    }
}
