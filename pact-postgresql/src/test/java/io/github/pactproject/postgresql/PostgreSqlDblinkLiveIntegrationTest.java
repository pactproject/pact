package io.github.pactproject.postgresql;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.github.pactproject.api.Access;
import io.github.pactproject.api.Backend;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.Resource;
import io.github.pactproject.api.exception.BackendOperationException;
import io.github.pactproject.core.PactCore;
import io.github.pactproject.core.exception.ApplyException;
import io.github.pactproject.kubernetes.KubernetesStateProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.postgresql.util.PasswordUtil;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Two disposable SCRAM-authenticated clusters from integration/compose.dblink.yaml. */
@EnabledIfSystemProperty(named = "pact.dblink.integration", matches = "true")
@EnableKubernetesMockClient(crud = true)
class PostgreSqlDblinkLiveIntegrationTest {
    private static final String ADMIN_PASSWORD = "pact-disposable-dblink";
    private static final ResourceDefinitionContext CR = new ResourceDefinitionContext.Builder()
            .withGroup("com.example.ru").withVersion("v1").withPlural("dataaccesses")
            .withKind("DataAccess").withNamespaced(true).build();
    private KubernetesClient kubernetesClient;

    private static final Backend FAILING_BACKEND = new Backend() {
        public String id() { return "zz-failure"; }
        public void apply(PactState state) throws BackendOperationException {
            if (!state.accesses().isEmpty()) throw new BackendOperationException("Injected later apply failure");
        }
    };

