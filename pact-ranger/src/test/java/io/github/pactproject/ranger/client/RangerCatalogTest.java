package io.github.pactproject.ranger.client;
import io.github.pactproject.ranger.RangerUnits;

import io.github.pactproject.core.UnitSession;
import io.github.pactproject.api.PactState;

import com.sun.net.httpserver.HttpServer;
import io.github.pactproject.api.exception.BackendException;
import io.github.pactproject.ranger.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class RangerCatalogTest {
    @org.junit.jupiter.api.Test
    void unitServiceDiscoveryChecksNameAndPhysicalId() throws Exception {
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            var body = switch (calls.incrementAndGet()) {
                case 1 -> "{\"id\":12,\"guid\":\"it-service\",\"name\":\"service\",\"type\":\"ozone\"}";
                case 2 -> "{\"id\":12,\"name\":\"other\",\"type\":\"ozone\"}";
                default -> "{\"name\":\"service\",\"type\":\"ozone\"}";
            };
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var client = new RangerHttpClient(config(server));
            assertEquals(12L, client.getService("service").id());
            assertThrows(io.github.pactproject.ranger.api.RangerClientException.class, () -> client.getService("service"));
            assertThrows(io.github.pactproject.ranger.api.RangerClientException.class, () -> client.getService("service"));
        } finally { server.stop(0); }
    }

    @ParameterizedTest @ValueSource(strings = {"{}", "{\"resources\":[],\"accessTypes\":[{\"name\":\"read\"}]}",
            "{\"resources\":[{\"name\":\"volume\"},{\"name\":\"volume\"}],\"accessTypes\":[{\"name\":\"read\"}]}",
            "{\"resources\":[{\"name\":\"volume\"}],\"accessTypes\":[{\"name\":\"read\"},{\"name\":\"read\"}]}"})
    void malformedServiceDefinitionCannotReachPolicyWrites(String definition) throws Exception {
        var mutations = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (!exchange.getRequestMethod().equals("GET")) mutations.incrementAndGet();
            byte[] bytes = (exchange.getRequestURI().getPath().contains("definitions")
                    ? definition : "{\"id\":12,\"guid\":\"it-service\",\"name\":\"service\",\"type\":\"ozone\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        try {
            var config = config(server);
            assertThrows(io.github.pactproject.spi.BackendException.class, () -> new UnitSession(new RangerUnits("warehouse", config, new RangerHttpClient(config)))
                    .apply(policy()));
            assertEquals(0, mutations.get());
        } finally { server.stop(0); }
    }

    @ParameterizedTest @ValueSource(strings = {"array", "policies", "list"})
    void readsCompleteCatalogAcrossEverySupportedEnvelope(String envelope) throws Exception {
        var calls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            int page = calls.incrementAndGet();
            String array = page <= 2 ? "[{\"id\":" + page + ",\"name\":\"policy-" + page + "\"}]" : "[]";
            String body = envelope.equals("array") ? array : "{\"" + envelope + "\":" + array + ",\"totalCount\":2}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        try {
            // The server caps each page at one policy, including when it omits the total.
            assertEquals(2, new RangerHttpClient(config(server)).getPolicies("service", 20).size());
            assertEquals(envelope.equals("array") ? 3 : 2, calls.get());
        } finally { server.stop(0); }
    }

    @ParameterizedTest @ValueSource(strings = {"http", "json", "repeat", "empty", "changedTotal", "missingId", "shortArray"})
    void incompleteActualCatalogPreventsEveryBackendWrite(String failure) throws Exception {
        var pages = new AtomicInteger();
        var mutations = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (!exchange.getRequestMethod().equals("GET")) mutations.incrementAndGet();
            boolean policies = exchange.getRequestURI().getPath().endsWith("/policy");
            boolean first = policies && pages.incrementAndGet() == 1;
            String body;
            if (!policies) body = exchange.getRequestURI().getPath().contains("definitions")
                    ? "{\"name\":\"ozone\",\"resources\":[{\"name\":\"volume\"}],\"accessTypes\":[{\"name\":\"read\"}]}"
                    : "{\"id\":12,\"guid\":\"it-service\",\"name\":\"service\",\"type\":\"ozone\"}";
            else if (first && failure.equals("shortArray")) body = "[{\"id\":1,\"name\":\"policy-1\"}]";
            else if (first) body = "{\"policies\":[{\"id\":1,\"name\":\"policy-1\"}],\"totalCount\":2}";
            else body = switch (failure) {
                case "json" -> "invalid JSON";
                case "repeat" -> "{\"policies\":[{\"id\":1}],\"totalCount\":2}";
                case "empty" -> "{\"policies\":[],\"totalCount\":2}";
                case "changedTotal" -> "{\"policies\":[{\"id\":2}],\"totalCount\":3}";
                case "missingId" -> "{\"policies\":[{}],\"totalCount\":2}";
                default -> "{}";
            };
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(policies && !first && (failure.equals("http") || failure.equals("shortArray"))
                    ? 503 : 200, bytes.length);
            exchange.getResponseBody().write(bytes); exchange.close();
        });
        server.start();
        try {
            var config = config(server);
            var backend = new UnitSession(new RangerUnits("warehouse", config, new RangerHttpClient(config)));
            assertThrows(io.github.pactproject.spi.BackendException.class, () -> backend.apply(policy()));
            assertEquals(2, pages.get());
            assertEquals(0, mutations.get());
        } finally { server.stop(0); }
    }

    private static RangerConfig config(HttpServer server) {
        return new RangerConfig(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/service"),
                "sync", "test-password", "service", 20);
    }
    private static PactState policy() {
        var read = io.github.pactproject.api.value.Value.string("read");
        var permissions = io.github.pactproject.api.value.Value.object(java.util.Map.of(
                "volume", io.github.pactproject.api.value.Value.set(java.util.Set.of(read))));
        return new PactState(java.util.Set.of(new io.github.pactproject.api.Access("alice",
                new io.github.pactproject.api.Resource("warehouse", java.util.Map.of("volume", "warehouse")),
                java.util.Map.of("permissions", permissions))));
    }
}
