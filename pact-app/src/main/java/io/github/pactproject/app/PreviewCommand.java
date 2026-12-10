package io.github.pactproject.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.github.pactproject.api.BackendPreview;
import io.github.pactproject.api.DiagnosticSanitizer;
import io.github.pactproject.api.ManagedStateProvider;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.PreviewBackend;
import io.github.pactproject.api.PreviewStateProvider;
import io.github.pactproject.api.PreviewStateProvider.SourceResource;
import io.github.pactproject.api.StateProvider;
import io.github.pactproject.api.exception.BackendException;
import io.github.pactproject.api.exception.StateProviderException;
import io.github.pactproject.app.config.BackendConfig;
import io.github.pactproject.app.config.PactConfigLoader;
import io.github.pactproject.app.config.PactConfigValidator;
import io.github.pactproject.app.plugin.PluginLoader;
import io.github.pactproject.app.plugin.PluginRegistry;

import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

final class PreviewCommand {
    static final String USAGE = "Usage: pact-preview <config> <plugins-directory> <backend-id>"
            + " [--upsert <manifest>] [--delete <namespace/name>]";

    private PreviewCommand() {}

    static int run(String[] args, PrintStream out, PrintStream error) {
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException failure) {
            error.println(USAGE);
            return 2;
        }

        try {
            Report report = observe(options);
            var mapper = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
            out.println(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(report));
            return report.complete() ? 0 : 1;
        } catch (PactApplicationException failure) {
            error.println(failure.getMessage());
        } catch (Exception failure) {
            // Initialization exceptions can include substituted configuration or credentials.
            error.println("PACT preview failed while initializing or closing the read-only components");
        }
        return 1;
    }

    static Report observe(Options options) throws Exception {
        return observe(options, options.upserts().stream().map(Path::toString).toList());
    }

    static Report observe(Options options, List<String> upsertNames) throws Exception {
        var config = new PactConfigLoader().load(options.config());
        new PactConfigValidator().validate(config);
        var selected = config.backends().stream()
                .filter(backend -> backend.id().equals(options.backendId()))
                .findFirst()
                .orElseThrow(() -> new PactApplicationException("Preview backend ID is not configured", null));
        try (var plugins = new PluginLoader().load(options.pluginsDirectory())) {
            var registry = new PluginRegistry(plugins);
            var providerConfig = config.stateProvider();
            var provider = registry.stateProviderFactory(providerConfig.type()).create(providerConfig.config());
            try {
                if (!(provider instanceof PreviewStateProvider previewProvider)) {
                    throw new PactApplicationException("Configured state provider does not support preview", null);
                }
                var backendFactory = registry.backendFactory(selected.type());
                try (var backend = backendFactory.create(selected.id(), selected.config())) {
                    if (!(backend instanceof PreviewBackend previewBackend)) {
                        throw new PactApplicationException("Selected backend does not support preview", null);
                    }
                    return plan(options, upsertNames, providerConfig.type(), previewProvider, selected, previewBackend);
                }
            } finally {
                close(provider);
            }
        }
    }

    private static void close(StateProvider provider) {
        if (provider instanceof ManagedStateProvider managed) {
            managed.close();
        }
    }

    private static Report plan(Options options, List<String> upsertNames, String providerType, PreviewStateProvider provider,
            BackendConfig selected, PreviewBackend backend) throws PactApplicationException {
        var started = Instant.now();
        PreviewStateProvider.PreviewStates states;
        try {
            states = provider.preview(options.upserts(), options.deletes());
        } catch (StateProviderException failure) {
            // A parser or provider exception can embed manifest content or a Secret response.
            throw new PactApplicationException("Could not read and compile the current and proposed declarations", null);
        }
        BackendPreview result;
        try {
            result = backend.preview(backendState(states.current(), selected.id()),
                    backendState(states.proposed(), selected.id()));
        } catch (BackendException failure) {
            var secrets = selected.config().values().toArray(String[]::new);
            throw new PactApplicationException("Could not preview backend: "
                    + DiagnosticSanitizer.redact(failure.getMessage(), secrets), null);
        }
        var complete = result.incompleteReasons().isEmpty();
        var source = new Source(providerType, states.currentResources(),
                upsertNames, options.deletes());
        return new Report(selected.id(), source, started.toString(), Instant.now().toString(),
                result.actual(), result.desired(), complete ? result.sql() : List.of(),
                complete, result.incompleteReasons());
    }

    static PactState backendState(PactState state, String backendId) {
        return new PactState(
                state.accesses().stream().filter(access -> access.resource().backendId().equals(backendId))
                        .collect(Collectors.toUnmodifiableSet()),
                state.identities().stream().filter(identity -> identity.backendId().equals(backendId))
                        .map(identity -> identity.withoutPassword()).collect(Collectors.toUnmodifiableSet()),
                state.resourceScopes().stream().filter(resource -> resource.backendId().equals(backendId))
                        .collect(Collectors.toUnmodifiableSet()));
    }

    record Report(String backendId, Source source, String observationStartedAt, String observedAt,
            Map<String, ?> actual, Map<String, ?> desired,
            List<BackendPreview.SqlStatement> sql, boolean complete, List<String> incompleteReasons) {}

    private record Source(String provider, List<SourceResource> currentResources,
            List<String> upserts, List<String> deletes) {}

    record Options(Path config, Path pluginsDirectory, String backendId, List<Path> upserts, List<String> deletes) {
        static Options parse(String[] args) {
            if (args.length < 3 || (args.length - 3) % 2 != 0 || args[2].isBlank()) {
                throw new IllegalArgumentException(USAGE);
            }
            var upserts = new ArrayList<Path>();
            var deletes = new ArrayList<String>();
            for (int i = 3; i < args.length; i += 2) {
                String value = args[i + 1];
                if (value.isBlank() || value.startsWith("--")) {
                    throw new IllegalArgumentException(USAGE);
                }
                switch (args[i]) {
                    case "--upsert" -> upserts.add(Path.of(value));
                    case "--delete" -> {
                        if (!value.matches("[^/]+/[^/]+")) {
                            throw new IllegalArgumentException(USAGE);
                        }
                        deletes.add(value);
                    }
                    default -> throw new IllegalArgumentException(USAGE);
                }
            }
            return new Options(Path.of(args[0]), Path.of(args[1]), args[2], List.copyOf(upserts),
                    List.copyOf(deletes));
        }
    }
}
