package io.github.pactproject.app.config;

public record StateStoreConfig(String installationId, String jdbcUrl, String username, String password) {
    @Override public String toString() { return "StateStoreConfig[redacted]"; }
}
