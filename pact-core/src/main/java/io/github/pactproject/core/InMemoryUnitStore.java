package io.github.pactproject.core;

import io.github.pactproject.core.api.Checkpoint;
import io.github.pactproject.core.api.StoredState;
import io.github.pactproject.core.api.StoreException;
import io.github.pactproject.core.api.UnitStore;

import java.util.HashMap;
import java.util.Map;

/** Test fixture for backend contracts. Never use as durable recovery storage. */
public final class InMemoryUnitStore implements UnitStore {
    private record Key(String instance, String backend, String unit) {}
    private final Map<Key, Checkpoint> rows = new HashMap<>();
    private long revision;
    private final Map<String, Map<String, Binding>> owners = new HashMap<>();

    @Override public synchronized Map<String, Binding> bindings(String instance) {
        return Map.copyOf(owners.getOrDefault(instance, Map.of()));
    }

    @Override public synchronized void bind(String instance, String backend, Binding binding) throws StoreException {
        var index = owners.computeIfAbsent(instance, ignored -> new HashMap<>());
        if (binding.equals(index.get(backend))) return;
        if (index.containsKey(backend) || index.containsValue(binding)) throw new StoreException("Backend scope conflict");
        index.put(backend, binding);
    }

    @Override public synchronized Map<String, Checkpoint> load(String instance, String backend) {
        var result = new HashMap<String, Checkpoint>();
        rows.forEach((key, row) -> {
            if (instance.equals(key.instance()) && backend.equals(key.backend())) result.put(key.unit(), row);
        });
        return Map.copyOf(result);
    }

    @Override public synchronized long put(String instance, String backend, String unit, long expected,
                                           StoredState value) throws StoreException {
        var key = new Key(instance, backend, unit);
        var row = rows.get(key);
        var binding = bindings(instance).get(backend);
        if (binding == null || !value.backendType().equals(binding.type()) ||
                (row == null ? expected != 0 : row.revision() != expected || row.state().version() != value.version())) {
            throw new StoreException("Checkpoint conflict");
        }
        rows.put(key, new Checkpoint(++revision, value));
        return revision;
    }

    @Override public synchronized void release(String instance, String backend, String unit, long expected)
            throws StoreException {
        var key = new Key(instance, backend, unit);
        var row = rows.get(key);
        if (row == null || row.revision() != expected) throw new StoreException("Checkpoint conflict");
        rows.remove(key);
    }
}
