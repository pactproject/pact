package io.github.pactproject.core;

import io.github.pactproject.core.api.*;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.UnitStateProvider.Snapshot;
import io.github.pactproject.spi.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;

import static io.github.pactproject.core.UnitEngine.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class UnitEngineTest {
    private record Binding(String target) {}

    private record Instance(String id, String scopeId, List<String> writes) implements Backend<PactState> {
        public String type() { return "test"; }
        public void reconcile(List<Declaration<PactState>> sources, Reconciliation registration)
                throws BackendException {
            if (sources.isEmpty() && registration.previousUnits().isEmpty()) return;
            registration.unit("permissions", new SimpleUnit() {
                public boolean removing() { return sources.isEmpty(); }
                public String preview() { return ""; }
                public void synchronize(UnitContext<Presence> context) throws BackendException {
                    context.begin(new Presence());
                    writes.add(id + (removing() ? ":clear" : ":apply"));
                    if (id.equals("broken") && !removing()) {
                        throw new BackendException(Set.of("team/one", "unknown"), "password=secret-value");
                    }
                }
            });
        }
    }

    @Test void partialFailureSurvivesRestartAndNeverCompensatesHealthyPeers() throws Exception {
        var checkpoints = new InMemoryUnitStore();
        var instances = List.<Backend<PactState>>of(new Instance("healthy", "a", events),
                new Instance("broken", "b", events), new Instance("unused", "c", events));
        var input = List.of(new Declaration<>("team/one", PactState.empty()));
        var snapshot = new Snapshot(Map.of("healthy", input, "broken", input), Set.of());
        var first = new UnitEngine("dev", checkpoints, instances, Set.of());
        var report = first.reconcile(snapshot, () -> {});
        assertEquals(Set.of("broken"), report.failed());
        assertEquals(1, report.diagnostics().size());
        assertEquals("team/one", report.diagnostics().getFirst().origin());
        assertFalse(report.toString().contains("secret-value"));
        assertEquals(List.of("broken:apply", "healthy:apply"), events);

        events.clear();
        var restarted = new UnitEngine("dev", checkpoints, instances, Set.of());
        var blocked = restarted.reconcile(new Snapshot(Map.of(), Set.of("broken")), () -> {});
        assertEquals(Set.of("broken"), blocked.failed());
        assertEquals(List.of("healthy:clear"), events);
        assertFalse(checkpoints.load("dev", "broken").isEmpty());
        assertTrue(restarted.reconcile(new Snapshot(Map.of(), Set.of()), () -> {}).failed().isEmpty());
        assertEquals(List.of("healthy:clear", "broken:clear"), events);
        assertTrue(checkpoints.load("dev", "broken").isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"load", "bind", "put", "afterRelease"})
    void sharedStoreFailureStopsLaterBackendsAndCleanupUntilRetry(String operation) throws Exception {
        var checkpoints = new InMemoryUnitStore();
        var shared = new UnitStore() {
            boolean inject;

            private void check(String backend, String method) throws StoreException {
                if (inject && backend.equals("b") && operation.equals(method)) throw new StoreException("Unavailable");
            }

            public Map<String, UnitStore.Binding> bindings(String i) { return checkpoints.bindings(i); }
            public void bind(String i, String b, UnitStore.Binding binding) throws StoreException {
                check(b, "bind");
                checkpoints.bind(i, b, binding);
            }
            public Map<String, Checkpoint> load(String i, String b) throws StoreException {
                check(b, "load");
                return checkpoints.load(i, b);
            }
            public long put(String i, String b, String key, long expected, StoredState value) throws StoreException {
                check(b, "put");
                return checkpoints.put(i, b, key, expected, value);
            }
            public void release(String i, String b, String key, long expected) throws StoreException {
                checkpoints.release(i, b, key, expected);
                check(b, "afterRelease");
            }
        };
        var instances = List.of("a", "b", "c", "d", "unused").stream()
                .map(id -> new Instance(id, id, events)).toList();
        var runner = new UnitEngine("dev", shared, instances, Set.of());
        var input = List.of(new Declaration<>("team/one", PactState.empty()));
        boolean releasing = operation.equals("afterRelease");
        var initial = new Snapshot(releasing ? Map.of("b", input, "d", input) : Map.of("d", input), Set.of());
        assertTrue(runner.reconcile(initial, () -> {}).failed().isEmpty());
        events.clear();
        shared.inject = true;
        var source = new Snapshot(releasing ? Map.of("a", input, "c", input)
                : Map.of("a", input, "b", input, "c", input), Set.of());
        assertEquals(Set.of("b", "c", "d"), runner.reconcile(source, () -> {}).failed());
        assertEquals(releasing ? List.of("a:apply", "b:clear") : List.of("a:apply"), events);
        assertFalse(checkpoints.load("dev", "a").isEmpty());
        assertFalse(checkpoints.load("dev", "d").isEmpty());

        events.clear();
        shared.inject = false;
        var latest = new Snapshot(Map.of("c", input), Set.of());
        assertTrue(runner.reconcile(latest, () -> {}).failed().isEmpty());
        assertEquals(List.of("a:clear", "c:apply", "d:clear"), events);
    }

    @Test void conflictingScopesAndUnknownBackendCannotAuthorizeWrites() throws Exception {
        var runner = new UnitEngine("dev", new InMemoryUnitStore(), List.of(
                new Instance("first", "same", events), new Instance("other", "same", events)), Set.of());
        var input = List.of(new Declaration<>("one", PactState.empty()));
        var snapshot = new Snapshot(Map.of("first", input, "other", input), Set.of());
        assertEquals(Set.of("first", "other"), runner.reconcile(snapshot, () -> {}).failed());
        assertThrows(BackendException.class, () -> runner.reconcile(
                new Snapshot(Map.of("unknown", input, "first", input), Set.of()), () -> {}));
        assertTrue(events.isEmpty());
    }
    private interface Registration {
        void register(Reconciliation reconciliation) throws BackendException;
    }

    private record Sample(List<Registration> units) implements Backend<String> {
        public String id() { return "orders"; }
        public String type() { return "sample"; }
        public String scopeId() { return "cluster"; }
        public void reconcile(List<Declaration<String>> declarations, Reconciliation reconciliation)
                throws BackendException {
            for (var unit : units) unit.register(reconciliation);
        }
    }

    private final Store store = new Store();
    private UnitEngine engine = new UnitEngine("dev", store);
    private final List<String> events = new ArrayList<>();
    private final Map<String, Optional<Binding>> observed = new HashMap<>();
    private String lost;

    @Test void logsSafeReasonsForRegistrationAndUnitFailuresWithoutCauses() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(UnitEngine.class);
        var captured = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        captured.start();
        logger.addAppender(captured);
        try {
            Registration invalid = r -> { throw new BackendException("Verify service identity token=private",
                    new IllegalStateException("raw transport detail")); };
            assertThrows(BackendException.class, () -> run(invalid));
            lost = "service";
            assertEquals(List.of(FAILED), run(service("new")));
            Registration unexpected = r -> { throw new IllegalStateException("raw runtime detail"); };
            assertThrows(IllegalStateException.class, () -> run(unexpected));
        } finally {
            logger.detachAppender(captured);
            captured.stop();
        }
        var logs = captured.list.stream().map(event -> {
            assertNull(event.getThrowableProxy());
            return event.getFormattedMessage();
        }).toList();
        assertTrue(logs.stream().anyMatch(line -> line.contains("backend=orders") && line.contains("Verify service identity")));
        assertTrue(logs.stream().anyMatch(line -> line.contains("unit=service") && line.contains("Lost response")));
        assertFalse(logs.toString().contains("private"));
        assertFalse(logs.toString().contains("raw "));
    }

    private Registration service(String desired) {
        return r -> r.unit("service", new SimpleUnit() {
            public String preview() { return desired; }
            public boolean removing() { return desired.isEmpty(); }
            public void synchronize(UnitContext<Presence> context) throws BackendException {
                context.begin(new Presence());
                assertTrue(store.rows.containsKey("service"));
                events.add(desired);
                if ("service".equals(lost)) throw new BackendException("Lost response");
            }
        });
    }

    @Test void noOpPassKeepsRevisionAndMissingBeginCannotPublishSuccess() throws Exception {
        run(service("one"));
        var saved = store.rows.get("service");
        engine.reconcile(new Sample(List.of(service("two"))), List.of(), () -> {});
        assertSame(saved, store.rows.get("service"));
        Registration invalid = r -> r.unit("service", new SimpleUnit() {
            public boolean removing() { return true; }
            public String preview() { return ""; }
            public void synchronize(UnitContext<Presence> context) {}
        });
        assertEquals(List.of(FAILED), run(invalid));
        assertSame(saved, store.rows.get("service"));
    }

    @Test void simpleUnitTracksParticipationAndRecoversAgainstLatestInput() throws Exception {
        var target = service("old");
        var forecast = engine.preview(new Sample(List.of(target)), List.of());
        assertEquals("old", forecast.getFirst().report().orElseThrow());
        assertTrue(store.rows.isEmpty());
        assertEquals(List.of(APPLIED), run(target));
        assertEquals(List.of(APPLIED), run(target));
        lost = "service";
        assertEquals(List.of(FAILED), run(service("changed")));
        var row = store.rows.get("service");
        assertEquals("{}", row.state().json());

        engine = new UnitEngine("dev", store);
        assertThrows(BackendException.class, () -> run());
        lost = null;
        assertEquals(List.of(RELEASED), run(service("")));
        assertTrue(store.rows.isEmpty());
        assertEquals(List.of("old", "old", "changed", ""), events);
    }

    @Test void simpleUnitCannotDiscardAnExistingPhysicalBinding() throws Exception {
        assertEquals(List.of(APPLIED), run(unit("service", "cluster-1")));
        var row = store.rows.get("service");
        assertThrows(BackendException.class, () -> run(service("new")));
        assertSame(row, store.rows.get("service"));
    }

    private Registration unit(String key, String target) {
        return r -> r.unit(key, new Unit<Binding>() {
            public StateType<Binding> stateType() { return new StateType<>(1, Binding.class); }

            public String preview(Optional<Binding> history) {
                events.add("preview " + key);
                return key;
            }

            public Optional<Binding> apply(UnitContext<Binding> context) throws BackendException {
                observed.put(key, context.previous());
                events.add("validate " + key);
                if (target.equals("invalid")) throw new BackendException("Unknown target");
                var recovery = new Binding(context.previous().map(b -> b.target() + ",").orElse("") + target);
                context.begin(recovery);
                assertTrue(store.rows.containsKey(key));
                events.add("execute " + key);
                if (key.equals(lost)) throw new BackendException("Lost response");
                if (target.isEmpty()) return Optional.empty();
                return Optional.of(new Binding(target));
            }
        });
    }

    private List<UnitEngine.Status> run(Registration... units) throws Exception {
        return engine.reconcile(new Sample(List.of(units)), List.of(), () -> {})
                .stream().map(UnitEngine.Result::status).toList();
    }

    @Test void everyPassRechecksAllUnitsIncludingUnchangedSiblings() throws Exception {
        var a = unit("a", "1");
        var b = unit("b", "2");
        assertEquals(List.of(APPLIED, APPLIED), run(a,b));
        assertEquals(List.of("validate a", "execute a", "validate b", "execute b"), events);
        events.clear();
        assertEquals(List.of(APPLIED, APPLIED), run(a,b));
        assertEquals(List.of("validate a", "execute a", "validate b", "execute b"), events);
        assertEquals(List.of(APPLIED, APPLIED), run(unit("a","3"), b));
        assertEquals(List.of(APPLIED, APPLIED), run(a,b));
        var row = store.rows.get("b");
        store.rows.put("b", new Checkpoint(row.revision() + 1, row.state()));
        assertEquals(List.of(APPLIED, APPLIED), run(a,b));
        engine = new UnitEngine("dev", store);
        assertEquals(List.of(APPLIED, APPLIED), run(a,b));
    }

    @Test void partialFailureRetainsUncertaintyAcrossRetriesAndReleasesOnLatestSource() throws Exception {
        var later = unit("c","stable");
        run(unit("a","old"), unit("b","stable"), later);
        lost = "a";
        assertEquals(List.of(FAILED, APPLIED, APPLIED), run(
                unit("a","one"), unit("b","new"), later));
        assertTrue(store.rows.containsKey("b"));
        assertEquals(List.of(FAILED, APPLIED, APPLIED), run(
                unit("a","two"), unit("b","new"), later));
        lost = null;
        engine = new UnitEngine("dev", store);
        assertEquals(List.of(RELEASED, APPLIED, APPLIED), run(
                unit("a",""), unit("b","new"), later));
        var prior = observed.get("a");
        assertEquals(new Binding("old,one,two"), prior.orElseThrow());
        assertFalse(store.rows.containsKey("a"));
    }

    @Test void previewVisitsEveryUnitWithoutWriting() throws Exception {
        var a = unit("a","incomplete");
        var b = unit("b","2");
        var results = engine.preview(new Sample(List.of(a,b)), List.of());
        assertEquals("a", results.getFirst().report().orElseThrow());
        assertEquals(List.of("preview a", "preview b"), events);
        assertTrue(store.rows.isEmpty());
        assertEquals(List.of(APPLIED, APPLIED), run(a,b));
    }

    @Test void supersededPassKeepsCompletedUnitsAndStopsBeforeNextValidation() throws Exception {
        var a = service("first");
        var b = unit("b", "second");
        var snapshot = new Sample(List.of(a, b));
        assertThrows(io.github.pactproject.api.UnitStateProvider.Superseded.class,
                () -> engine.reconcile(snapshot, List.of(), () -> {
                    if (events.contains("first")) throw new io.github.pactproject.api.UnitStateProvider.Superseded();
                }));
        assertEquals(List.of("first"), events);
        assertEquals(Set.of("service"), store.rows.keySet());
        assertEquals(List.of(APPLIED, APPLIED), run(a, b));
    }

    @Test void supersededDuringValidationNeverAdoptsScope() {
        var a = unit("a", "new");
        assertThrows(io.github.pactproject.api.UnitStateProvider.Superseded.class,
                () -> engine.reconcile(new Sample(List.of(a)), List.of(), () -> {
                    if (!events.isEmpty()) throw new io.github.pactproject.api.UnitStateProvider.Superseded();
                }));
        assertEquals(List.of("validate a"), events);
        assertTrue(store.rows.isEmpty());
    }

    @Test void sourceChangeAfterBeginStopsExecutionAndForcesEqualInputRetry() throws Exception {
        var target = unit("a","stable");
        run(target);
        events.clear();
        var before = store.rows.get("a").revision();
        assertThrows(BackendException.class, () -> engine.reconcile(new Sample(List.of(target)), List.of(), () -> {
            if (store.rows.get("a").revision() != before) throw new BackendException("Source changed");
        }));
        assertEquals(List.of("validate a"), events);
        assertEquals(List.of(APPLIED), run(target));
        assertEquals(new Binding("stable,stable"), observed.get("a").orElseThrow());
        assertEquals(List.of(APPLIED), run(target));
    }

    @Test void lostStoreResponseRetriesRemainingUnits() throws Exception {
        var a = unit("a","one");
        var b = unit("b","two");
        run(a,b);
        store.failure = "afterRelease";
        assertThrows(StoreException.class, () -> run(unit("a",""), b));
        store.failure = null;
        assertFalse(store.rows.containsKey("a"));
        assertEquals(List.of(APPLIED), run(b));
    }

    @Test void invalidInputDoesNotBlockIndependentUnits() throws Exception {
        assertEquals(List.of(APPLIED, FAILED, APPLIED), run(
                unit("a","one"), unit("b","invalid"), unit("c","three")));
        assertEquals(List.of("validate a", "execute a", "validate b", "validate c", "execute c"), events);
        assertEquals(Set.of("a", "c"), store.rows.keySet());
    }

    @Test void missingDuplicateAndIncompatibleHistoryBlockBeforeValidation() throws Exception {
        var a = unit("a","one");
        var b = unit("b","two");
        run(b);
        events.clear();
        assertThrows(BackendException.class, () -> run(a));
        assertThrows(BackendException.class, () -> run(a,b,a));
        for (var bad : List.of(new StoredState("other",1,"{}"), new StoredState("sample",2,"{}"),
                new StoredState("sample",1,"{}"), new StoredState("sample",1,"not-json-private"))) {
            store.rows.put("b", new Checkpoint(100, bad));
            var error = assertThrows(BackendException.class, () -> run(a,b));
            assertFalse(error.toString().contains("private"));
        }
        assertTrue(events.isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"load","begin","complete","release"})
    void storageFailureStopsFurtherWrites(String failure) throws Exception {
        if (failure.equals("complete")) run(unit("a", "old"));
        events.clear();
        store.failure = failure;
        var a = unit("a",failure.equals("release") ? "" : "1");
        assertThrows(StoreException.class, () -> run(a, unit("b","2")));
        assertFalse(events.contains("execute b"));
        boolean started = failure.equals("complete") || failure.equals("release");
        assertEquals(started, events.contains("execute a"));
        if (started) assertTrue(store.rows.containsKey("a"));
    }

    private static class Store implements UnitStore {
        private final Map<String, Checkpoint> rows = new HashMap<>();
        private String failure;
        private long revision;

        private void check(String method, String instance, String backend) throws StoreException {
            assertEquals("dev", instance);
            assertEquals("orders", backend);
            if (method.equals(failure)) throw new StoreException("Unavailable");
        }

        public Map<String,Checkpoint> load(String i, String b) throws StoreException {
            check("load",i,b);
            return Map.copyOf(rows);
        }

        public Map<String, UnitStore.Binding> bindings(String i) { return Map.of(); }
        public void bind(String i, String b, UnitStore.Binding binding) {}

        public long put(String i, String b, String key, long expected, StoredState value) throws StoreException {
            check(expected == 0 || value.json().contains(",") ? "begin" : "complete", i, b);
            var prior = rows.get(key);
            assertEquals(prior == null ? 0 : prior.revision(), expected);
            rows.put(key, new Checkpoint(revision += 10, value));
            return revision;
        }

        public void release(String i, String b, String key, long expected) throws StoreException {
            check("release",i,b);
            assertEquals(rows.remove(key).revision(), expected);
            check("afterRelease",i,b);
        }
    }
}