    @Test
    void precomputedVerifierEnablesRemoteSelectAndRemovingMappingRevokesNewConnections() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String database = "db_" + suffix;
        String role = "app_" + suffix;
        String password = UUID.randomUUID().toString();
        var local = new Cluster("db-a", "PACT_IT_DBLINK_LOCAL_PORT", "35431");
        var remote = new Cluster("db-b", "PACT_IT_DBLINK_REMOTE_PORT", "35432");
        try (Connection localAdmin = local.admin("postgres"); Connection remoteAdmin = remote.admin("postgres")) {
            assertNotEquals(scalar(localAdmin, "SELECT system_identifier FROM pg_control_system()"),
                    scalar(remoteAdmin, "SELECT system_identifier FROM pg_control_system()"));
            execute(localAdmin, "CREATE DATABASE " + database);
            try {
                execute(remoteAdmin, "CREATE DATABASE " + database);
                try (Connection a = local.admin(database); Connection b = remote.admin(database);
                     var core = new PactCore(List.of(local.backend(), remote.backend(), FAILING_BACKEND))) {
                    execute(a, "CREATE EXTENSION dblink");
                    execute(a, "CREATE SERVER app_link FOREIGN DATA WRAPPER dblink_fdw OPTIONS "
                            + "(host 'db-b', dbname '" + database + "', options '-csearch_path=', use_scram_passthrough 'true')");
                    execute(b, "CREATE TABLE public.documents AS SELECT 42 AS id");
                    execute(b, "CREATE TABLE public.private_documents AS SELECT 43 AS id");
                    String verifier = PasswordUtil.encodeScramSha256(password.toCharArray());
                    var secret = kubernetesClient.secrets().inNamespace("default")
                            .resource(new SecretBuilder().withNewMetadata().withName("login").endMetadata()
                                    .addToData("verifier", Base64.getEncoder().encodeToString(
                                            verifier.getBytes(StandardCharsets.UTF_8))).build()).create();
                    var declaration = new GenericKubernetesResource();
                    declaration.setApiVersion("com.example.ru/v1");
                    declaration.setKind("DataAccess");
                    declaration.setMetadata(new ObjectMetaBuilder().withNamespace("default").withName("app").build());
                    var localRule = Map.of(local.id(), Map.of("database", database, "foreignServer", "app_link"),
                            "access", List.of(Map.of("users", List.of(role), "userMapping", Map.of("remoteUser", role),
                                    "permissions", Map.of("foreignServer", List.of("USAGE")))));
                    var remoteRule = Map.of(remote.id(), Map.of("database", database, "schema", "public", "table", "documents"),
                            "access", List.of(Map.of("users", List.of(role), "permissions", Map.of(
                                    "database", List.of("CONNECT"), "schema", List.of("USAGE"), "table", List.of("SELECT")))));
                    var identities = List.of(Map.of("name", role, "backends", List.of(local.id(), remote.id()),
                            "passwordSecretRef", Map.of("name", "login", "key", "verifier")));
                    declaration.setAdditionalProperty("spec", Map.of("identities", identities, "resources", List.of(localRule, remoteRule)));
                    var declarations = kubernetesClient.genericKubernetesResources(CR).inNamespace("default");
                    declarations.resource(declaration).create();
                    var provider = new KubernetesStateProvider(kubernetesClient);
                    PactState desired = provider.load();
                    var initialFailure = new HashSet<>(desired.accesses());
                    initialFailure.add(new Access("probe", new Resource(FAILING_BACKEND.id(), Map.of("name", "fault")), Map.of()));
                    assertThrows(ApplyException.class, () -> core.apply(new PactState(initialFailure, desired.identities())));
                    assertEquals("0", scalar(a, "SELECT count(*) FROM pg_user_mappings WHERE srvname='app_link'"));
                    core.apply(desired);
                    String mappingVersionSql = "SELECT xmin::text FROM pg_user_mapping WHERE umserver="
                            + "(SELECT oid FROM pg_foreign_server WHERE srvname='app_link')";
                    String mappingVersion = scalar(a, mappingVersionSql);
                    execute(a, "CREATE TABLE local_only(id integer)");
                    execute(a, "GRANT SELECT ON local_only TO " + role);
                    core.reapply(desired);
                    assertEquals(mappingVersion, scalar(a, mappingVersionSql));
                    assertEquals("true", scalar(a, "SELECT has_table_privilege('" + role + "', 'local_only', 'SELECT')::text"));
                    assertEquals(secret.getMetadata().getResourceVersion(), kubernetesClient.secrets().inNamespace("default")
                            .withName("login").get().getMetadata().getResourceVersion());
                    assertEquals("user=" + role, scalar(a, "SELECT array_to_string(umoptions, ',') "
                            + "FROM pg_user_mappings WHERE srvname='app_link' AND usename='" + role + "'"));
                    try (var login = local.login(database, role, password)) {
                        assertEquals("42", throughLink(login, "documents"));
                        assertThrows(SQLException.class, () -> throughLink(login, "private_documents"));
                    }
                    declarations.withName("app").edit(cr -> {
                        cr.setAdditionalProperty("spec", Map.of("identities", identities, "resources", List.of(remoteRule)));
                        return cr;
                    });
                    PactState removed = provider.load();
                    var failing = new HashSet<>(removed.accesses());
                    failing.add(new Access("probe", new Resource(FAILING_BACKEND.id(), Map.of("name", "fault")), Map.of()));
                    assertThrows(ApplyException.class, () -> core.apply(new PactState(failing, removed.identities())));
                    try (var login = local.login(database, role, password)) {
                        assertEquals("42", throughLink(login, "documents"));
                    }
                    core.apply(removed);
                    assertEquals("0", scalar(a, "SELECT count(*) FROM pg_user_mappings WHERE srvname='app_link'"));
                    assertEquals("true", scalar(a, "SELECT has_table_privilege('" + role + "', 'local_only', 'SELECT')::text"));
                    assertEquals("false", scalar(a, "SELECT has_server_privilege('" + role + "', 'app_link', 'USAGE')::text"));
                    try (var login = local.login(database, role, password)) {
                        assertThrows(SQLException.class, () -> throughLink(login, "documents"));
                    }
                    try (var login = remote.login(database, role, password)) {
                        assertEquals("42", scalar(login, "SELECT id FROM public.documents"));
                    }
                    execute(a, "CREATE USER MAPPING FOR " + role + " SERVER app_link OPTIONS (user 'manual')");
                    assertThrows(ApplyException.class, () -> core.apply(desired));
                    assertEquals("user=manual", scalar(a, "SELECT umoptions[1] FROM pg_user_mappings WHERE srvname='app_link'"));
                    execute(a, "DROP USER MAPPING FOR " + role + " SERVER app_link");
                    var localDesired = new PactState(desired.accesses().stream()
                            .filter(access -> local.id().equals(access.resource().backendId()))
                            .collect(java.util.stream.Collectors.toSet()));
                    try (var backend = local.backend()) {
                        var transaction = backend.prepareTransaction(PactState.empty(), localDesired);
                        execute(a, "DROP SERVER app_link");
                        execute(a, "CREATE SERVER app_link FOREIGN DATA WRAPPER dblink_fdw");
                        assertThrows(BackendOperationException.class, transaction::apply);
                        assertEquals("0", scalar(a, "SELECT count(*) FROM pg_user_mappings WHERE srvname='app_link'"));
                    }
                } finally {
                    execute(remoteAdmin, "DROP DATABASE IF EXISTS " + database);
                    execute(remoteAdmin, "DROP ROLE IF EXISTS " + role);
                }
            } finally {
                execute(localAdmin, "DROP DATABASE IF EXISTS " + database);
                execute(localAdmin, "DROP ROLE IF EXISTS " + role);
            }
        }
    }

    private record Cluster(String id, String portVariable, String defaultPort) {
        String url(String database) {
            int port = Integer.parseInt(System.getenv().getOrDefault(portVariable, defaultPort));
            return "jdbc:postgresql://127.0.0.1:" + port + "/" + database;
        }
        Connection admin(String database) throws SQLException { return login(database, "postgres", ADMIN_PASSWORD); }
        Connection login(String database, String user, String password) throws SQLException {
            return DriverManager.getConnection(url(database), user, password);
        }
        Backend backend() {
            return new PostgreSqlBackendFactory().create(id, Map.of("jdbc-url", url("postgres"),
                    "username", "postgres", "password", ADMIN_PASSWORD));
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) { statement.execute(sql); }
    }

    private static String scalar(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getString(1);
        }
    }

    private static String throughLink(Connection connection, String table) throws SQLException {
        return scalar(connection, "SELECT id FROM public.dblink('app_link', 'SELECT id FROM public."
                + table + "') AS result(id integer)");
    }
}
