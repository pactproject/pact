package io.github.pactproject.app;

import io.github.pactproject.api.*;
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
    @Test
    void previewCommandUsesReadOnlyPluginsAndSuppressesIncompleteSql(@TempDir Path directory) throws Exception {
        try (var jar = new JarOutputStream(Files.newOutputStream(directory.resolve("preview.jar")))) {
            descriptor(jar, BackendFactory.class, PreviewBackendFactory.class);
            descriptor(jar, StateProviderFactory.class, PreviewProviderFactory.class);
        }
        Path config = directory.resolve("config.yaml");
        Files.writeString(config, """
                stateProvider:
                  type: preview-test
                  config: {}
                backends:
                  - id: analytics
                    type: preview-test
                    config: {}
                  - id: unused
                    type: plugin-not-installed
                    config: {}
                """);
        var json = new ObjectMapper();
        for (boolean complete : List.of(true, false)) {
            var output = new ByteArrayOutputStream();
            var error = new ByteArrayOutputStream();
            String[] args = {config.toString(), directory.toString(), "analytics",
                    "--upsert", "proposed.yaml", "--delete", complete ? "ns/old" : "ns/incomplete"};
            assertEquals(complete ? 0 : 1, PreviewCommand.run(args,
                    new PrintStream(output, true, StandardCharsets.UTF_8),
                    new PrintStream(error, true, StandardCharsets.UTF_8)));
            assertEquals("", error.toString(StandardCharsets.UTF_8));
            assertFalse(output.toString(StandardCharsets.UTF_8).contains("secret-contents"));
            var report = json.readTree(output.toByteArray());
            assertEquals("analytics", report.path("backendId").asText());
            assertEquals("10", report.at("/source/currentResources/0/resourceVersion").asText());
            assertFalse(report.path("observedAt").asText().isBlank());
            assertEquals(complete, report.path("complete").asBoolean());
            assertEquals(complete ? 1 : 0, report.path("sql").size());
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
                stateProvider:
                  type: preview-test
                  config: {}
                backends:
                  - id: analytics
                    type: preview-test
                    config: {}
                """);
        String token = "test-token-with-thirty-two-characters";
        try (var service = PreviewHttpServer.start(0, config, directory, "analytics", token);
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
            assertTrue(report.path("complete").asBoolean());
            assertEquals("analytics", report.path("backendId").asText());
            assertEquals("ns/proposed", report.at("/source/upserts/0").asText());
            assertEquals("SELECT 1", report.at("/sql/0/statement").asText());
            assertFalse(completed.body().contains("secret-contents"));

            var incomplete = postPreview(client, endpoint, token, body.replace("ns/old", "ns/incomplete"));
            assertEquals(200, incomplete.statusCode());
            report = json.readTree(incomplete.body());
            assertFalse(report.path("complete").asBoolean());
            assertTrue(report.path("sql").isEmpty());
            assertEquals("Unsupported effect", report.at("/incompleteReasons/0").asText());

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
    void mainStillRunsWithTheOriginalTwoArguments(@TempDir Path directory) throws Exception {
        try (var jar = new JarOutputStream(Files.newOutputStream(directory.resolve("provider.jar")))) {
            descriptor(jar, StateProviderFactory.class, PreviewProviderFactory.class);
        }
        Path config = directory.resolve("config.yaml");
        Files.writeString(config, """
                stateProvider:
                  type: preview-test
                  config:
                    mode: one-shot
                backends:
                  - id: analytics
                    type: preview-test
                    config: {}
                """);
        try (var jar = new JarOutputStream(Files.newOutputStream(directory.resolve("backend.jar")))) {
            descriptor(jar, BackendFactory.class, PreviewBackendFactory.class);
        }
        Main.main(new String[]{config.toString(), directory.toString()});

        var output = new ByteArrayOutputStream();
        var error = new ByteArrayOutputStream();
        assertEquals(1, PreviewCommand.run(new String[]{config.toString(), directory.toString(), "analytics"},
                new PrintStream(output, true, StandardCharsets.UTF_8),
                new PrintStream(error, true, StandardCharsets.UTF_8)));
        assertEquals(0, output.size());
        assertTrue(error.toString(StandardCharsets.UTF_8).contains("Configured state provider does not support preview"));
    }

    private static void descriptor(JarOutputStream jar, Class<?> service, Class<?> factory) throws Exception {
        jar.putNextEntry(new JarEntry("META-INF/services/" + service.getName()));
        jar.write((factory.getName() + "\n").getBytes(StandardCharsets.UTF_8));
        jar.closeEntry();
    }

    public static final class PreviewBackendFactory implements BackendFactory {
        public String type() { return "preview-test"; }

        public Backend create(String id, Map<String, String> config) {
            return new PreviewBackend() {
                public String id() { return id; }
                public void apply(PactState state) { fail("preview attempted to apply"); }

                public BackendPreview preview(PactState current, PactState proposed) {
                    assertEquals(1, current.identities().size());
                    assertNull(current.identities().iterator().next().password());
                    assertEquals(1, proposed.resourceScopes().size());
                    var sql = List.of(new BackendPreview.SqlStatement("db", "SELECT 1"));
                    var reasons = proposed.resourceScopes().iterator().next().target().get("database").equals("db")
                            ? List.<String>of() : List.of("Unsupported effect");
                    return new BackendPreview(Map.of("db", List.of()), Map.of("db", List.of()), sql, reasons);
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

    private static final class TestPreviewProvider implements PreviewStateProvider, ManagedStateProvider {
        public PactState load() { return fail("preview attempted a one-shot reconciliation"); }
        public void start(StateReconciler reconciler) { fail("preview started controller"); }
        public void close() {}

        public PreviewStates preview(List<Path> upserts, List<String> deletes) throws StateProviderException {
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
            var identity = new Identity("analytics", "bob", true, "ns/secret", "1",
                    new SecretValue("secret-contents"));
            var other = new Identity("unused", "alice", true, null, null, null);
            var current = new PactState(Set.of(), Set.of(identity, other));
            String database = deletes.equals(List.of("ns/old")) ? "db" : "incomplete";
            var proposed = new PactState(Set.of(), Set.of(),
                    Set.of(new Resource("analytics", Map.of("database", database))));
            return new PreviewStates(current, proposed, List.of(new SourceResource("ns", "old", "10")));
        }
    }

    @Test
    void closesAlreadyCreatedBackendsWhenLaterInitializationFails() throws Exception {
        var closed = new ArrayList<String>();
        var backendFactory = new BackendFactory() {
            public String type() { return "test"; }
            public Backend create(String id, Map<String, String> config) {
                if (id.equals("bad")) throw new IllegalArgumentException("Invalid backend configuration");
                return new Backend() {
                    public String id() { return id; }
                    public void apply(PactState state) { }
                    public void close() { closed.add(id); }
                };
            }
        };
        var providerFactory = new StateProviderFactory() {
            public String type() { return "test"; }
            public StateProvider create(Map<String, String> config) { return PactState::empty; }
        };
        try (var plugins = new PluginSet(new URLClassLoader(new URL[0]), List.of(backendFactory), List.of(providerFactory))) {
            var factory = new PactComponentsFactory(new PluginRegistry(plugins));
            var config = new PactConfig(new StateProviderConfig("test", Map.of()), List.of(
                    new BackendConfig("first", "test", Map.of()), new BackendConfig("second", "test", Map.of()),
                    new BackendConfig("bad", "test", Map.of())));
            assertThrows(PactComponentsException.class, () -> factory.create(config));
            assertEquals(List.of("second", "first"), closed);
        }
    }
}
