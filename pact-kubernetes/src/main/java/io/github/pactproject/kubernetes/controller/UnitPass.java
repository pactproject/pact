package io.github.pactproject.kubernetes.controller;

import io.fabric8.kubernetes.api.model.Secret;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.UnitStateProvider;
import io.github.pactproject.kubernetes.controller.DataAccessController.ResourceKey;
import io.github.pactproject.spi.BackendException;
import io.github.pactproject.spi.Declaration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/** One live snapshot. No spec, resolved Secret or success history survives the pass. */
final class UnitPass {
    private static final Logger log = LoggerFactory.getLogger(UnitPass.class);

    private final DataAccessController source;
    private final UnitStateProvider.Reconciler target;
    private final Map<String, ResourceKey> origins = new HashMap<>();
    private final Map<ResourceKey, Map<String, Set<String>>> errors = new LinkedHashMap<>();
    private final Map<String, Map<ResourceKey, PactState>> inputs = new TreeMap<>();
    private final java.util.function.BooleanSupplier current;

    UnitPass(DataAccessController source, UnitStateProvider.Reconciler target, java.util.function.BooleanSupplier current) {
        this.current = current;
        this.source = source;
        this.target = target;
    }

    private void checkSnapshot() throws UnitStateProvider.Superseded {
        if (!current.getAsBoolean()) throw new UnitStateProvider.Superseded();
    }

    private void error(ResourceKey key, String backend, String message) {
        errors.get(key).computeIfAbsent(backend, ignored -> new TreeSet<>()).add(message);
    }

    private void blockSnapshot(ResourceKey key, String reason) {
        String message = reason + ". Reconciliation blocked for all backends. Correct this DataAccess to resume.";
        error(key, "", message);
        log.error("phase=unit_source result=blocked scope=all_backends dataAccess={} reason={}", origin(key), reason);
    }

    private final Map<ResourceKey, String> versions = new HashMap<>();

    Map<ResourceKey, String> secretVersions() { return Map.copyOf(versions); }

    boolean run() throws UnitStateProvider.Superseded {
        var listed = source.unitResources();
        boolean invalid = false;
        for (var entry : listed.entrySet()) {
            if (source.isDeleting(entry.getValue())) continue;
            var key = entry.getKey();
            errors.put(key, new TreeMap<>());
            origins.put(origin(key), key);
            try {
                var parts = source.compileUnitResource(entry.getValue(), target).byBackend();
                if (!target.backendIds().containsAll(parts.keySet())) {
                    blockSnapshot(key, "Unknown backend in spec");
                    invalid = true;
                    continue;
                }
                parts.forEach((id, state) -> inputs.computeIfAbsent(id, ignored -> new LinkedHashMap<>()).put(key, state));
            } catch (IllegalArgumentException failure) {
                blockSnapshot(key, "Invalid DataAccess spec");
                invalid = true;
            }
        }

        // An unroutable declaration could conceal the last reference to any managed target.
        var failed = new HashSet<String>();
        if (!invalid) {
            var declarations = new TreeMap<String, List<Declaration<PactState>>>();
            var secrets = new HashMap<String, Secret>();
            for (var entry : inputs.entrySet()) {
                checkSnapshot();
                var id = entry.getKey();
                var resolved = resolve(id, entry.getValue(), secrets);
                if (resolved.isEmpty()) failed.add(id);
                else declarations.put(id, resolved);
            }
            secrets.forEach((name, secret) -> {
                var parts = name.split("/", 2);
                var metadata = secret.getMetadata();
                if (metadata != null && metadata.getResourceVersion() != null)
                    versions.put(new ResourceKey(parts[0], parts[1]), metadata.getResourceVersion());
            });
            secrets.clear();
            var snapshot = new UnitStateProvider.Snapshot(declarations, failed);
            try {
                var report = target.reconcile(snapshot, this::checkSnapshot);
                failed.addAll(report.failed());
                for (var issue : report.diagnostics()) {
                    var key = origins.get(issue.origin());
                    if (key != null) error(key, issue.backendId(), issue.message());
                }
            } catch (UnitStateProvider.Superseded cancelled) {
                throw cancelled;
            } catch (BackendException failure) {
                log.error("phase=unit_source result=failed exception={}", failure.getClass().getName());
                return true;
            }
        }
        boolean statusFailed = false;
        for (var entry : errors.entrySet()) {
            checkSnapshot();
            var key = entry.getKey();
            var unchecked = new HashSet<String>();
            for (var id : failed) {
                if (inputs.containsKey(id) && inputs.get(id).containsKey(key)) unchecked.add(id);
            }
            if (!source.publishUnitStatus(key, listed.get(key), entry.getValue(), unchecked, invalid)) statusFailed = true;
        }
        return statusFailed || !failed.isEmpty();
    }

    private static String origin(ResourceKey key) {
        return key.namespace() + "/" + key.name();
    }

    private List<Declaration<PactState>> resolve(String id, Map<ResourceKey, PactState> states,
                                                   Map<String, Secret> secrets) {
        var owners = new HashMap<String, ResourceKey>();
        var declarations = new ArrayList<Declaration<PactState>>();
        boolean valid = true;
        for (var entry : states.entrySet()) {
            var key = entry.getKey();
            for (var identity : entry.getValue().identities()) {
                var previous = owners.putIfAbsent(identity.principal(), key);
                if (previous != null) {
                    var message = "Duplicate identity owner in spec.identities";
                    error(previous, id, message);
                    error(key, id, message);
                    valid = false;
                }
            }
            try {
                var resolved = source.resolveCredentials(entry.getValue(), key.namespace(), secrets);
                declarations.add(new Declaration<>(origin(key), resolved));
            } catch (IllegalArgumentException invalid) {
                error(key, id, "Cannot resolve spec.identities password Secret");
                valid = false;
            }
        }
        return valid ? declarations : List.of();
    }
}
