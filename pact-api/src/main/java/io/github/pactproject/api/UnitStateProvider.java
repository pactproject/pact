package io.github.pactproject.api;

import io.github.pactproject.api.exception.StateProviderException;
import io.github.pactproject.spi.BackendException;
import io.github.pactproject.spi.Declaration;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.Set;

/** Managed PACT 14 source. Submit a complete list per configured instance, including final removal. */
public interface UnitStateProvider extends StateProvider, AutoCloseable {
    void startUnits(Reconciler reconciler) throws StateProviderException;
    PreviewStates previewUnits(List<java.nio.file.Path> upserts, List<String> deletes,
            Set<String> backendIds, Set<String> scopes) throws StateProviderException;
    @Override void close();

    /** Local cancellation check at unit boundaries. Never exposed to backend plugins. */
    @FunctionalInterface
    interface SnapshotCheck {
        void check() throws BackendException;
    }

    final class Superseded extends BackendException {
        public Superseded() { super("Source snapshot superseded"); }
    }

    /** An absent instance may require cleanup. A blocked one must never be treated as empty. */
    record Snapshot(Map<String, List<Declaration<PactState>>> declarations,
                    Set<String> blocked) {
        public Snapshot {
            var copy = new TreeMap<String, List<Declaration<PactState>>>();
            declarations.forEach((id, inputs) -> {
                if (inputs.isEmpty()) throw new IllegalArgumentException("Empty declaration list for " + id);
                copy.put(id, List.copyOf(inputs));
            });
            declarations = Map.copyOf(copy);
            blocked = Set.copyOf(blocked);
        }

        public static Snapshot of(PactState state, String origin) {
            var inputs = new TreeMap<String, List<Declaration<PactState>>>();
            state.byBackend().forEach((id, part) -> inputs.put(id, List.of(new Declaration<>(origin, part))));
            return new Snapshot(inputs, Set.of());
        }
    }

    record Diagnostic(String origin, String backendId, String message) {}

    /** Failed instances may have unchecked declarations. Retain their outstanding diagnostics. */
    record Report(Set<String> failed, List<Diagnostic> diagnostics) {
        public Report {
            failed = Set.copyOf(failed);
            diagnostics = List.copyOf(diagnostics);
        }
    }

    interface Reconciler {
        Set<String> backendIds();
        Set<String> resourceScopeBackends();
        Report reconcile(Snapshot snapshot, SnapshotCheck check) throws BackendException;
    }

    record PreviewStates(PactState proposed, List<SourceResource> currentResources) {
        public PreviewStates {
            currentResources = List.copyOf(currentResources);
        }
    }

    record SourceResource(String namespace, String name, String resourceVersion) {}
}
