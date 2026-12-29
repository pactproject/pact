import io.github.pactproject.app.plugin.PluginLoader;
import io.github.pactproject.app.plugin.PluginRegistry;
import io.github.pactproject.core.InMemoryUnitStore;
import io.github.pactproject.core.UnitEngine;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Run with the assembled distribution libraries on the classpath and the plugins directory as argument. */
public class CheckUnitFactories {
    public static void main(String[] args) throws Exception {
        var url = "http://127.0.0.1:1";
        var configs = Map.of(
                "ranger", Map.of("base-url", url, "username", "test", "password", "test", "service-name", "example"),
                "postgresql", Map.of("jdbc-url", "jdbc:postgresql://127.0.0.1:1/postgres", "username", "test", "password", "test"),
                "grafana", Map.of("endpoint", url, "org-id", "1", "token", "test"),
                "artifact-keeper", Map.of("url", url, "token", "test"),
                "elasticsearch", Map.of("endpoint", url, "username", "test", "password", "test"));
        var engine = new UnitEngine("smoke", new InMemoryUnitStore());
        try (var plugins = new PluginLoader().load(Path.of(args[0]))) {
            var registry = new PluginRegistry(plugins);
            int next = 0;
            for (var entry : configs.entrySet()) {
                var factory = registry.backendFactory(entry.getKey());
                var id = "instance-" + ++next;
                try (var backend = factory.create(id, entry.getValue())) {
                    if (!backend.id().equals(id) || !backend.type().equals(entry.getKey())
                            || !engine.preview(backend, List.of()).isEmpty()
                            || !engine.reconcile(backend, List.of(), () -> {
                                throw new AssertionError("Unexpected write for unused instance");
                            }).isEmpty()) throw new AssertionError(entry.getKey());
                    System.out.println("Verified " + entry.getKey());
                }
            }
        }
    }
}
