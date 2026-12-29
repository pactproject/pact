package io.github.pactproject.app;

import io.github.pactproject.api.PactState;
import io.github.pactproject.api.UnitStateProvider.SourceResource;
import io.github.pactproject.api.StateProvider;
import io.github.pactproject.api.UnitStateProvider;
import io.github.pactproject.core.UnitEngine;
import io.github.pactproject.app.config.PactConfig;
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

final class PreviewCommand {
    static final String USAGE = "Usage: pact-preview <config> <plugins-directory> <backend-id>"
            + " [--upsert <manifest>] [--delete <namespace/name>]";

    @FunctionalInterface
    interface Stores {
        io.github.pactproject.core.api.UnitStore open(io.github.pactproject.app.config.StateStoreConfig config)
                throws PactApplicationException;
    }

    private final Stores stores;
    PreviewCommand() { this(config -> UnitRuntime.store(config, true)); }
    PreviewCommand(Stores stores) { this.stores = stores; }

    int run(String[] args, PrintStream out, PrintStream error) {
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException failure) {
            error.println(USAGE);
            return 2;
        }

        try {
            Report report = observe(options);
            report.units().forEach((id, unit) -> {
                out.printf("=== %s / %s ===%n", report.backendId(), id);
                out.println(unit.preview().isEmpty() ? "No changes." : unit.preview());
            });
            return 0;
        } catch (PactApplicationException failure) {
            error.println(failure.getMessage());
        } catch (Exception failure) {
            // Initialization exceptions can include substituted configuration or credentials.
            error.println("PACT preview failed while initializing or closing the read-only components");
        }
        return 1;
    }

    Report observe(Options options) throws Exception {
        return observe(options, options.upserts().stream().map(Path::toString).toList());
    }

    Report observe(Options options, List<String> upsertNames) throws Exception {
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
                return plan(options, upsertNames, config, registry, provider, selected);
            } catch (io.github.pactproject.api.exception.StateProviderException failure) {
                throw new PactApplicationException("Cannot read preview source", failure);
            } finally {
                close(provider);
            }
        }
    }

    private static void close(StateProvider provider) throws Exception {
        if (provider instanceof AutoCloseable closeable) closeable.close();
    }

    private Report plan(Options options, List<String> upserts, PactConfig config, PluginRegistry registry,
                                    StateProvider provider, BackendConfig selected) throws Exception {
        var started = Instant.now();
        var store = stores.open(config.stateStore());
        var ids = new java.util.HashSet<String>();
        var scopes = new java.util.HashSet<String>();
        for (var entry : config.backends()) {
            var factory = registry.backendFactory(entry.type());
            ids.add(entry.id());
            if (factory.tracksEmptyTargets()) scopes.add(entry.id());
        }
        PactState proposed;
        List<SourceResource> resources;
        if (provider instanceof UnitStateProvider managed) {
            var states = managed.previewUnits(options.upserts(), options.deletes(), ids, scopes);
            proposed = states.proposed();
            resources = states.currentResources();
        } else {
            if (!upserts.isEmpty() || !options.deletes().isEmpty()) {
                throw new PactApplicationException("This provider does not support unit preview overlays", null);
            }
            proposed = provider.load().withoutSecrets();
            resources = List.of();
        }
        var snapshot = UnitStateProvider.Snapshot.of(proposed, "preview");
        if (!ids.containsAll(snapshot.declarations().keySet())) throw new PactApplicationException("Unknown backend in preview source", null);
        var factory = registry.backendFactory(selected.type());
        var source = new Source(config.stateProvider().type(), resources, upserts, options.deletes());
        var reports = new java.util.LinkedHashMap<String, UnitPreview>();
        var peers = new ArrayList<io.github.pactproject.spi.Backend<PactState>>();
        try {
            for (var entry : config.backends()) {
                if (entry.type().equals(selected.type())) peers.add(factory.create(entry.id(), entry.config()));
            }
            var engine = new UnitEngine(config.stateStore().installationId(), store, peers, java.util.Set.of());
            for (var result : engine.preview(selected.id(), snapshot)) {
                if (result.failure().isPresent()) {
                    throw new PactApplicationException("Cannot preview unit " + result.unitId(), null);
                }
                reports.put(result.unitId(), new UnitPreview(result.report().orElseThrow()));
            }
        } finally {
            for (var peer : peers.reversed()) peer.close();
        }
        return new Report(selected.id(), source, started.toString(), Instant.now().toString(), reports);
    }

    record UnitPreview(String preview) {}

    record Report(String backendId, Source source, String observationStartedAt, String observedAt,
            Map<String, UnitPreview> units) {}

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
