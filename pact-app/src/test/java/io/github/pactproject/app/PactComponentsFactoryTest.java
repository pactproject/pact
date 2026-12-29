package io.github.pactproject.app;

import io.github.pactproject.api.*;
import io.github.pactproject.api.UnitStateProvider.*;
import io.github.pactproject.spi.*;
import io.github.pactproject.spi.Backend;
import io.github.pactproject.core.InMemoryUnitStore;
import io.github.pactproject.api.exception.StateProviderException;
import io.github.pactproject.app.config.*;
import io.github.pactproject.app.plugin.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import static org.junit.jupiter.api.Assertions.*;

class PactComponentsFactoryTest {
    private final PreviewCommand preview = new PreviewCommand(config -> new InMemoryUnitStore());
    @Test
    void previewCommandPrintsPluginTextInRegistrationOrder(@TempDir Path directory) throws Exception {
        try (var jar = new JarOutputStream(Files.newOutputStream(directory.resolve("preview.jar")))) {
            descriptor(jar, BackendFactory.class, PreviewBackendFactory.class);
            descriptor(jar, StateProviderFactory.class, PreviewProviderFactory.class);
        }
        Path config = directory.resolve("config.yaml");
        Files.writeString(config, """
                stateStore: {installationId: test, jdbcUrl: "jdbc:postgresql://localhost/test", username: test, password: test}
                stateProvider:
                  type: preview-test
                  config: {}
                backends:
                  - id: analytics
                    type: preview-test
                    config: {}
                """);
        var json = new ObjectMapper();
        for (boolean complete : List.of(true, false)) {
            var output = new ByteArrayOutputStream();
            var error = new ByteArrayOutputStream();
            String[] args = {config.toString(), directory.toString(), "analytics",
                    "--upsert", "proposed.yaml", "--delete", complete ? "ns/old" : "ns/incomplete"};
            assertEquals(0, preview.run(args,
                    new PrintStream(output, true, StandardCharsets.UTF_8),
                    new PrintStream(error, true, StandardCharsets.UTF_8)));
            assertEquals("", error.toString(StandardCharsets.UTF_8));
            assertFalse(output.toString(StandardCharsets.UTF_8).contains("secret-contents"));
            var text = output.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
            assertEquals(complete ? "=== analytics / db ===\nSELECT 1\n"
                    : "=== analytics / policies ===\ndelete policy obsolete\nUnsupported effect\n"
                    + "=== analytics / incomplete ===\nSELECT 1\n", text);
        }
    }

