package io.github.pactproject.core;

import io.github.pactproject.core.api.StoreException;
import io.github.pactproject.core.api.UnitStore;
import io.github.pactproject.core.api.UnitStore.Binding;
import io.github.pactproject.spi.*;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.DiagnosticSanitizer;
import io.github.pactproject.api.UnitStateProvider.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/** One serial writer per installation. The caller supplies a complete backend aggregate. */
public final class UnitEngine implements Reconciler {
    public enum Status { APPLIED, RELEASED, FAILED, PREVIEW }
    public record Result(String unitId, Status status, Optional<String> report, Optional<BackendException> failure) {
        private Result(String id, Status status) {
            this(id, status, Optional.empty(), Optional.empty());
        }

        private static Result failed(String id, BackendException failure) {
            return new Result(id, Status.FAILED, Optional.empty(), Optional.of(failure));
        }
    }

    private record Loaded<S>(String id, Unit<S> unit, Optional<S> state, long revision) {}

    private static final Logger log = LoggerFactory.getLogger(UnitEngine.class);
    private final String instanceId;
    private final UnitStore store;
    private final UnitStateCodec codec = new UnitStateCodec();

    private final Map<String, Backend<PactState>> backends;
    private final Set<String> resourceScopes;

    public UnitEngine(String instanceId, UnitStore store) {
        this(instanceId, store, List.of(), Set.of());
    }

    public UnitEngine(String instanceId, UnitStore store, Collection<? extends Backend<PactState>> instances,
                      Set<String> resourceScopes) {
        var index = new TreeMap<String, Backend<PactState>>();
        for (var backend : instances) {
            if (index.putIfAbsent(backend.id(), backend) != null)
                throw new IllegalArgumentException("Duplicate backend ID " + backend.id());
        }
        backends = Collections.unmodifiableMap(index);
        this.resourceScopes = Set.copyOf(resourceScopes);
        if (!index.keySet().containsAll(resourceScopes)) throw new IllegalArgumentException("Unknown resource scope backend");
        if (instanceId.isBlank()) throw new IllegalArgumentException("Blank installation ID");
        this.instanceId = instanceId;
        this.store = Objects.requireNonNull(store);
    }

    @Override public Set<String> backendIds() { return backends.keySet(); }
    @Override public Set<String> resourceScopeBackends() { return resourceScopes; }

    @Override public synchronized Report reconcile(Snapshot snapshot, SnapshotCheck check) throws BackendException {
        var active = new HashSet<>(snapshot.declarations().keySet());
        active.addAll(snapshot.blocked());
        if (!backendIds().containsAll(active))
            throw new BackendException("Unknown backend in snapshot");
        check.check();
        var scopes = checkScopes(active);
        var failed = new TreeSet<>(snapshot.blocked());
        failed.addAll(scopes.problems().keySet());
        scopes.problems().forEach((id, reason) -> log.error("backend={} phase=scope result=failed reason={}", id, reason));
        var diagnostics = new ArrayList<Diagnostic>();
        var pending = backendIds().stream().filter(scopes.checked()::containsKey).iterator();
        while (pending.hasNext()) {
            var id = pending.next();
            var binding = scopes.checked().get(id);
            if (failed.contains(id)) continue;
            check.check();
            var inputs = snapshot.declarations().getOrDefault(id, List.of());
            try {
                var results = reconcile(backends.get(id), inputs, check, binding);
                for (var result : results) {
                    if (result.failure().isEmpty()) continue;
                    failed.add(id);
                    diagnose(id, inputs, result.failure().get(), diagnostics);
                }
            } catch (Superseded cancelled) {
                throw cancelled;
            } catch (BackendException failure) {
                failed.add(id);
                diagnose(id, inputs, failure, diagnostics);
            } catch (StoreException failure) {
                failed.add(id);
                pending.forEachRemaining(failed::add);
                break;
            } catch (RuntimeException failure) {
                failed.add(id); // The per-backend attempt has already logged the failure.
            }
        }
        return new Report(failed, diagnostics);
    }

    private static void diagnose(String id, List<Declaration<PactState>> inputs, BackendException failure,
                                 List<Diagnostic> diagnostics) {
        if (failure.origins().isEmpty()) return;
        for (var input : inputs) {
            if (failure.origins().contains(input.origin()))
                diagnostics.add(new Diagnostic(input.origin(), id, DiagnosticSanitizer.redact(failure.getMessage())));
        }
    }

    /** Preview compares all participating peers, but only loads units of the selected instance. */
    public synchronized List<Result> preview(String id, Snapshot snapshot) throws BackendException, StoreException {
        if (!backends.containsKey(id) || snapshot.blocked().contains(id)) throw new BackendException("Invalid preview backend");
        var active = new HashSet<>(snapshot.declarations().keySet());
        active.addAll(snapshot.blocked());
        var scopes = checkScopes(active);
        if (scopes.problems().containsKey(id)) throw new BackendException(scopes.problems().get(id));
        if (!scopes.checked().containsKey(id)) return List.of();
        return preview(backends.get(id), snapshot.declarations().getOrDefault(id, List.of()), scopes.checked().get(id));
    }

