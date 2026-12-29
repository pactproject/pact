package io.github.pactproject.app;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

final class PreviewHttpServer implements AutoCloseable {
    static final String USAGE = "Usage: pact-preview-serve <config> <plugins-directory> <backend-id> <port>"
            + " (set PACT_PREVIEW_TOKEN)";
    private static final String ROUTE = "/v1/preview";
    private static final int MAX_REQUEST_BYTES = 1_048_576;
    private static final int MAX_EDITS = 100;
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(64).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    private final HttpServer server;
    private final Path config;
    private final Path pluginsDirectory;
    private final String backendId;
    private final byte[] authorization;

    private final PreviewCommand preview;

    PreviewHttpServer(int port, Path config, Path pluginsDirectory, String backendId, String token, PreviewCommand preview)
            throws IOException {
        if (token == null || !token.matches("[A-Za-z0-9._~+/-]{32,256}={0,2}")) {
            throw new IllegalArgumentException("Invalid preview bearer token");
        }
        this.preview = preview;
        this.config = config;
        this.pluginsDirectory = pluginsDirectory;
        this.backendId = backendId;
        this.authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 16);
        server.createContext("/", this::handle);
        server.start();
    }

    static int run(String[] args, PrintStream error) {
        try {
            if (args.length != 4 || args[2].isBlank()) {
                throw new IllegalArgumentException();
            }
            int port = Integer.parseInt(args[3]);
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException();
            }
            var service = start(port, Path.of(args[0]), Path.of(args[1]), args[2], System.getenv("PACT_PREVIEW_TOKEN"));
            Runtime.getRuntime().addShutdownHook(new Thread(service::close, "pact-preview-shutdown"));
            error.printf("PACT preview listening on 127.0.0.1:%d%n", service.port());
            return 0;
        } catch (IllegalArgumentException failure) {
            error.println(USAGE);
            return 2;
        } catch (IOException failure) {
            error.println("Could not start the PACT preview listener");
            return 1;
        }
    }

    static PreviewHttpServer start(int port, Path config, Path pluginsDirectory, String backendId, String token)
            throws IOException {
        return new PreviewHttpServer(port, config, pluginsDirectory, backendId, token, new PreviewCommand());
    }

    int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(1);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!authorized(exchange)) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                error(exchange, 401, "unauthorized");
                return;
            }
            if (!ROUTE.equals(exchange.getRequestURI().getRawPath())
                    || exchange.getRequestURI().getRawQuery() != null) {
                error(exchange, 404, "not_found");
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "POST");
                error(exchange, 405, "method_not_allowed");
                return;
            }
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (contentType == null || !contentType.split(";", 2)[0].strip().equalsIgnoreCase("application/json")
                    || exchange.getRequestHeaders().containsKey("Content-Encoding")) {
                error(exchange, 415, "unsupported_media_type");
                return;
            }
            byte[] body = exchange.getRequestBody().readNBytes(MAX_REQUEST_BYTES + 1);
            if (body.length > MAX_REQUEST_BYTES) {
                error(exchange, 413, "request_too_large");
                return;
            }
            Request request;
            try {
                request = parse(JSON.readTree(body));
            } catch (JsonProcessingException | IllegalArgumentException failure) {
                error(exchange, 400, "invalid_request");
                return;
            }
            PreviewCommand.Report report;
            try {
                report = observe(request);
            } catch (PactApplicationException failure) {
                error(exchange, 422, "preview_failed");
                return;
            } catch (Exception failure) {
                // Parser, configuration and adapter exceptions can contain secrets.
                error(exchange, 500, "internal_error");
                return;
            }
            respond(exchange, 200, report);
        }
    }

    private boolean authorized(HttpExchange exchange) {
        var headers = exchange.getRequestHeaders().get("Authorization");
        return headers != null && headers.size() == 1
                && MessageDigest.isEqual(authorization, headers.getFirst().getBytes(StandardCharsets.UTF_8));
    }

    private PreviewCommand.Report observe(Request request) throws Exception {
        // The provider accepts paths for CLI manifests. Only server-created files
        // are used here, and response labels come from validated resource keys.
        var files = new ArrayList<Path>();
        try {
            for (JsonNode manifest : request.upserts()) {
                Path file = Files.createTempFile("pact-preview-", ".json");
                files.add(file);
                JSON.writeValue(file.toFile(), manifest);
            }
            return preview.observe(new PreviewCommand.Options(config, pluginsDirectory, backendId,
                    files, request.deletes()), request.upsertNames());
        } finally {
            for (Path file : files) {
                Files.deleteIfExists(file);
            }
        }
    }

    private static Request parse(JsonNode body) {
        if (body == null || !body.isObject()
                || body.size() != (body.has("upserts") ? 1 : 0) + (body.has("deletes") ? 1 : 0)) {
            throw new IllegalArgumentException();
        }
        JsonNode upserts = body.path("upserts");
        JsonNode deletes = body.path("deletes");
        if ((!upserts.isMissingNode() && !upserts.isArray()) || (!deletes.isMissingNode() && !deletes.isArray())
                || upserts.size() + deletes.size() > MAX_EDITS) {
            throw new IllegalArgumentException();
        }

        var keys = new HashSet<String>();
        var manifests = new ArrayList<JsonNode>();
        var upsertNames = new ArrayList<String>();
        var deletions = new ArrayList<String>();
        for (JsonNode item : upserts) {
            JsonNode namespace = item.at("/metadata/namespace");
            JsonNode name = item.at("/metadata/name");
            if (!item.isObject() || item.size() != 4 || !item.path("apiVersion").isTextual()
                    || !"DataAccess".equals(item.path("kind").asText())
                    || !item.path("spec").isObject() || !namespace.isTextual() || !name.isTextual()) {
                throw new IllegalArgumentException();
            }
            String key = namespace.textValue() + "/" + name.textValue();
            validateKey(key, keys);
            var manifest = JSON.createObjectNode();
            manifest.set("apiVersion", item.get("apiVersion"));
            manifest.put("kind", "DataAccess");
            manifest.putObject("metadata").put("namespace", namespace.textValue()).put("name", name.textValue());
            manifest.set("spec", item.get("spec"));
            manifests.add(manifest);
            upsertNames.add(key);
        }
        for (JsonNode item : deletes) {
            if (!item.isTextual()) {
                throw new IllegalArgumentException();
            }
            String key = item.textValue();
            validateKey(key, keys);
            deletions.add(key);
        }
        return new Request(manifests, upsertNames, deletions);
    }

    private static void validateKey(String key, HashSet<String> keys) {
        String label = "[a-z0-9](?:[-a-z0-9]*[a-z0-9])?";
        if (key.length() > 317 || !key.matches(label + "/" + label + "(?:\\." + label + ")*")
                || key.indexOf('/') > 63 || key.length() - key.indexOf('/') - 1 > 253 || !keys.add(key)) {
            throw new IllegalArgumentException();
        }
    }

    private static void error(HttpExchange exchange, int status, String code) throws IOException {
        respond(exchange, status, Map.of("error", code));
    }

    private static void respond(HttpExchange exchange, int status, Object result) throws IOException {
        byte[] response = JSON.writeValueAsBytes(result);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, response.length);
        exchange.getResponseBody().write(response);
    }

    private record Request(List<JsonNode> upserts, List<String> upsertNames, List<String> deletes) {}
}
