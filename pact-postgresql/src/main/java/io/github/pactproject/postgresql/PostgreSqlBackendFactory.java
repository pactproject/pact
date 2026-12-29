package io.github.pactproject.postgresql;

import io.github.pactproject.api.BackendFactory;
import io.github.pactproject.postgresql.client.JdbcPostgreSqlClient;

import java.util.Map;

public final class PostgreSqlBackendFactory implements BackendFactory {
    @Override public boolean tracksEmptyTargets() { return true; }

    @Override public PostgreSqlUnits create(String id, Map<String, String> config) {
        return new PostgreSqlUnits(id, new JdbcPostgreSqlClient(PostgreSqlConfig.from(config)));
    }

    @Override
    public String type() {
        return "postgresql";
    }
}