    public synchronized <D> List<Result> preview(Backend<D> backend, List<Declaration<D>> declarations)
            throws StoreException, BackendException {
        return preview(backend, declarations, null);
    }

    private <D> List<Result> preview(Backend<D> backend, List<Declaration<D>> declarations, Binding expected)
            throws StoreException, BackendException {
        var results = new ArrayList<Result>();
        var inputs = load(backend, declarations);
        if (!inputs.isEmpty()) binding(backend, expected);
        for (var input : inputs) results.add(preview(input));
        return List.copyOf(results);
    }

    private <S> Result preview(Loaded<S> input) {
        var unit = input.unit();
        try {
            return new Result(input.id(), Status.PREVIEW, Optional.of(unit.preview(input.state())), Optional.empty());
        } catch (BackendException failure) {
            return Result.failed(input.id(), failure);
        }
    }

    public synchronized <D> List<Result> reconcile(Backend<D> backend, List<Declaration<D>> declarations,
                                                   SnapshotCheck context)
            throws StoreException, BackendException {
        return reconcile(backend, declarations, context, null);
    }

    private <D> List<Result> reconcile(Backend<D> backend, List<Declaration<D>> declarations,
                                            SnapshotCheck context, Binding expected)
            throws StoreException, BackendException {
        Objects.requireNonNull(context);
        var attempt = UUID.randomUUID();
        var started = System.nanoTime();
        String id = backend.id();
        log.info("reconciliation={} backend={} phase=reconcile result=started declarations={}",
                attempt, id, declarations.size());
        try {
            var inputs = load(backend, declarations);
            var results = inputs.isEmpty() ? List.<Result>of() :
                    run(attempt, backend, inputs, new Pass(backend, binding(backend, expected), context));
            boolean failed = results.stream().anyMatch(r -> r.status() == Status.FAILED);
            log.atLevel(failed ? org.slf4j.event.Level.ERROR : org.slf4j.event.Level.INFO)
                    .log("reconciliation={} backend={} phase=reconcile result={} duration_ms={}",
                            attempt, id, failed ? "failed" : "completed", (System.nanoTime() - started) / 1_000_000);
            return results;
        } catch (Superseded cancelled) {
            log.info("reconciliation={} backend={} phase=reconcile result=superseded", attempt, id);
            throw cancelled;
        } catch (StoreException | BackendException | RuntimeException e) {
            log.error("reconciliation={} backend={} phase=reconcile result=failed duration_ms={} reason={}",
                    attempt, id, (System.nanoTime() - started) / 1_000_000, reason(e));
            throw e;
        }
    }

    // Only the checked contracts supply operator-safe messages. Never log the cause chain.
    private static String reason(Exception failure) {
        if (failure instanceof BackendException || failure instanceof StoreException) {
            var detail = DiagnosticSanitizer.redact(failure.getMessage());
            if (!detail.isBlank()) return detail;
        }
        return failure.getClass().getName();
    }

    private record Scope(Binding binding, boolean stored) {}

    private Scope binding(Backend<?> backend, Binding expected) throws BackendException, StoreException {
        var actual = new Binding(backend.type(), backend.scopeId());
        var owners = store.bindings(instanceId);
        if (expected != null && !expected.equals(actual)
                || !actual.equals(owners.getOrDefault(backend.id(), actual))
                || owners.entrySet().stream().anyMatch(e -> !backend.id().equals(e.getKey()) && actual.equals(e.getValue()))) {
            throw new BackendException("Physical scope conflict for " + backend.id());
        }
        return new Scope(actual, owners.containsKey(backend.id()));
    }

    private record Scopes(Map<String, Binding> checked, Map<String, String> problems) {}

    private Scopes checkScopes(Set<String> active) {
        var checked = new HashMap<String, Binding>();
        var problems = new TreeMap<String, String>();
        try {
            var stored = store.bindings(instanceId);
            var owners = new HashMap<Binding, String>();
            stored.forEach((id, scope) -> owners.put(scope, id));
            var unknown = new HashSet<String>();
            for (var id : backends.keySet()) {
                if (!active.contains(id) && (!stored.containsKey(id) || store.load(instanceId, id).isEmpty())) continue;
                var backend = backends.get(id);
                try {
                    var scope = new Binding(backend.type(), backend.scopeId());
                    checked.put(id, scope);
                    if (!scope.equals(stored.getOrDefault(id, scope))) problems.put(id, "Backend scope changed");
                    var owner = owners.putIfAbsent(scope, id);
                    if (owner != null && !owner.equals(id)) {
                        var message = "Physical scope conflict between " + owner + " and " + id;
                        problems.put(id, message);
                        if (backends.containsKey(owner)) problems.put(owner, message);
                    }
                } catch (BackendException | RuntimeException failure) {
                    unknown.add(backend.type());
                    problems.put(id, "Cannot identify backend scope (" + reason(failure) + ")");
                }
            }
            checked.forEach((id, scope) -> {
                if (unknown.contains(scope.type())) problems.putIfAbsent(id, "Cannot exclude a scope conflict");
            });
        } catch (StoreException failure) {
            backends.keySet().forEach(id -> problems.put(id, "Cannot check stored backend scopes (" + reason(failure) + ")"));
        }
        problems.keySet().forEach(checked::remove);
        return new Scopes(checked, problems);
    }

