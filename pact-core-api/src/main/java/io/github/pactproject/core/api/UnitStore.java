package io.github.pactproject.core.api;

import java.util.Map;

/** One writer per instance. All mutations are durable compare-and-set operations.
 * Zero means absent. Revisions must not repeat after a key is released and re-created.
 * A failed load never means an empty namespace. */
public interface UnitStore {
    record Binding(String type, String scope) {
        public Binding {
            if (type.isBlank() || scope.isBlank()) throw new IllegalArgumentException("Invalid backend binding");
        }
    }

    Map<String, Binding> bindings(String instanceId) throws StoreException;
    void bind(String instanceId, String backendId, Binding binding) throws StoreException;
    Map<String, Checkpoint> load(String instanceId, String backendId) throws StoreException;
    long put(String instanceId, String backendId, String unitId, long expectedRevision,
             StoredState state) throws StoreException;
    void release(String instanceId, String backendId, String unitId, long revision) throws StoreException;
}