    @Test
    void previewHttpUsesConfiguredPluginsAndRedactsErrors(@TempDir Path directory) throws Exception {
        try (var jar = new JarOutputStream(Files.newOutputStream(directory.resolve("preview.jar")))) {
            descriptor(jar, BackendFactory.class, PreviewBackendFactory.class);
            descriptor(jar, StateProviderFactory.class, PreviewProviderFactory.class);
        }
        Path config = directory.resolve("config.yaml");
        Files.writeString(config, """
                stateStore: {installationId: test, jdbcUrl: "jdbc:postgresql://localhost/test", username: test, password: test}
                stateProvider:
                  type: preview-test
                  config: {}
                backends:
                  - id: analytics
                    type: preview-test
                    config: {}
                """);
        String token = "test-token-with-thirty-two-characters";
        try (var service = new PreviewHttpServer(0, config, directory, "analytics", token, preview);
             var client = HttpClient.newHttpClient()) {
            var endpoint = URI.create("http://127.0.0.1:" + service.port() + "/v1/preview");
            var json = new ObjectMapper();
            String body = """
                    {"upserts":[{"apiVersion":"example.invalid/v1","kind":"DataAccess",
                    "metadata":{"namespace":"ns","name":"proposed"},"spec":{}}],"deletes":["ns/old"]}
                    """;
            var unauthorized = postPreview(client, endpoint, null, body);
            assertEquals(401, unauthorized.statusCode());
            assertEquals("Bearer", unauthorized.headers().firstValue("WWW-Authenticate").orElseThrow());
            var completed = postPreview(client, endpoint, token, body);
            assertEquals(200, completed.statusCode());
            assertEquals("no-store", completed.headers().firstValue("Cache-Control").orElseThrow());
            var report = json.readTree(completed.body());
            assertFalse(report.has("complete"));
            assertFalse(report.has("sql"));
            assertEquals("10", report.at("/source/currentResources/0/resourceVersion").asText());
            assertFalse(report.path("observedAt").asText().isBlank());
            assertEquals("analytics", report.path("backendId").asText());
            assertFalse(report.has("actual"));
            assertFalse(report.has("desired"));
            assertTrue(report.path("units").isObject());
            assertEquals("ns/proposed", report.at("/source/upserts/0").asText());
            assertEquals("SELECT 1", report.at("/units/db/preview").asText());
            assertFalse(completed.body().contains("secret-contents"));

            var incomplete = postPreview(client, endpoint, token, body.replace("ns/old", "ns/incomplete"));
            assertEquals(200, incomplete.statusCode());
            report = json.readTree(incomplete.body());
            assertEquals("SELECT 1", report.at("/units/incomplete/preview").asText());
            assertEquals("delete policy obsolete\nUnsupported effect", report.at("/units/policies/preview").asText());

            var malformed = postPreview(client, endpoint, token, "{\"upserts\":[\"C:/private.yaml\"]}");
            assertEquals(400, malformed.statusCode());
            assertFalse(malformed.body().contains("private.yaml"));
            assertEquals(400, postPreview(client, endpoint, token, "{\"config\":\"C:/private.yaml\"}").statusCode());
            assertEquals(413, postPreview(client, endpoint, token, " ".repeat(1_048_577)).statusCode());
            var failure = postPreview(client, endpoint, token, body.replace("ns/old", "ns/failure"));
            assertEquals(422, failure.statusCode());
            assertEquals("preview_failed", json.readTree(failure.body()).path("error").asText());
            assertFalse(failure.body().contains("secret-contents"));
        }
    }

