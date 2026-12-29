package io.github.pactproject.app;

import io.github.pactproject.api.PactState;
import io.github.pactproject.api.StateProvider;
import io.github.pactproject.core.api.UnitStore;
import io.github.pactproject.api.UnitStateProvider;
import io.github.pactproject.app.config.PactConfig;
import io.github.pactproject.app.config.StateStoreConfig;
import io.github.pactproject.app.plugin.PluginRegistry;
import io.github.pactproject.core.UnitEngine;
import io.github.pactproject.spi.Backend;
import io.github.pactproject.spi.BackendException;
import io.github.pactproject.store.PostgreSqlUnitStore;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.CountDownLatch;

final class UnitRuntime implements AutoCloseable {
    private final StateProvider provider;
    private final List<Backend<PactState>> backends = new ArrayList<>();
    private final UnitEngine engine;

    static PostgreSqlUnitStore store(StateStoreConfig config, boolean preview) throws PactApplicationException {
        try {
            var data = new PGSimpleDataSource();
            data.setURL(config.jdbcUrl());
            data.setUser(config.username());
            data.setPassword(config.password());
            data.setConnectTimeout(10);
            data.setSocketTimeout(30);
            try (var connection = data.getConnection(); var query = connection.createStatement();
                 var rows = query.executeQuery("""
                         SELECT NOT pg_catalog.row_security_active('pact_store.unit_state')
                                AND NOT pg_catalog.row_security_active('pact_store.backend')
                                AND pg_catalog.has_table_privilege('pact_store.backend', 'SELECT')
                                AND pg_catalog.has_column_privilege('pact_store.unit_state', 'state', 'SELECT'),
                                pg_catalog.has_table_privilege('pact_store.unit_state', 'SELECT'),
                                pg_catalog.has_table_privilege('pact_store.unit_state', 'INSERT')
                                AND pg_catalog.has_table_privilege('pact_store.backend', 'INSERT'),
                                pg_catalog.has_table_privilege('pact_store.unit_state', 'UPDATE'),
                                pg_catalog.has_table_privilege('pact_store.unit_state', 'DELETE'),
                                pg_catalog.has_sequence_privilege('pact_store.unit_revision', 'USAGE')
                         """)) {
                if (!rows.next()) throw new SQLException();
                for (int i = 1; i <= (preview ? 2 : 6); i++) {
                    if (!rows.getBoolean(i)) throw new SQLException();
                }
            }
            return new PostgreSqlUnitStore(data);
        } catch (SQLException | RuntimeException failure) {
            throw new PactApplicationException("Cannot open PostgreSQL stateStore. Check connection, schema and grants.", null);
        }
    }

    UnitRuntime(PactConfig config, PluginRegistry registry, UnitStore store) throws Exception {
        var source = config.stateProvider();
        provider = registry.stateProviderFactory(source.type()).create(source.config());
        try {
            var scoped = new HashSet<String>();
            for (var entry : config.backends()) {
                var factory = registry.backendFactory(entry.type());
                var backend = factory.create(entry.id(), entry.config());
                backends.add(backend);
                if (!entry.id().equals(backend.id()) || !entry.type().equals(backend.type())) {
                    throw new PactApplicationException("Unexpected backend identity for " + entry.id(), null);
                }
                if (factory.tracksEmptyTargets()) scoped.add(entry.id());
            }
            engine = new UnitEngine(config.stateStore().installationId(), store, backends, scoped);
        } catch (Exception failure) {
            try { close(); } catch (RuntimeException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    void run(CountDownLatch shutdown) throws PactApplicationException {
        try {
            if (provider instanceof UnitStateProvider managed) {
                managed.startUnits(engine);
                shutdown.await();
                return;
            }
            var source = provider.load();
            var report = engine.reconcile(UnitStateProvider.Snapshot.of(source, "snapshot"), () -> {
                try {
                    if (!source.equals(provider.load())) throw new BackendException("Snapshot changed");
                } catch (io.github.pactproject.api.exception.StateProviderException e) {
                    throw new BackendException("Cannot recheck snapshot");
                }
            });
            if (!report.failed().isEmpty()) throw new PactApplicationException("Reconciliation failed for " + report.failed(), null);
        } catch (BackendException failure) {
            throw new PactApplicationException("Cannot reconcile snapshot", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new PactApplicationException("Unit controller interrupted", null);
        } catch (io.github.pactproject.api.exception.StateProviderException failure) {
            throw new PactApplicationException("Cannot load or start unit state provider", null);
        }
    }

    @Override public void close() {
        var errors = new IllegalStateException("Could not close all unit components");
        if (provider instanceof AutoCloseable closeable) {
            try { closeable.close(); } catch (Exception failure) { errors.addSuppressed(failure); }
        }
        for (var backend : backends.reversed()) {
            try { backend.close(); } catch (Exception failure) { errors.addSuppressed(failure); }
        }
        if (errors.getSuppressed().length != 0) throw errors;
    }
}