    private List<Result> run(UUID attempt, Backend<?> backend, List<Loaded<?>> inputs,
                             Pass pass)
            throws StoreException, BackendException {
        var results = new ArrayList<Result>();
        for (var input : inputs) {
            pass.source.check();
            var key = input.id();
            long started = System.nanoTime();
            var result = apply(pass, input);
            results.add(result);
            long elapsed = (System.nanoTime() - started) / 1_000_000;
            if (result.failure().isPresent()) {
                log.error("reconciliation={} backend={} unit={} phase=apply result=FAILED duration_ms={} reason={}",
                        attempt, backend.id(), key, elapsed, reason(result.failure().get()));
            } else {
                log.debug("reconciliation={} backend={} unit={} phase=apply result={} duration_ms={}",
                        attempt, backend.id(), key, result.status(), elapsed);
            }
        }
        return List.copyOf(results);
    }

    private <D> List<Loaded<?>> load(Backend<D> backend, List<Declaration<D>> declarations)
            throws BackendException, StoreException {
        var rows = Map.copyOf(store.load(instanceId, backend.id()));
        var inputs = new ArrayList<Loaded<?>>();
        var seen = new HashSet<String>();
        backend.reconcile(List.copyOf(declarations), new Reconciliation() {
            @Override public Set<String> previousUnits() { return rows.keySet(); }

            @Override public <S> void unit(String id, Unit<S> unit) throws BackendException {
                if (id.isBlank()) throw new BackendException("Missing unit ID");
                if (!seen.add(id)) throw new BackendException("Duplicate unit " + id);
                var row = rows.get(id);
                var state = codec.read(backend.type(), unit.stateType(), row);
                inputs.add(new Loaded<>(id, unit, state, row == null ? 0 : row.revision()));
            }
        });
        if (!seen.containsAll(rows.keySet())) throw new BackendException("Previous units omitted from reconciliation");
        return List.copyOf(inputs);
    }

    private final class Pass {
        final Backend<?> backend;
        final Scope scope;
        final SnapshotCheck source;
        boolean bound;

        Pass(Backend<?> backend, Scope scope, SnapshotCheck source) {
            this.backend = backend;
            this.scope = scope;
            this.source = source;
        }
    }

    private final class Context<S> implements UnitContext<S> {
        final Pass pass;
        final Loaded<S> input;
        long revision;
        S saved;
        boolean started;
        StoreException storeFailure;
        BackendException sourceFailure;

        Context(Pass pass, Loaded<S> input) {
            this.pass = pass;
            this.input = input;
            revision = input.revision();
            saved = previous().orElse(null);
        }

        @Override public Optional<S> previous() { return input.state(); }

        private void checkSnapshot() throws BackendException {
            try {
                pass.source.check();
            } catch (BackendException failure) {
                sourceFailure = failure;
                throw failure;
            }
        }

        @Override public void begin(S state) throws BackendException {
            if (started || storeFailure != null || sourceFailure != null) throw new BackendException("Repeated begin");
            checkSnapshot();
            try {
                if (!pass.bound) {
                    if (!pass.scope.binding().scope().equals(pass.backend.scopeId())) {
                        sourceFailure = new BackendException("Backend scope changed");
                        throw sourceFailure;
                    }
                    if (!pass.scope.stored()) store.bind(instanceId, pass.backend.id(), pass.scope.binding());
                    pass.bound = true;
                    // Identifying and binding a new scope may have taken a network round trip.
                    checkSnapshot();
                }
                save(state);
            } catch (StoreException failure) {
                storeFailure = failure;
                throw new BackendException("Cannot save unit state");
            }
            checkSnapshot();
            started = true;
        }

        void save(S value) throws StoreException, BackendException {
            if (value == null) throw new BackendException("Missing unit state");
            if (value.equals(saved)) return;
            var payload = codec.write(pass.backend.type(), input.unit().stateType(), value);
            revision = store.put(instanceId, pass.backend.id(), input.id(), revision, payload);
            saved = value;
        }
    }

    private <S> Result apply(Pass pass, Loaded<S> input)
            throws StoreException, BackendException {
        var context = new Context<>(pass, input);
        var key = input.id();
        try {
            var outcome = input.unit().apply(context);
            if (!context.started || context.sourceFailure != null) throw new BackendException("Unit did not complete begin");
            if (outcome.isPresent()) {
                context.save(outcome.get());
                return new Result(key, Status.APPLIED);
            }
            store.release(instanceId, pass.backend.id(), key, context.revision);
            return new Result(key, Status.RELEASED);
        } catch (BackendException failure) {
            if (context.storeFailure != null) throw context.storeFailure;
            if (context.sourceFailure != null) throw context.sourceFailure;
            return Result.failed(key, failure);
        }
    }
}