    private static HttpResponse<String> postPreview(HttpClient client, URI endpoint, String token, String body)
            throws Exception {
        var request = HttpRequest.newBuilder(endpoint).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void rejectsMalformedPreviewArguments() {
        assertThrows(IllegalArgumentException.class, () -> PreviewCommand.Options.parse(
                new String[]{"config", "plugins", "analytics", "--delete", "missing-namespace"}));
        assertThrows(IllegalArgumentException.class, () -> PreviewCommand.Options.parse(
                new String[]{"config", "plugins", "analytics", "--apply", "manifest.yaml"}));
    }

    @Test
    void refusesMissingStateStoreBeforeLoadingPlugins(@TempDir Path directory) throws Exception {
        Path config = directory.resolve("config.yaml");
        Files.writeString(config, "stateProvider: {type: filesystem, config: {}}\nbackends: []\n");
        var failure = assertThrows(PactApplicationException.class, () -> PactApplication.create(config, directory));
        assertInstanceOf(PactConfigException.class, failure.getCause());
        assertTrue(failure.getCause().getMessage().contains("stateStore"));
        assertThrows(PactConfigException.class, () -> preview.observe(
                new PreviewCommand.Options(config, directory, "analytics", List.of(), List.of())));
    }

    private static void descriptor(JarOutputStream jar, Class<?> service, Class<?> factory) throws Exception {
        jar.putNextEntry(new JarEntry("META-INF/services/" + service.getName()));
        jar.write((factory.getName() + "\n").getBytes(StandardCharsets.UTF_8));
        jar.closeEntry();
    }

    public static final class PreviewBackendFactory implements BackendFactory {
        public String type() { return "preview-test"; }

        public Backend<PactState> create(String id, Map<String, String> config) {
            return new Backend<>() {
                public String id() { return id; }
                public String type() { return "preview-test"; }
                public String scopeId() { return id; }
                public void reconcile(List<Declaration<PactState>> input, Reconciliation context)
                        throws io.github.pactproject.spi.BackendException {
                    var state = input.getFirst().value();
                    assertEquals(1, state.resourceScopes().size());
                    var name = state.resourceScopes().iterator().next().target().get("database");
                    if ("incomplete".equals(name)) {
                        context.unit("policies", new SimpleUnit() {
                            public boolean removing() { return false; }
                            public String preview() {
                                return "delete policy obsolete\nUnsupported effect";
                            }
                            public void synchronize(UnitContext<Presence> ignored) { fail("preview attempted to apply"); }
                        });
                    }
                    context.unit(name, new SimpleUnit() {
                        public boolean removing() { return false; }
                        public String preview() {
                            return "SELECT 1";
                        }
                        public void synchronize(UnitContext<Presence> ignored) { fail("preview attempted to apply"); }
                    });
                }
            };
        }
    }

    public static final class PreviewProviderFactory implements StateProviderFactory {
        public String type() { return "preview-test"; }

        public StateProvider create(Map<String, String> config) {
            if ("one-shot".equals(config.get("mode"))) {
                return PactState::empty;
            }
            return new TestPreviewProvider();
        }
    }

    private static final class TestPreviewProvider implements UnitStateProvider {
        public PactState load() { return fail("preview attempted a one-shot reconciliation"); }
        public void startUnits(UnitStateProvider.Reconciler reconciler) { fail("preview started controller"); }
        public void close() {}

        public PreviewStates previewUnits(List<Path> upserts, List<String> deletes, Set<String> ids, Set<String> scopes) throws StateProviderException {
            assertEquals(1, upserts.size());
            Path upsert = upserts.getFirst();
            if (!upsert.equals(Path.of("proposed.yaml"))) {
                try {
                    var manifest = new ObjectMapper().readTree(Files.readAllBytes(upsert));
                    assertEquals("proposed", manifest.at("/metadata/name").asText());
                } catch (IOException failure) {
                    throw new StateProviderException("Failed to read test manifest", failure);
                }
            }
            if (deletes.contains("ns/failure")) {
                throw new StateProviderException("Synthetic failure includes secret-contents", null);
            }
            String database = deletes.equals(List.of("ns/old")) ? "db" : "incomplete";
            var proposed = new PactState(Set.of(), Set.of(),
                    Set.of(new Resource("analytics", Map.of("database", database))));
            return new PreviewStates(proposed, List.of(new SourceResource("ns", "old", "10")));
        }
    }

    @Test
    void closesAlreadyCreatedBackendsWhenLaterInitializationFails() throws Exception {
        var closed = new ArrayList<String>();
        var backendFactory = new BackendFactory() {
            public String type() { return "test"; }
            public Backend<PactState> create(String id, Map<String, String> config) {
                if (id.equals("bad")) throw new IllegalArgumentException("Invalid backend configuration");
                return new Backend<PactState>() {
                    public String id() { return id; }
                    public String type() { return "test"; }
                    public String scopeId() { return id; }
                    public void reconcile(List<Declaration<PactState>> input, Reconciliation context) { }
                    public void close() { closed.add(id); }
                };
            }
        };
        var providerFactory = new StateProviderFactory() {
            public String type() { return "test"; }
            public StateProvider create(Map<String, String> config) { return PactState::empty; }
        };
        try (var plugins = new PluginSet(new URLClassLoader(new URL[0]), List.of(backendFactory), List.of(providerFactory))) {
            var registry = new PluginRegistry(plugins);
            var config = new PactConfig(new StateProviderConfig("test", Map.of()), List.of(
                    new BackendConfig("first", "test", Map.of()), new BackendConfig("second", "test", Map.of()),
                    new BackendConfig("bad", "test", Map.of())));
            assertThrows(IllegalArgumentException.class, () -> new UnitRuntime(config, registry, new InMemoryUnitStore()));
            assertEquals(List.of("second", "first"), closed);
        }
    }
}
