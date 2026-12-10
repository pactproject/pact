package io.github.pactproject.api;

import io.github.pactproject.api.exception.StateProviderException;

import java.nio.file.Path;
import java.util.List;

/** Builds complete current and proposed declarations without starting reconciliation. */
public interface PreviewStateProvider extends StateProvider {
    PreviewStates preview(List<Path> upserts, List<String> deletes) throws StateProviderException;

    record PreviewStates(PactState current, PactState proposed, List<SourceResource> currentResources) {
        public PreviewStates {
            currentResources = List.copyOf(currentResources);
        }

        public PreviewStates(PactState current, PactState proposed) {
            this(current, proposed, List.of());
        }
    }

    record SourceResource(String namespace, String name, String resourceVersion) {}
}
