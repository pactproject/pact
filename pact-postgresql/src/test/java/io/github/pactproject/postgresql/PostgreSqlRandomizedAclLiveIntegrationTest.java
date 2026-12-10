package io.github.pactproject.postgresql;

import io.github.pactproject.api.Access;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.Resource;
import io.github.pactproject.api.value.Value;
import io.github.pactproject.core.PactCore;
import io.github.pactproject.postgresql.client.JdbcPostgreSqlClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Fixed-seed, real PostgreSQL model exercise. The fixture owns its database and roles. */
@EnabledIfSystemProperty(named = "pact.integration", matches = "true")
class PostgreSqlRandomizedAclLiveIntegrationTest {
    private static final String BACKEND = "pg-random-acl";
    private static final String SCHEMA = "pact_random_acl";
    private static final List<String> PRIVILEGES = List.of("SELECT", "INSERT", "UPDATE", "DELETE");
    private static final int STEPS = 120;

    @ParameterizedTest
    @ValueSource(longs = {0x50414354564e4558L, 0x1234ABCD9876EF01L, 0x0C0FFEE0DDF00D42L})
    void randomizedSequencesConvergeToIndependentDirectAclModel(long seed) throws Exception {
        var fixture = new Fixture();
        var random = new Random(seed);
        System.out.printf("PostgreSQL randomized ACL replay seed=%d (0x%x), steps=%d, database=%s%n",
                seed, seed, STEPS, fixture.database);
        try (fixture; var core = new PactCore(List.of(new PostgreSqlBackend(BACKEND,
                new JdbcPostgreSqlClient(fixture.config))))) {
            var tables = new TreeSet<String>();
            var rules = new TreeMap<String, Map<String, Set<String>>>();
            for (int i = 0; i < 4; i++) {
                String table = "t_" + i;
                fixture.createTable(table);
                tables.add(table);
            }

            for (int step = 0; step < STEPS; step++) {
                int op = random.nextInt(7);
                if (op == 0 && tables.size() < 9) {
                    String table = "n_" + step;
                    fixture.createTable(table);
                    tables.add(table);
                } else if (op == 1 && tables.size() > 2) {
                    String table = pick(random, tables);
                    fixture.dropTable(table);
                    tables.remove(table);
                    rules.values().forEach(byTable -> byTable.remove(table));
                } else if (op == 2 && !tables.isEmpty()) {
                    String oldName = pick(random, tables);
                    String newName = "r_" + step;
                    fixture.renameTable(oldName, newName);
                    tables.remove(oldName);
                    tables.add(newName);
                    rules.values().forEach(byTable -> {
                        Set<String> grants = byTable.remove(oldName);
                        if (grants != null) byTable.put(newName, grants);
                    });
                } else if ((op == 3 || op == 4) && !tables.isEmpty()) {
                    String role = fixture.roles.get(random.nextInt(fixture.roles.size()));
                    String table = pick(random, tables);
                    String privilege = PRIVILEGES.get(random.nextInt(PRIVILEGES.size()));
                    Set<String> grants = rules.computeIfAbsent(role, ignored -> new TreeMap<>())
                            .computeIfAbsent(table, ignored -> new TreeSet<>());
                    if (!grants.add(privilege)) grants.remove(privilege);
                    if (grants.isEmpty()) rules.get(role).remove(table);
                    if (rules.get(role).isEmpty()) rules.remove(role);
                } else if (op == 5 && !tables.isEmpty()) {
                    // A foreign/manual grant is deliberately introduced; authoritative reapply must erase it.
                    String role = fixture.roles.get(random.nextInt(fixture.roles.size()));
                    String table = pick(random, tables);
                    String privilege = PRIVILEGES.get(random.nextInt(PRIVILEGES.size()));
                    fixture.manualGrant(role, table, privilege);
                    core.reapply(state(fixture.database, tables, rules));
                    assertActual(fixture, tables, rules, step, seed, "manual grant repair");
                    continue;
                } else if (op == 6 && !tables.isEmpty()) {
                    // Recreate a same-name object with a new OID; force reconciliation repairs by name.
                    String table = pick(random, tables);
                    fixture.recreateTable(table);
                    core.reapply(state(fixture.database, tables, rules));
                    assertActual(fixture, tables, rules, step, seed, "forced recreation repair");
                    continue;
                }

                PactState desired = state(fixture.database, tables, rules);
                core.apply(desired);
                assertActual(fixture, tables, rules, step, seed, "apply");
                if (step % 19 == 18) {
                    core.reapply(desired);
                    assertActual(fixture, tables, rules, step, seed, "forced no-op reconciliation");
                }
            }

            // Releasing the last source reference releases the scope; it must retain the exact actual ACL.
            Set<String> releasedAcls = fixture.readManagedAcls();
            core.apply(PactState.empty());
            assertEquals(releasedAcls, fixture.readManagedAcls(), "last scope release should preserve actual ACLs");

            // An explicit database scope with no grants is authoritative and revokes fixture ACLs.
            core.apply(new PactState(Set.of(), Set.of(), Set.of(
                    new Resource(BACKEND, Map.of("database", fixture.database)))));
            assertEquals(Set.of(), fixture.readManagedAcls(), "explicit empty database scope should clear fixture-role ACLs");
        }
    }

