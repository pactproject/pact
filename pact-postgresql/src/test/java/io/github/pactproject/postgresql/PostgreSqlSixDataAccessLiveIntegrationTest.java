package io.github.pactproject.postgresql;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.StateReconciler;
import io.github.pactproject.api.WriteScopeVerifier;
import io.github.pactproject.api.exception.StateReconciliationException;
import io.github.pactproject.core.PactCore;
import io.github.pactproject.core.exception.CoreException;
import io.github.pactproject.kubernetes.KubernetesStateProvider;
import io.github.pactproject.kubernetes.config.KubernetesConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** End-to-end reconciliation of the six DataAccess examples in SPEC-SCENARIOS.ru.md. */
@EnabledIfSystemProperty(named = "pact.sixcr.integration", matches = "true")
@EnableKubernetesMockClient(crud = true)
class PostgreSqlSixDataAccessLiveIntegrationTest {
    private static final String GROUP = "dad.consultant.ru";
    private static final String VERSION = "v1";
    private static final String PRODUCT = "dad-product";
    private static final String ODN = "dad-odn1";
    private static final String ADMIN_PASSWORD = "pact-disposable-six-cr";
    private static final Duration WAIT = Duration.ofSeconds(20);
    private static final ResourceDefinitionContext CR = new ResourceDefinitionContext.Builder()
            .withGroup(GROUP).withVersion(VERSION).withPlural("dataaccesses")
            .withKind("DataAccess").withNamespaced(true).build();

    private KubernetesClient kubernetesClient;

