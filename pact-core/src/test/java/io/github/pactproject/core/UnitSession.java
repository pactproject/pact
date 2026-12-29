package io.github.pactproject.core;

import io.github.pactproject.api.PactState;
import io.github.pactproject.core.api.StoreException;
import io.github.pactproject.spi.Backend;
import io.github.pactproject.spi.BackendException;
import io.github.pactproject.spi.Declaration;

import java.util.List;

/** Single-backend test fixture with real checkpoint handling across passes. */
public final class UnitSession implements AutoCloseable {
    private final Backend<PactState> backend;
    private final UnitEngine engine = new UnitEngine("test", new InMemoryUnitStore());

    public UnitSession(Backend<PactState> backend) {
        this.backend = backend;
    }

    private List<Declaration<PactState>> input(PactState state) {
        return state.equals(PactState.empty()) ? List.of() : List.of(new Declaration<>("source", state));
    }

    public void apply(PactState state) throws BackendException, StoreException {
        check(engine.reconcile(backend, input(state), () -> {}));
    }

    public List<String> preview(PactState state) throws BackendException, StoreException {
        var results = engine.preview(backend, input(state));
        check(results);
        return results.stream().flatMap(result -> result.report().orElseThrow().lines()).toList();
    }

    private static void check(List<UnitEngine.Result> results) throws BackendException {
        for (var result : results) {
            if (result.failure().isPresent()) throw result.failure().get();
        }
    }

    @Override public void close() throws BackendException { backend.close(); }
}