    private static PactState state(String database, Set<String> tables,
                                   Map<String, Map<String, Set<String>>> rules) {
        Set<Access> accesses = new HashSet<>();
        rules.forEach((role, byTable) -> byTable.forEach((table, privileges) -> {
            if (!tables.contains(table)) return;
            // Separate declarations intentionally overlap at the same target; the compiler must union them.
            privileges.forEach(privilege -> accesses.add(new Access(role, new Resource(BACKEND,
                    Map.of("database", database, "schema", SCHEMA, "table", table)),
                    Map.of("permissions", Value.object(Map.of("table", Value.set(Set.of(Value.string(privilege)))))))));
        }));
        return new PactState(accesses, Set.of(),
                Set.of(new Resource(BACKEND, Map.of("database", database))));
    }

    private static void assertActual(Fixture fixture, Set<String> tables,
                                     Map<String, Map<String, Set<String>>> rules,
                                     int step, long seed, String action) throws SQLException {
        Set<String> expected = new TreeSet<>();
        rules.forEach((role, byTable) -> byTable.forEach((table, privileges) -> {
            if (tables.contains(table)) privileges.forEach(privilege -> expected.add(role + "|" + table + "|" + privilege));
        }));
        assertEquals(expected, fixture.readManagedAcls(), "seed=" + seed + " step=" + step + " action=" + action);
    }

    private static <T> T pick(Random random, Set<T> values) {
        int index = random.nextInt(values.size());
        return new ArrayList<>(values).get(index);
    }

    private static String quote(String value) { return "\"" + value.replace("\"", "\"\"") + "\""; }
    private static String literal(String value) { return "'" + value.replace("'", "''") + "'"; }

    private static final class Fixture implements AutoCloseable {
        final PostgreSqlConfig config;
        final String database = "pact_rand_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        final List<String> roles = List.of(database + "_a", database + "_b", database + "_c");

        Fixture() throws SQLException {
            config = PostgreSqlConfig.from(Map.of("jdbc-url", required("PACT_IT_POSTGRESQL_JDBC_URL"),
                    "username", required("PACT_IT_POSTGRESQL_USERNAME"),
                    "password", required("PACT_IT_POSTGRESQL_PASSWORD")));
            try (var connection = adminConnection(); var statement = connection.createStatement()) {
                statement.execute("CREATE DATABASE " + quote(database));
                for (String role : roles) statement.execute("CREATE ROLE " + quote(role) + " NOLOGIN");
            }
            try (var connection = databaseConnection(); var statement = connection.createStatement()) {
                statement.execute("CREATE SCHEMA " + quote(SCHEMA));
            }
        }

        void createTable(String table) throws SQLException { execute("CREATE TABLE " + quote(SCHEMA) + "." + quote(table) + " (v integer)"); }
        void dropTable(String table) throws SQLException { execute("DROP TABLE " + quote(SCHEMA) + "." + quote(table)); }
        void renameTable(String oldName, String newName) throws SQLException {
            execute("ALTER TABLE " + quote(SCHEMA) + "." + quote(oldName) + " RENAME TO " + quote(newName));
        }
        void recreateTable(String table) throws SQLException { dropTable(table); createTable(table); }

        void manualGrant(String role, String table, String privilege) throws SQLException {
            execute("GRANT " + privilege + " ON " + quote(SCHEMA) + "." + quote(table) + " TO " + quote(role));
        }

        void execute(String sql) throws SQLException {
            try (var connection = databaseConnection(); var statement = connection.createStatement()) { statement.execute(sql); }
        }

        Set<String> readManagedAcls() throws SQLException {
            Set<String> actual = new TreeSet<>();
            try (var connection = databaseConnection(); var query = connection.prepareStatement("""
                    SELECT grantee.rolname, c.relname, acl.privilege_type
                    FROM pg_catalog.pg_class c
                    JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                    CROSS JOIN LATERAL pg_catalog.aclexplode(COALESCE(c.relacl, pg_catalog.acldefault('r', c.relowner))) acl
                    JOIN pg_catalog.pg_roles grantee ON grantee.oid = acl.grantee
                    WHERE n.nspname = ? AND c.relkind IN ('r', 'p') AND grantee.rolname::text = ANY (?)
                    """)) {
                query.setString(1, SCHEMA);
                query.setArray(2, connection.createArrayOf("text", roles.toArray()));
                try (var rows = query.executeQuery()) {
                    while (rows.next()) actual.add(rows.getString(1) + "|" + rows.getString(2) + "|" + rows.getString(3));
                }
            }
            return actual;
        }

        private Connection adminConnection() throws SQLException { return connect(databaseUrl("postgres")); }
        private Connection databaseConnection() throws SQLException { return connect(databaseUrl(database)); }
        private Connection connect(String url) throws SQLException { return DriverManager.getConnection(url, config.username(), config.password()); }

        private String databaseUrl(String db) {
            String url = config.jdbcUrl();
            int query = url.indexOf('?');
            String suffix = query < 0 ? "" : url.substring(query);
            String base = query < 0 ? url : url.substring(0, query);
            int slash = base.lastIndexOf('/');
            return base.substring(0, slash + 1) + db + suffix;
        }

        @Override public void close() throws SQLException {
            try (var connection = adminConnection(); var statement = connection.createStatement()) {
                statement.execute("DROP DATABASE IF EXISTS " + quote(database) + " WITH (FORCE)");
                for (String role : roles) statement.execute("DROP ROLE IF EXISTS " + quote(role));
            }
        }
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing integration setting " + key);
        return value;
    }
}
