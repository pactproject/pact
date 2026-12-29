package io.github.pactproject.app;

import io.github.pactproject.app.config.PactConfigException;
import io.github.pactproject.app.config.PactConfigLoader;
import io.github.pactproject.app.config.PactConfigValidator;
import io.github.pactproject.app.plugin.PluginLoader;
import io.github.pactproject.app.plugin.PluginRegistry;
import io.github.pactproject.app.plugin.PluginSet;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

public final class PactApplication implements AutoCloseable {
    private final PluginSet plugins;
    private final UnitRuntime runtime;
    private final CountDownLatch shutdown = new CountDownLatch(1);
    private boolean closed;

    private PactApplication(UnitRuntime runtime, PluginSet plugins) {
        this.plugins = plugins;
        this.runtime = runtime;
    }

    public static PactApplication create(Path configPath, Path pluginsDirectory) throws PactApplicationException {
        try {
            var config = new PactConfigLoader().load(configPath);
            new PactConfigValidator().validate(config);
            var plugins = new PluginLoader().load(pluginsDirectory);
            try {
                var runtime = new UnitRuntime(config, new PluginRegistry(plugins), UnitRuntime.store(config.stateStore(), false));
                return new PactApplication(runtime, plugins);
            } catch (Exception failure) {
                try { plugins.close(); } catch (IOException close) { failure.addSuppressed(close); }
                throw failure;
            }
        } catch (PactConfigException failure) {
            throw new PactApplicationException("Invalid configuration " + configPath + " (" + failure.getMessage() + ")", failure);
        } catch (PactApplicationException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new PactApplicationException("Failed to initialize PACT application (" + failure.getClass().getName() + ")", failure);
        }
    }

    public void run() throws PactApplicationException {
        runtime.run(shutdown);
    }

    @Override public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        try (plugins) { runtime.close(); }
        finally { shutdown.countDown(); }
    }
}
