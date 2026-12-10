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
import io.github.pactproject.api.exception.BackendOperationException;
import io.github.pactproject.api.Resource;
import io.github.pactproject.api.value.Value;
import io.github.pactproject.core.PactCore;
import io.github.pactproject.core.exception.ApplyException;
import io.github.pactproject.kubernetes.KubernetesStateProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PasswordUtil;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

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
    void precomputedVerifierEnablesPassThroughAndCleanupPreservesDeveloperMappings() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String database = "db_" + suffix;
        String role = "app_" + suffix;
        String developer = "developer_" + suffix;
        String password = UUID.randomUUID().toString();
        String developerPassword = UUID.randomUUID().toString();
        var local = new Cluster("db-a", "PACT_IT_DBLINK_LOCAL_PORT", "35431");
        var remote = new Cluster("db-b", "PACT_IT_DBLINK_REMOTE_PORT", "35432");
        try (Connection localAdmin = local.admin("postgres"); Connection remoteAdmin = remote.admin("postgres")) {
            assertNotEquals(scalar(localAdmin, "SELECT system_identifier FROM pg_control_system()"),
                    scalar(remoteAdmin, "SELECT system_identifier FROM pg_control_system()"));
            execute(localAdmin, "CREATE DATABASE " + database);
            execute(localAdmin, "CREATE ROLE " + developer + " LOGIN PASSWORD '" + developerPassword + "'");
            try {
                execute(remoteAdmin, "CREATE DATABASE " + database);
                try (Connection a = local.admin(database); Connection b = remote.admin(database);
                     var core = new PactCore(List.of(local.backend(), remote.backend(), FAILING_BACKEND))) {
                    assertEquals("false", scalar(a, "SELECT trusted::text FROM pg_available_extension_versions "
                            + "WHERE name='dblink' AND version=(SELECT default_version FROM pg_available_extensions WHERE name='dblink')"));
                    execute(a, "GRANT CREATE ON DATABASE " + database + " TO " + developer);
                    execute(a, "GRANT CREATE ON SCHEMA public TO " + developer);
                    try (var developerLogin = local.login(database, developer, developerPassword)) {
                        SQLException extensionError = assertThrows(SQLException.class,
                                () -> execute(developerLogin, "CREATE EXTENSION dblink"));
                        assertTrue(extensionError.getMessage().toLowerCase(Locale.ROOT).contains("superuser"),
                                extensionError.getMessage());
                    }
                    execute(a, "REVOKE CREATE ON DATABASE " + database + " FROM " + developer);
                    execute(a, "REVOKE CREATE ON SCHEMA public FROM " + developer);
                    execute(a, "CREATE EXTENSION dblink");
                    execute(a, "REVOKE USAGE ON FOREIGN DATA WRAPPER dblink_fdw FROM PUBLIC");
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
                    var developerRule = Map.of(local.id(), Map.of("database", database,
                                    "foreignDataWrapper", "dblink_fdw"),
                            "access", List.of(Map.of("users", List.of(developer), "permissions",
                                    Map.of("foreignDataWrapper", List.of("USAGE")))));
                    var developerConnect = Map.of(local.id(), Map.of("database", database),
                            "access", List.of(Map.of("users", List.of(developer), "permissions",
                                    Map.of("database", List.of("CONNECT")))));
                    declaration.setAdditionalProperty("spec", Map.of("resources", List.of(developerRule, developerConnect)));
                    var declarations = kubernetesClient.genericKubernetesResources(CR).inNamespace("default");
                    declarations.resource(declaration).create();
                    var provider = new KubernetesStateProvider(kubernetesClient);
                    PactState wrapperAccess = provider.load();
                    assertEquals("false", scalar(a, "SELECT has_foreign_data_wrapper_privilege('" + developer
                            + "', 'dblink_fdw', 'USAGE')::text"));
                    core.apply(wrapperAccess);
                    assertEquals("true", scalar(a, "SELECT has_foreign_data_wrapper_privilege('" + developer
                            + "', 'dblink_fdw', 'USAGE')::text"));
                    assertEquals("false", scalar(a, "SELECT has_database_privilege('" + developer
                            + "', '" + database + "', 'CREATE')::text"));
                    try (var developerLogin = local.login(database, developer, developerPassword)) {
                        execute(developerLogin, "CREATE SERVER app_link FOREIGN DATA WRAPPER dblink_fdw OPTIONS "
                                + "(host 'db-b', dbname '" + database + "', options '-csearch_path=', use_scram_passthrough 'true')");
                        assertEquals(developer, scalar(developerLogin,
                                "SELECT srvowner::regrole::text FROM pg_foreign_server WHERE srvname='app_link'"));
                    }
                    var localRule = Map.of(local.id(), Map.of("database", database, "foreignServer", "app_link"),
                            "access", List.of(Map.of("users", List.of(role), "permissions",
                                    Map.of("foreignServer", List.of("USAGE")))));
                    var localDbRule = Map.of(local.id(), Map.of("database", database, "schema", "public"),
                            "access", List.of(
                                    Map.of("users", List.of(role), "permissions", Map.of(
                                            "database", List.of("CONNECT"), "schema", List.of("USAGE"))),
                                    Map.of("users", List.of(developer), "permissions",
                                            Map.of("database", List.of("CONNECT")))));
                    var dblinkRoutineRule = Map.of(local.id(), Map.of("database", database,
                                    "schema", "public", "function", "dblink(text, text)"),
                            "access", List.of(Map.of("users", List.of(role), "permissions",
                                    Map.of("function", List.of("EXECUTE")))));
                    var remoteRule = Map.of(remote.id(), Map.of("database", database, "schema", "public", "table", "documents"),
                            "access", List.of(Map.of("users", List.of(role), "permissions", Map.of(
                                    "database", List.of("CONNECT"), "schema", List.of("USAGE"), "table", List.of("SELECT")))));
                    var identities = List.of(Map.of("name", role, "backends", List.of(local.id(), remote.id()),
                            "passwordSecretRef", Map.of("name", "login", "key", "verifier")));
                    declaration.setAdditionalProperty("spec", Map.of("identities", identities,
                            "resources", List.of(developerRule, localDbRule)));
                    declarations.withName("app").edit(cr -> {
                        cr.setAdditionalProperty("spec", Map.of("identities", identities,
                                "resources", List.of(developerRule, localDbRule)));
                        return cr;
                    });
                    PactState identityState = provider.load();
                    core.apply(identityState);
                    assertEquals("1", scalar(a, "SELECT count(*) FROM pg_roles WHERE rolname='" + role + "'"));
                    assertEquals("1", scalar(b, "SELECT count(*) FROM pg_roles WHERE rolname='" + role + "'"));
                    try (var localLogin = local.login(database, role, password);
                         var remoteLogin = remote.login(database, role, password)) {
                        assertEquals("1", scalar(localLogin, "SELECT 1"));
                        assertEquals("1", scalar(remoteLogin, "SELECT 1"));
                    }
                    try (var developerLogin = local.login(database, developer, developerPassword)) {
                        execute(developerLogin, "CREATE USER MAPPING FOR " + role + " SERVER app_link OPTIONS (user '" + role + "')");
                    }
                    var mappingVersionSql = "SELECT xmin::text FROM pg_user_mapping WHERE umserver="
                            + "(SELECT oid FROM pg_foreign_server WHERE srvname='app_link') AND umuser=(SELECT oid FROM pg_roles WHERE rolname='" + role + "')";
                    String mappingVersion = scalar(a, mappingVersionSql);
                    declaration.setAdditionalProperty("spec", Map.of("identities", identities,
                            "resources", List.of(developerRule, localRule, localDbRule, dblinkRoutineRule, remoteRule)));
                    declarations.withName("app").edit(cr -> {
                        cr.setAdditionalProperty("spec", Map.of("identities", identities,
                                "resources", List.of(developerRule, localRule, localDbRule, dblinkRoutineRule, remoteRule)));
                        return cr;
                    });
                    PactState desired = provider.load();
                    var initialFailure = new HashSet<>(desired.accesses());
                    initialFailure.add(new Access("probe", new Resource(FAILING_BACKEND.id(), Map.of("name", "fault")), Map.of()));
                    assertThrows(ApplyException.class, () -> core.apply(new PactState(initialFailure, desired.identities())));
                    assertEquals("1", scalar(a, "SELECT count(*) FROM pg_user_mappings WHERE srvname='app_link'"));
                    core.apply(desired);
                    assertEquals(mappingVersion, scalar(a, mappingVersionSql));
                    execute(a, "CREATE TABLE local_only(id integer)");
                    execute(a, "GRANT SELECT ON local_only TO " + role);
                    core.reapply(desired);
                    assertEquals(mappingVersion, scalar(a, mappingVersionSql));
                    assertEquals("false", scalar(a, "SELECT has_table_privilege('" + role + "', 'local_only', 'SELECT')::text"));
                    assertEquals(secret.getMetadata().getResourceVersion(), kubernetesClient.secrets().inNamespace("default")
                            .withName("login").get().getMetadata().getResourceVersion());
                    assertEquals("user=" + role, scalar(a, "SELECT array_to_string(umoptions, ',') "
                            + "FROM pg_user_mappings WHERE srvname='app_link' AND usename='" + role + "'"));
                    try (var developerLogin = local.login(database, developer, developerPassword)) {
                        execute(developerLogin, "CREATE USER MAPPING FOR " + developer
                                + " SERVER app_link OPTIONS (user '" + developer + "')");
                        execute(developerLogin, "DROP USER MAPPING FOR " + developer + " SERVER app_link");
                    }
                    try (var login = local.login(database, role, password)) {
                        assertEquals("1", scalar(login, "SELECT 1"));
                        assertEquals("42", throughLink(login, "documents"));
                        assertThrows(SQLException.class, () -> throughLink(login, "private_documents"));
                    }
                    try (var login = remote.login(database, role, password)) {
                        assertEquals("1", scalar(login, "SELECT 1"));
                        assertEquals("42", scalar(login, "SELECT id FROM public.documents"));
                    }
                    declarations.withName("app").edit(cr -> {
                        cr.setAdditionalProperty("spec", Map.of("identities", identities,
                                "resources", List.of(developerRule, localDbRule, dblinkRoutineRule, remoteRule)));
                        return cr;
                    });
                    PactState removed = provider.load();
                    var failing = new HashSet<>(removed.accesses());
                    failing.add(new Access("probe", new Resource(FAILING_BACKEND.id(), Map.of("name", "fault")), Map.of()));
                    assertThrows(ApplyException.class, () -> core.apply(new PactState(failing, removed.identities())));
                    assertEquals(mappingVersion, scalar(a, mappingVersionSql));
                    try (var login = local.login(database, role, password)) {
                        assertEquals("1", scalar(login, "SELECT 1"));
                        assertEquals("42", throughLink(login, "documents"));
                    }
                    core.apply(removed);
                    assertEquals("1", scalar(a, "SELECT count(*) FROM pg_user_mappings WHERE srvname='app_link'"));
                    assertEquals(mappingVersion, scalar(a, mappingVersionSql));
                    assertEquals("false", scalar(a, "SELECT has_table_privilege('" + role + "', 'local_only', 'SELECT')::text"));
                    assertEquals("false", scalar(a, "SELECT has_server_privilege('" + role + "', 'app_link', 'USAGE')::text"));
                    try (var login = local.login(database, role, password)) {
                        assertEquals("1", scalar(login, "SELECT 1"));
                        assertThrows(SQLException.class, () -> throughLink(login, "documents"));
                    }
                    try (var login = remote.login(database, role, password)) {
                        assertEquals("1", scalar(login, "SELECT 1"));
                        assertEquals("42", scalar(login, "SELECT id FROM public.documents"));
                    }
                    var localDesired = new PactState(desired.accesses().stream()
                            .filter(access -> local.id().equals(access.resource().backendId()))
                            .collect(java.util.stream.Collectors.toSet()));
                    try (var backend = local.backend()) {
                        var transaction = backend.prepareTransaction(PactState.empty(), localDesired);
                        try (var developerLogin = local.login(database, developer, developerPassword)) {
                            execute(developerLogin, "DROP USER MAPPING FOR " + role + " SERVER app_link");
                        }
                        execute(a, "DROP SERVER app_link");
                        execute(a, "CREATE SERVER app_link FOREIGN DATA WRAPPER dblink_fdw");
                        transaction.apply();
                        assertEquals("true", scalar(a, "SELECT has_server_privilege('" + role
                                + "', 'app_link', 'USAGE')::text"));
                        assertEquals("0", scalar(a, "SELECT count(*) FROM pg_user_mappings WHERE srvname='app_link'"));
                    }
                } finally {
                    execute(remoteAdmin, "DROP DATABASE IF EXISTS " + database);
                    execute(remoteAdmin, "DROP ROLE IF EXISTS " + role);
                }
            } finally {
                execute(localAdmin, "DROP DATABASE IF EXISTS " + database);
                execute(localAdmin, "DROP ROLE IF EXISTS " + role);
                execute(localAdmin, "DROP ROLE IF EXISTS " + developer);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void applicationOwnsServerAndMappingWithWrapperUsage(boolean ownsLocalDatabase) throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String database = "db_" + suffix;
        String app = "app_" + suffix;
        String password = UUID.randomUUID().toString();
        String verifier = PasswordUtil.encodeScramSha256(password.toCharArray());
        var local = new Cluster("db-a", "PACT_IT_DBLINK_LOCAL_PORT", "35431");
        var remote = new Cluster("db-b", "PACT_IT_DBLINK_REMOTE_PORT", "35432");
        try (var localAdmin = local.admin("postgres"); var remoteAdmin = remote.admin("postgres")) {
            try {
                String createRole = "CREATE ROLE " + app + " LOGIN PASSWORD '" + verifier + "'";
                execute(localAdmin, createRole);
                execute(remoteAdmin, createRole);
                execute(localAdmin, "CREATE DATABASE " + database + (ownsLocalDatabase ? " OWNER " + app : ""));
                execute(remoteAdmin, "CREATE DATABASE " + database);
                try (var a = local.admin(database); var b = remote.admin(database);
                     var core = new PactCore(List.of(local.backend(), remote.backend()))) {
                    execute(a, "CREATE EXTENSION dblink");
                    execute(a, "REVOKE USAGE ON FOREIGN DATA WRAPPER dblink_fdw FROM PUBLIC");
                    execute(b, "CREATE TABLE public.documents AS SELECT 42 AS id");
                    String createServer = "CREATE SERVER app_link FOREIGN DATA WRAPPER dblink_fdw OPTIONS "
                            + "(host 'db-b', dbname '" + database + "', options '-csearch_path=', use_scram_passthrough 'true')";
                    try (var login = local.login(database, app, password)) {
                        assertEquals(Boolean.toString(ownsLocalDatabase), scalar(login,
                                "SELECT (datdba = current_user::regrole)::text FROM pg_database "
                                        + "WHERE datname=current_database()"));
                        assertEquals("false", scalar(login,
                                "SELECT has_foreign_data_wrapper_privilege('dblink_fdw', 'USAGE')::text"));
                        var denied = assertThrows(SQLException.class, () -> execute(login, createServer));
                        assertEquals("42501", denied.getSQLState());
                        assertTrue(denied.getMessage().contains("dblink_fdw"), denied::getMessage);
                    }

                    var desired = new PactState(Set.of(
                            access(app, local.id(), Map.of("database", database, "foreignDataWrapper", "dblink_fdw"),
                                    Map.of("foreignDataWrapper", List.of("USAGE"))),
                            access(app, local.id(), Map.of("database", database, "schema", "public",
                                            "function", "dblink(text, text)"),
                                    Map.of("database", List.of("CONNECT"), "schema", List.of("USAGE"),
                                            "function", List.of("EXECUTE"))),
                            access(app, remote.id(), Map.of("database", database, "schema", "public", "table", "documents"),
                                    Map.of("database", List.of("CONNECT"), "schema", List.of("USAGE"),
                                            "table", List.of("SELECT")))));
                    core.apply(desired);
                    try (var login = local.login(database, app, password)) {
                        assertEquals("true", scalar(login,
                                "SELECT has_foreign_data_wrapper_privilege('dblink_fdw', 'USAGE')::text"));
                        execute(login, createServer);
                        execute(login, "CREATE USER MAPPING FOR CURRENT_USER SERVER app_link OPTIONS (user '" + app + "')");
                    }

                    String serverState = "SELECT srvowner::regrole::text || ':' || COALESCE(srvacl::text, 'default') "
                            + "FROM pg_foreign_server WHERE srvname='app_link'";
                    String mappingState = "SELECT xmin::text || ':' || array_to_string(umoptions, ',') "
                            + "FROM pg_user_mapping WHERE umserver=(SELECT oid FROM pg_foreign_server "
                            + "WHERE srvname='app_link') AND umuser='" + app + "'::regrole";
                    assertEquals(app + ":default", scalar(a, serverState));
                    String mapping = scalar(a, mappingState);
                    assertTrue(mapping.endsWith(":user=" + app));
                    try (var localLogin = local.login(database, app, password);
                         var remoteLogin = remote.login(database, app, password)) {
                        assertEquals(app, scalar(localLogin, "SELECT current_user"));
                        assertEquals("42", scalar(remoteLogin, "SELECT id FROM public.documents"));
                        assertEquals("42", throughLink(localLogin, "documents"));
                    }

                    var withServerUsage = new HashSet<>(desired.accesses());
                    withServerUsage.add(access(app, local.id(), Map.of("database", database, "foreignServer", "app_link"),
                            Map.of("foreignServer", List.of("USAGE"))));
                    core.apply(new PactState(withServerUsage));
                    core.apply(desired);
                    core.reapply(desired);
                    assertEquals(app + ":default", scalar(a, serverState));
                    assertEquals(mapping, scalar(a, mappingState));
                    try (var login = local.login(database, app, password)) {
                        assertEquals("42", throughLink(login, "documents"));
                    }
                }
            } finally {
                execute(localAdmin, "DROP DATABASE IF EXISTS " + database);
                execute(remoteAdmin, "DROP DATABASE IF EXISTS " + database);
                execute(localAdmin, "DROP ROLE IF EXISTS " + app);
                execute(remoteAdmin, "DROP ROLE IF EXISTS " + app);
            }
        }
    }

    private static Access access(String principal, String backend, Map<String, String> target,
            Map<String, List<String>> permissions) {
        var permissionValues = permissions.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
                entry -> Value.set(entry.getValue().stream().map(Value::string).collect(Collectors.toSet()))));
        return new Access(principal, new Resource(backend, target),
                Map.of("permissions", Value.object(permissionValues)));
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
