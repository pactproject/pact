package io.github.pactproject.app.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PactConfigLoaderTest
{
    @TempDir
    Path tempDir;

    @Test void storeIsExplicitValidatedAndRedacted() throws Exception {
        var path = tempDir.resolve("store.yaml");
        var base = """
                stateProvider: {type: filesystem, config: {path: desired.yaml}}
                backends: []
                """;
        Files.writeString(path, base + "stateStore: null\n");
        assertThrows(PactConfigException.class, () -> new PactConfigLoader().load(path));
        Files.writeString(path, base + "stateStore: {}\n");
        var validator = new PactConfigValidator();
        assertThrows(PactConfigException.class, () -> validator.validate(new PactConfigLoader().load(path)));
        Files.writeString(path, base + """
                stateStore:
                  installationId: test
                  jdbcUrl: jdbc:postgresql://localhost/pact
                  username: writer
                  password: "${DB_SECRET}"
                """);
        var config = new PactConfigLoader(name -> "private-test-value").load(path);
        validator.validate(config);
        assertEquals("private-test-value", config.stateStore().password());
        assertEquals(false, config.toString().contains("private-test-value"));
    }

    @Test
    void loadsConfiguration()
            throws Exception
    {
        Path file = tempDir.resolve("pact.yaml");

        Files.writeString(
                file,
                """
                stateProvider:
                  type: filesystem
                  config:
                    path: ./pact-state.yaml

                backends:
                  - id: artifact-keeper-prod
                    type: artifact-keeper
                    config:
                      url: http://artifact-keeper:8080
                      token: secret
                      per-page: "100"

                  - id: artifact-keeper-test
                    type: artifact-keeper
                    config:
                      url: http://artifact-keeper-test:8080
                      token: test-secret
                """
        );

        PactConfig config =
                new PactConfigLoader().load(file);

        assertEquals(
                "filesystem",
                config.stateProvider().type()
        );

        assertEquals(
                "./pact-state.yaml",
                config.stateProvider()
                        .config()
                        .get("path")
        );

        assertEquals(
                2,
                config.backends().size()
        );

        BackendConfig production =
                config.backends().get(0);

        assertEquals(
                "artifact-keeper-prod",
                production.id()
        );

        assertEquals(
                "artifact-keeper",
                production.type()
        );

        assertEquals(
                "http://artifact-keeper:8080",
                production.config().get("url")
        );

        assertEquals(
                "secret",
                production.config().get("token")
        );

        assertEquals(
                "100",
                production.config().get("per-page")
        );

        BackendConfig test =
                config.backends().get(1);

        assertEquals(
                "artifact-keeper-test",
                test.id()
        );

        assertEquals(
                "http://artifact-keeper-test:8080",
                test.config().get("url")
        );

        assertEquals(
                "test-secret",
                test.config().get("token")
        );
    }

    @Test
    void startupLogsYamlPositionWithoutSourceLines() throws Exception {
        var config = tempDir.resolve("invalid.yaml");
        Files.writeString(config, "stateStore:\n  password: \"SYNTHETIC_REVIEW_PASSWORD\" oops\n");
        var output = tempDir.resolve("startup.log");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-preview", "-cp", System.getProperty("java.class.path"),
                "io.github.pactproject.app.Main", config.toString(), tempDir.toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1, process.exitValue());
            var log = Files.readString(output);
            assertFalse(log.contains("SYNTHETIC_REVIEW_PASSWORD"));
            assertTrue(log.contains("invalid.yaml") && log.contains("line 2, column "), log);
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void rejectsInvalidYaml()
            throws Exception
    {
        Path file = tempDir.resolve("pact.yaml");

        Files.writeString(
                file,
                """
                stateProvider:
                  type: [broken
                """
        );

        assertThrows(
                PactConfigException.class,
                () -> new PactConfigLoader().load(file)
        );
    }

    @Test
    void rejectsMissingFile()
    {
        Path file = tempDir.resolve("missing.yaml");

        assertThrows(
                PactConfigException.class,
                () -> new PactConfigLoader().load(file)
        );
    }

    @Test
    void substitutesEnvironmentVariablesAfterYamlParsing()
            throws Exception
    {
        Path file = tempDir.resolve("pact-env.yaml");
        Files.writeString(
                file,
                """
                stateProvider:
                  type: kubernetes
                  config: {}
                backends:
                  - id: database
                    type: postgresql
                    config:
                      password: "${DB_PASSWORD}"
                      jdbc-url: "jdbc:postgresql://${DB_HOST}:5432/postgres"
                """
        );

        PactConfig config = new PactConfigLoader(name -> switch (name) {
            case "DB_PASSWORD" -> "p:a\\\"ss";
            case "DB_HOST" -> "db.internal";
            default -> null;
        }).load(file);

        assertEquals(
                "p:a\\\"ss",
                config.backends().getFirst().config().get("password")
        );
        assertEquals(
                "jdbc:postgresql://db.internal:5432/postgres",
                config.backends().getFirst().config().get("jdbc-url")
        );
    }

    @Test
    void rejectsUnsetEnvironmentVariables()
            throws Exception
    {
        Path file = tempDir.resolve("pact-unset-env.yaml");
        Files.writeString(
                file,
                """
                stateProvider:
                  type: kubernetes
                  config: {}
                backends:
                  - id: database
                    type: postgresql
                    config:
                      password: "${MISSING_PASSWORD}"
                """
        );

        PactConfigException exception = assertThrows(
                PactConfigException.class,
                () -> new PactConfigLoader(name -> null).load(file)
        );
        assertEquals(
                true,
                exception.getMessage()
                        .contains("MISSING_PASSWORD")
        );
    }
}