    @Test
    void reconcilesSixScenarioResourcesAndPreservesSharedDatabaseAclWhenItsScopeIsReleased() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Names names = new Names(suffix);
        Pg product = new Pg(required("PACT_IT_SIXCR_PRODUCT_JDBC_URL"));
        Pg odn = new Pg(required("PACT_IT_SIXCR_ODN_JDBC_URL"));
        List<String> databases = List.of(names.appDb1, names.appDb2, names.appDb3, names.sharedDb2);
        List<String> odnDatabases = List.of(names.sharedDb1);
        var seeded = new ArrayList<ResourceKey>();
        KubernetesConfig kubeConfig = new KubernetesConfig(GROUP, VERSION, "dataaccesses",
                100, 30, List.of(20L, 50L, 100L), 0);
        PostgreSqlBackendFactory factory = new PostgreSqlBackendFactory();
        try {
            setupProduct(product, names);
            setupOdn(odn, names);
            try (PactCore core = new PactCore(List.of(
                     factory.create(PRODUCT, Map.of("jdbc-url", product.url, "username", product.user(),
                             "password", product.password())),
                     factory.create(ODN, Map.of("jdbc-url", odn.url, "username", odn.user(),
                             "password", odn.password()))));
             KubernetesStateProvider provider = new KubernetesStateProvider(kubernetesClient, kubeConfig)) {
            for (var declaration : declarations(names)) {
                seed(declaration, seeded);
            }
            provider.start(reconciler(core));
            for (ResourceKey key : seeded) await(() -> isReady(resource(key).get()));

            assertScenarioAccess(product, odn, names);

            ResourceKey user1 = new ResourceKey("ns-user-1-" + suffix, "access-user-1-" + suffix);
            resource(user1).delete();
            await(() -> !hasTableSelect(odn, names.sharedDb1, names.user1, names.sharedTable)
                    && hasTableSelect(odn, names.sharedDb1, names.user2, names.sharedTable));
            assertTrue(roleExists(odn, names.user1), "Removing access must not remove the identity");
            assertTrue(roleExists(odn, names.user2));

            ResourceKey user2 = new ResourceKey("ns-user-2-" + suffix, "access-user-2-" + suffix);
            resource(user2).delete();
            await(() -> isAbsent(resource(user2).get()));
            assertTrue(hasTableSelect(odn, names.sharedDb1, names.user2, names.sharedTable),
                    "The final current reference releases shared_db_1 without revoking its committed ACL");
            assertTrue(canRead(odn, names.sharedDb1, names.user2, names.passwords.get(names.user2), names.sharedTable));

            // Removing one role's CR must not affect another role's current declaration in the shared DB.
            assertTrue(hasTableSelect(odn, names.sharedDb1, names.user2, names.sharedTable));
            }
        } finally {
            for (ResourceKey key : seeded) {
                try { resource(key).delete(); }
                catch (RuntimeException ignored) { }
            }
            dropFixture(odn, odnDatabases, names.roles());
            dropFixture(product, databases, names.roles());
        }
    }

    private void assertScenarioAccess(Pg product, Pg odn, Names n) throws Exception {
        assertTrue(canLogin(product, n.appDb1, n.app1, n.passwords.get(n.app1)));
        assertTrue(canLogin(product, n.appDb2, n.app2, n.passwords.get(n.app2)));
        assertTrue(canLogin(product, n.appDb3, n.app3, n.passwords.get(n.app3)));
        assertTrue(canLogin(odn, n.sharedDb1, n.user1, n.passwords.get(n.user1)));
        assertTrue(canLogin(odn, n.sharedDb1, n.user2, n.passwords.get(n.user2)));
        assertTrue(canLogin(product, n.sharedDb2, n.user3, n.passwords.get(n.user3)));

        assertEquals(n.app1, scalar(product.admin(), "SELECT datdba::regrole::text FROM pg_database WHERE datname='" + n.appDb1 + "'"));
        assertEquals(n.app1, scalar(product.admin(n.appDb1), "SELECT nspowner::regrole::text FROM pg_namespace WHERE nspname='public'"));
        assertEquals(n.app3, scalar(product.admin(), "SELECT datdba::regrole::text FROM pg_database WHERE datname='" + n.appDb3 + "'"));
        assertEquals(n.app3, scalar(product.admin(n.appDb3), "SELECT nspowner::regrole::text FROM pg_namespace WHERE nspname='public'"));
        for (String[] principalDb : List.of(new String[] {n.app1, n.appDb1}, new String[] {n.app3, n.appDb3})) {
            try (Connection app = product.login(principalDb[1], principalDb[0], n.passwords.get(principalDb[0]))) {
                assertEquals("42", scalar(app, "SELECT public.scenario_func(41)::text"));
                execute(app, "CALL public.scenario_proc()");
            }
        }

        try (Connection app = product.login(n.appDb2, n.app2, n.passwords.get(n.app2))) {
            assertEquals("true", scalar(app, "SELECT has_database_privilege(current_user, current_database(), 'CONNECT')::text"));
            assertEquals("true", scalar(app, "SELECT has_schema_privilege(current_user, 'public', 'USAGE')::text"));
            assertEquals("true", scalar(app, "SELECT has_schema_privilege(current_user, 'public', 'CREATE')::text"));
            assertEquals("41", scalar(app, "SELECT id FROM public.access_probe WHERE id=41"));
            execute(app, "INSERT INTO public.access_probe(id, payload) VALUES (42, 'before')");
            execute(app, "UPDATE public.access_probe SET payload='after' WHERE id=42");
            assertThrows(SQLException.class, () -> execute(app, "UPDATE public.access_probe SET id=43 WHERE id=42"));
            execute(app, "DELETE FROM public.access_probe WHERE id=42");
            assertEquals("true", scalar(app, "SELECT has_column_privilege(current_user, 'public.access_probe', 'payload', 'UPDATE')::text"));
            assertEquals("true", scalar(app, "SELECT has_sequence_privilege(current_user, 'public.scenario_seq', 'USAGE')::text"));
            assertEquals("true", scalar(app, "SELECT has_sequence_privilege(current_user, 'public.scenario_seq', 'SELECT')::text"));
            assertTrue(Long.parseLong(scalar(app, "SELECT nextval('public.scenario_seq')::text")) > 0);
            assertEquals("42", scalar(app, "SELECT public.scenario_func(41)::text"));
            execute(app, "CALL public.scenario_proc()");
        }
        assertTrue(hasTableSelect(odn, n.sharedDb1, n.user1, n.sharedTable));
        assertTrue(hasTableSelect(odn, n.sharedDb1, n.user2, n.sharedTable));
        assertTrue(canRead(odn, n.sharedDb1, n.user1, n.passwords.get(n.user1), n.sharedTable));
        assertTrue(canRead(odn, n.sharedDb1, n.user2, n.passwords.get(n.user2), n.sharedTable));
        try (Connection app3 = product.login(n.sharedDb2, n.user3, n.passwords.get(n.user3))) {
            assertEquals("true", scalar(app3, "SELECT has_schema_privilege(current_user, 'schema_1', 'USAGE')::text"));
            assertEquals("false", scalar(app3, "SELECT has_schema_privilege(current_user, 'schema_1', 'CREATE')::text"));
        }
    }

    private List<Declaration> declarations(Names n) {
        List<Declaration> result = new ArrayList<>();
        result.add(declaration(n, "ns-app-1-" + n.suffix, "access-app-1-" + n.suffix, PRODUCT, n.app1,
                List.of(
                        grant(PRODUCT, Map.of("database", n.appDb1, "schema", "public"), n.app1,
                                Map.of("ownership", List.of("database", "schema"))),
                        grant(PRODUCT, Map.of("database", n.appDb1, "schema", "public", "function", "*", "owner", "postgres"),
                                n.app1, Map.of("permissions", Map.of("function", List.of("EXECUTE")))),
                        grant(PRODUCT, Map.of("database", n.appDb1, "schema", "public", "procedure", "*", "owner", "postgres"),
                                n.app1, Map.of("permissions", Map.of("procedure", List.of("EXECUTE")))))));
        result.add(declaration(n, "ns-app-2-" + n.suffix, "access-app-2-" + n.suffix, PRODUCT, n.app2,
                app2Resources(n)));
        result.add(declaration(n, "ns-app-3-" + n.suffix, "access-app-3-" + n.suffix, PRODUCT, n.app3,
                List.of(
                        grant(PRODUCT, Map.of("database", n.appDb3, "schema", "public"), n.app3,
                                Map.of("ownership", List.of("database", "schema"))),
                        grant(PRODUCT, Map.of("database", n.appDb3, "schema", "public", "function", "*", "owner", "postgres"),
                                n.app3, Map.of("permissions", Map.of("function", List.of("EXECUTE")))),
                        grant(PRODUCT, Map.of("database", n.appDb3, "schema", "public", "procedure", "*", "owner", "postgres"),
                                n.app3, Map.of("permissions", Map.of("procedure", List.of("EXECUTE")))))));
        result.add(declaration(n, "ns-user-1-" + n.suffix, "access-user-1-" + n.suffix, ODN, n.user1,
                sharedResources(n, n.user1)));
        result.add(declaration(n, "ns-user-2-" + n.suffix, "access-user-2-" + n.suffix, ODN, n.user2,
                sharedResources(n, n.user2)));
        result.add(declaration(n, "ns-user-3-" + n.suffix, "access-user-3-" + n.suffix, PRODUCT, n.user3,
                List.of(grant(PRODUCT, Map.of("database", n.sharedDb2, "schema", "schema_1"), n.user3,
                        Map.of("permissions", Map.of("database", List.of("CONNECT"), "schema", List.of("USAGE")))))));
        return result;
    }

    private List<Map<String, ?>> app2Resources(Names n) {
        return List.of(
                grant(PRODUCT, Map.of("database", n.appDb2, "schema", "public"), n.app2,
                        Map.of("permissions", Map.of("database", List.of("CONNECT"), "schema", List.of("CREATE", "USAGE")))),
                grant(PRODUCT, Map.of("database", n.appDb2, "schema", "public", "table", "*", "owner", "postgres"), n.app2,
                        Map.of("permissions", Map.of("table", List.of("SELECT", "INSERT", "DELETE")))),
                grant(PRODUCT, Map.of("database", n.appDb2, "schema", "public", "table", "access_probe", "column", "payload"), n.app2,
                        Map.of("permissions", Map.of("column", List.of("UPDATE")))),
                grant(PRODUCT, Map.of("database", n.appDb2, "schema", "public", "sequence", "*", "owner", "postgres"), n.app2,
                        Map.of("permissions", Map.of("sequence", List.of("SELECT", "USAGE")))),
                grant(PRODUCT, Map.of("database", n.appDb2, "schema", "public", "function", "*", "owner", "postgres"), n.app2,
                        Map.of("permissions", Map.of("function", List.of("EXECUTE")))),
                grant(PRODUCT, Map.of("database", n.appDb2, "schema", "public", "procedure", "*", "owner", "postgres"), n.app2,
                        Map.of("permissions", Map.of("procedure", List.of("EXECUTE")))));
    }

    private List<Map<String, ?>> sharedResources(Names n, String principal) {
        return List.of(
                grant(ODN, Map.of("database", n.sharedDb1, "schema", "public"), principal,
                        Map.of("permissions", Map.of("database", List.of("CONNECT"), "schema", List.of("USAGE")))),
                grant(ODN, Map.of("database", n.sharedDb1, "schema", "public", "table", "*", "owner", n.creator), principal,
                        Map.of("permissions", Map.of("table", List.of("SELECT")))));
    }

    private Declaration declaration(Names n, String namespace, String name, String backend, String principal,
            List<Map<String, ?>> resources) {
        return new Declaration(namespace, name, principal, backend, "secret-" + n.suffix + "-" + principal.replace('_', '-'),
                n.passwords.get(principal), resources);
    }

    private void seed(Declaration declaration, List<ResourceKey> seeded) {
        kubernetesClient.secrets().inNamespace(declaration.namespace)
                .resource(new SecretBuilder().withNewMetadata().withNamespace(declaration.namespace)
                        .withName(declaration.secretName).endMetadata()
                        .addToData("password", Base64.getEncoder().encodeToString(
                                declaration.password.getBytes(StandardCharsets.UTF_8))).build())
                .create();
        Map<String, Object> identity = Map.of("backend", declaration.backend, "name", declaration.principal,
                "ensure", true, "passwordSecretRef", Map.of("name", declaration.secretName, "key", "password"));
        GenericKubernetesResource cr = new GenericKubernetesResource();
        cr.setApiVersion(GROUP + "/" + VERSION);
        cr.setKind("DataAccess");
        cr.setMetadata(new ObjectMetaBuilder().withName(declaration.name).withNamespace(declaration.namespace).build());
        cr.setAdditionalProperty("spec", Map.of("identities", List.of(identity), "resources", declaration.resources));
        kubernetesClient.genericKubernetesResources(CR).inNamespace(declaration.namespace).resource(cr).create();
        seeded.add(new ResourceKey(declaration.namespace, declaration.name));
    }

    private static Map<String, Object> grant(String backend, Map<String, String> target, String user,
            Map<String, ?> accessOptions) {
        Map<String, Object> resource = new HashMap<>();
        resource.put(backend, target);
        Map<String, Object> access = new HashMap<>();
        access.put("users", List.of(user));
        access.putAll(accessOptions);
        resource.put("access", List.of(access));
        return resource;
    }

    private StateReconciler reconciler(PactCore core) {
        return new StateReconciler() {
            @Override public Set<String> currentSourceBackends() { return core.currentSourceBackends(); }
            @Override public Map<String, String> appliedStateFormats() { return core.appliedStateFormats(); }
            @Override public PactState restoreAppliedSnapshot(String id, PactState state, String format)
                    throws StateReconciliationException {
                try { return core.restoreAppliedSnapshot(id, state, format); }
                catch (CoreException failure) { throw stateFailure(failure); }
            }
            @Override public void restoreAppliedState(PactState state) throws StateReconciliationException {
                try { core.restoreAppliedState(state); }
                catch (CoreException failure) { throw stateFailure(failure); }
            }
            @Override public void apply(PactState state) throws StateReconciliationException {
                try { core.apply(state); }
                catch (CoreException failure) { throw stateFailure(failure); }
            }
            @Override public void reapply(PactState state) throws StateReconciliationException {
                try { core.reapply(state); }
                catch (CoreException failure) { throw stateFailure(failure); }
            }
            @Override public void reconcile(PactState state, Set<String> deferred, boolean force)
                    throws StateReconciliationException {
                try { core.reconcile(state, deferred, force); }
                catch (CoreException failure) { throw stateFailure(failure); }
            }
            @Override public void reconcile(PactState state, Set<String> deferred, boolean force,
                    WriteScopeVerifier verifier) throws StateReconciliationException {
                try { core.reconcile(state, deferred, force, verifier); }
                catch (CoreException failure) { throw stateFailure(failure); }
            }
        };
    }

    private static StateReconciliationException stateFailure(CoreException failure) {
        return new StateReconciliationException(failure.getMessage(), failure, failure.backendId());
    }

    private static void setupProduct(Pg pg, Names n) throws SQLException {
        for (String database : List.of(n.appDb1, n.appDb2, n.appDb3, n.sharedDb2)) createDatabase(pg, database);
        createRole(pg, n.creator, null);
        try (Connection admin = pg.admin(n.appDb1)) {
            execute(admin, "CREATE FUNCTION public.scenario_func(integer) RETURNS integer LANGUAGE SQL IMMUTABLE AS $$ SELECT $1 + 1 $$");
            execute(admin, "CREATE PROCEDURE public.scenario_proc() LANGUAGE plpgsql AS $$ BEGIN NULL; END $$");
        }
        try (Connection admin = pg.admin(n.appDb2)) {
            execute(admin, "CREATE TABLE public.access_probe (id integer PRIMARY KEY, payload text)");
            execute(admin, "INSERT INTO public.access_probe(id, payload) VALUES (41, 'before')");
            execute(admin, "CREATE SEQUENCE public.scenario_seq");
            execute(admin, "CREATE FUNCTION public.scenario_func(integer) RETURNS integer LANGUAGE SQL IMMUTABLE AS $$ SELECT $1 + 1 $$");
            execute(admin, "CREATE PROCEDURE public.scenario_proc() LANGUAGE plpgsql AS $$ BEGIN NULL; END $$");
        }
        try (Connection admin = pg.admin(n.appDb3)) {
            execute(admin, "CREATE FUNCTION public.scenario_func(integer) RETURNS integer LANGUAGE SQL IMMUTABLE AS $$ SELECT $1 + 1 $$");
            execute(admin, "CREATE PROCEDURE public.scenario_proc() LANGUAGE plpgsql AS $$ BEGIN NULL; END $$");
        }
        try (Connection admin = pg.admin(n.sharedDb2)) {
            execute(admin, "CREATE SCHEMA schema_1");
        }
    }

    private static void setupOdn(Pg pg, Names n) throws SQLException {
        createDatabase(pg, n.sharedDb1);
        createRole(pg, n.creator, null);
        try (Connection admin = pg.admin(n.sharedDb1)) {
            execute(admin, "CREATE TABLE public." + qi(n.sharedTable) + " (value text)");
            execute(admin, "INSERT INTO public." + qi(n.sharedTable) + " VALUES ('shared')");
            execute(admin, "ALTER TABLE public." + qi(n.sharedTable) + " OWNER TO " + qi(n.creator));
        }
    }

    private static void createDatabase(Pg pg, String database) throws SQLException {
        try (Connection connection = pg.admin(); var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + qi(database));
        }
    }

    private static void createRole(Pg pg, String role, String password) throws SQLException {
        try (Connection connection = pg.admin(); var statement = connection.createStatement()) {
            statement.execute("CREATE ROLE " + qi(role) + (password == null ? " NOLOGIN" : " LOGIN PASSWORD " + ql(password)));
        }
    }

    private static void dropFixture(Pg pg, List<String> databases, List<String> roles) {
        try (Connection connection = pg.admin(); var statement = connection.createStatement()) {
            for (String database : databases) statement.execute("DROP DATABASE IF EXISTS " + qi(database) + " WITH (FORCE)");
            for (String role : roles) statement.execute("DROP ROLE IF EXISTS " + qi(role));
        } catch (SQLException ignored) { }
    }

    private static boolean canLogin(Pg pg, String database, String role, String password) {
        try (Connection connection = pg.login(database, role, password)) { return role.equals(scalar(connection, "SELECT current_user")); }
        catch (SQLException denied) { return false; }
    }

    private static boolean canRead(Pg pg, String database, String role, String password, String table) {
        try (Connection connection = pg.login(database, role, password)) {
            return "shared".equals(scalar(connection, "SELECT value FROM public." + qi(table) + " LIMIT 1"));
        } catch (SQLException denied) { return false; }
    }

    private static boolean hasTableSelect(Pg pg, String database, String role, String table) {
        try (Connection connection = pg.admin(database)) {
            return Boolean.parseBoolean(scalar(connection, "SELECT has_table_privilege(" + ql(role) + ", 'public." + table + "', 'SELECT')::text"));
        } catch (SQLException failure) { throw new RuntimeException(failure); }
    }

    private static boolean roleExists(Pg pg, String role) throws SQLException {
        try (Connection connection = pg.admin(); var statement = connection.prepareStatement("SELECT 1 FROM pg_roles WHERE rolname=?")) {
            statement.setString(1, role);
            try (var rows = statement.executeQuery()) { return rows.next(); }
        }
    }

    private static boolean isReady(GenericKubernetesResource resource) {
        return resource != null && resource.getAdditionalProperties().get("status") instanceof Map<?, ?> status
                && "Ready".equals(status.get("phase"));
    }

    private static boolean isAbsent(GenericKubernetesResource resource) { return resource == null; }

    private io.fabric8.kubernetes.client.dsl.Resource<GenericKubernetesResource> resource(ResourceKey key) {
        return kubernetesClient.genericKubernetesResources(CR).inNamespace(key.namespace).withName(key.name);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(100);
        }
        assertTrue(condition.getAsBoolean(), "Timed out waiting for live PostgreSQL/Kubernetes state");
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) { statement.execute(sql); }
    }

    private static String scalar(Connection connection, String sql) {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            if (!rows.next()) throw new AssertionError("Expected row for: " + sql);
            return rows.getString(1);
        } catch (SQLException failure) { throw new RuntimeException(failure); }
    }

    private static String password(String principal) { return "Synthetic-" + principal + "-" + UUID.randomUUID(); }
    private static String qi(String value) { return "\"" + value.replace("\"", "\"\"") + "\""; }
    private static String ql(String value) { return "'" + value.replace("'", "''") + "'"; }
    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing required environment variable " + key);
        return value;
    }

    private record Declaration(String namespace, String name, String principal, String backend,
            String secretName, String password, List<Map<String, ?>> resources) { }
    private record ResourceKey(String namespace, String name) { }
    private record Pg(String url) {
        String user() { return System.getenv().getOrDefault("PACT_IT_SIXCR_POSTGRES_USER", "postgres"); }
        String password() { return System.getenv().getOrDefault("PACT_IT_SIXCR_POSTGRES_PASSWORD", ADMIN_PASSWORD); }
        Connection admin() throws SQLException { return login("postgres", user(), password()); }
        Connection admin(String database) throws SQLException { return login(database, user(), password()); }
        Connection login(String database, String role, String password) throws SQLException {
            String jdbc = url.replaceFirst("/[^/]+(?:\\?.*)?$", "/" + database);
            return DriverManager.getConnection(jdbc, role, password);
        }
    }
    private static final class Names {
        final String suffix;
        final String appDb1, appDb2, appDb3, sharedDb1, sharedDb2, sharedTable;
        final String app1, app2, app3, user1, user2, user3, creator;
        final Map<String, String> passwords = new HashMap<>();
        Names(String suffix) {
            this.suffix = suffix;
            appDb1 = "six_app_db_1_" + suffix; appDb2 = "six_app_db_2_" + suffix;
            appDb3 = "six_app_db_3_" + suffix; sharedDb1 = "six_shared_db_1_" + suffix;
            sharedDb2 = "six_shared_db_2_" + suffix; sharedTable = "creator_service_1_" + suffix;
            app1 = "six_app_1_" + suffix; app2 = "six_app_2_" + suffix; app3 = "six_app_3_" + suffix;
            user1 = "six_user_1_" + suffix; user2 = "six_user_2_" + suffix; user3 = "six_user_3_" + suffix;
            creator = "six_creator_1_" + suffix;
            for (String role : List.of(app1, app2, app3, user1, user2, user3)) passwords.put(role, password(role));
        }
        List<String> roles() { return List.of(app1, app2, app3, user1, user2, user3, creator); }
    }
}
