package io.github.pactproject.core.api;

/** Versioned, secret-free plugin payload. Its JSON structure belongs to the plugin. */
public record StoredState(String backendType, int version, String json) {
    public StoredState {
        if (backendType.isBlank() || version < 1 || json.isBlank()) {
            throw new IllegalArgumentException("Invalid state envelope");
        }
    }

    @Override public String toString() {
        return "StoredState[backendType=" + backendType + ", version=" + version + "]";
    }
}
