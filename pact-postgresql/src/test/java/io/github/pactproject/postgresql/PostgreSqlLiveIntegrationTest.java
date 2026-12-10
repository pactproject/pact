package io.github.pactproject.postgresql;

import io.github.pactproject.api.Access;
import io.github.pactproject.api.Backend;
import io.github.pactproject.api.Identity;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.Resource;
import io.github.pactproject.api.SecretValue;
import io.github.pactproject.api.exception.BackendOperationException;
import io.github.pactproject.api.value.Value;
import io.github.pactproject.core.PactCore;
import io.github.pactproject.core.exception.ApplyException;
import io.github.pactproject.kubernetes.compile.DataAccessCompiler;
import io.github.pactproject.postgresql.client.JdbcPostgreSqlClient;
import io.github.pactproject.postgresql.model.Grant;
import io.github.pactproject.postgresql.model.GrantTarget;
import io.github.pactproject.postgresql.model.Privilege;
import io.github.pactproject.postgresql.model.RoutineSignature;
import io.github.pactproject.postgresql.model.DefaultPrivilegeGrant;
import io.github.pactproject.postgresql.model.DefaultPrivilegeScope;
import io.github.pactproject.postgresql.model.DefaultPrivilegeType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfSystemProperty(named = "pact.integration", matches = "true")
class PostgreSqlLiveIntegrationTest {
    private static final String BACKEND_ID = "postgres-it";
    private static final String SCHEMA = "pact_it";
    private static final String TABLE = "probe";
    private static final String COLUMN = "value";
    private static final String SEQUENCE = "probe_id_seq";
    private static final String FUNCTION = "increment";
    private static final String INITIAL_PASSWORD = "PactIt-initial-password";
    private static final String UPDATED_PASSWORD = "PactIt-updated-password";

    @Test
    void roleMembershipsReconcileAcrossGrantorsWithOptionalAllowlistAndPreserveOmittedScope() throws Exception {
        try (var fixture = new MembershipFixture()) {
            fixture.grant(fixture.readers, fixture.grantor, " WITH ADMIN TRUE");
            fixture.grant(fixture.readers, fixture.member, "");
            fixture.grant(fixture.readers, fixture.member, " GRANTED BY " + quoteIdentifier(fixture.grantor));
            fixture.grant(fixture.writers, fixture.member, "");
            fixture.grant(fixture.readers, fixture.other, "");

            var config = fixture.config;
            var allowlisted = new PostgreSqlConfig(config.jdbcUrl(), config.username(), config.password(),
                    config.reconciliationMode(), Optional.of(Set.of(fixture.readers)));
            var optedOut = roleMembershipState(List.of(member(fixture.member, false, null)));
            var clear = roleMembershipState(List.of(member(fixture.member, false, List.of())));
            var inheritOnly = roleMembershipState(List.of(member(fixture.member, false, List.of(Map.of("role", fixture.readers)))));
            var setOnly = roleMembershipState(List.of(member(fixture.member, false, List.of(
                    Map.of("role", fixture.readers, "inherit", false, "set", true)))));
            try (var core = new PactCore(List.of(new PostgreSqlBackend(BACKEND_ID, new JdbcPostgreSqlClient(allowlisted))))) {
                core.apply(optedOut);
                assertEquals(2, fixture.memberships(fixture.readers, fixture.member));
                core.apply(clear);
                assertEquals(0, fixture.memberships(fixture.readers, fixture.member));
                assertEquals(1, fixture.memberships(fixture.writers, fixture.member));
                assertEquals(1, fixture.memberships(fixture.readers, fixture.other));

                core.apply(inheritOnly);
                assertTrue(fixture.hasRole(fixture.member, fixture.readers, "USAGE"));
                assertFalse(fixture.hasRole(fixture.member, fixture.readers, "SET"));
                core.apply(setOnly);
                assertFalse(fixture.hasRole(fixture.member, fixture.readers, "USAGE"));
                assertTrue(fixture.hasRole(fixture.member, fixture.readers, "SET"));
                core.reapply(setOnly);
                assertEquals(1, fixture.memberships(fixture.readers, fixture.member));

                core.apply(optedOut);
                core.apply(PactState.empty());
                assertEquals(1, fixture.memberships(fixture.readers, fixture.member));
                assertThrows(ApplyException.class, () -> core.apply(roleMembershipState(List.of(
                        member(fixture.member, false, List.of(Map.of("role", fixture.writers)))))));
                assertEquals(1, fixture.memberships(fixture.writers, fixture.member));
            }

            new PostgreSqlBackend(BACKEND_ID, new JdbcPostgreSqlClient(config)).apply(clear);
            assertEquals(0, fixture.memberships(fixture.readers, fixture.member));
            assertEquals(0, fixture.memberships(fixture.writers, fixture.member));
            assertEquals(1, fixture.memberships(fixture.readers, fixture.other));
        }
    }

    @Test
    void revokingDirectMembershipRemovesItsInheritedPathButKeepsOtherPaths() throws Exception {
        try (var fixture = new MembershipFixture();
             var core = new PactCore(List.of(new PostgreSqlBackend(BACKEND_ID, new JdbcPostgreSqlClient(fixture.config))))) {
            fixture.grant(fixture.writers, fixture.readers, " WITH INHERIT TRUE");
            fixture.grant(fixture.readers, fixture.other, " WITH INHERIT TRUE");
            var throughReaders = Map.of("role", fixture.readers);
            var directWriters = Map.of("role", fixture.writers);
            core.apply(roleMembershipState(List.of(member(fixture.member, false, List.of(throughReaders)))));
            assertEquals(0, fixture.memberships(fixture.writers, fixture.member));
            assertTrue(fixture.hasRole(fixture.member, fixture.writers, "USAGE"));

            core.apply(roleMembershipState(List.of(member(fixture.member, false, List.of()))));
            assertFalse(fixture.hasRole(fixture.member, fixture.writers, "USAGE"));
            assertTrue(fixture.hasRole(fixture.other, fixture.writers, "USAGE"));
            assertEquals(1, fixture.memberships(fixture.writers, fixture.readers));

            core.apply(roleMembershipState(List.of(member(fixture.member, false, List.of(throughReaders, directWriters)))));
            core.apply(roleMembershipState(List.of(member(fixture.member, false, List.of(directWriters)))));
            assertEquals(0, fixture.memberships(fixture.readers, fixture.member));
            assertEquals(1, fixture.memberships(fixture.writers, fixture.member));
            assertTrue(fixture.hasRole(fixture.member, fixture.writers, "USAGE"));
        }
    }

    @Test
    void roleMembershipPreparationRejectsMissingRolesCyclesAndOutOfScopeDependenciesBeforeWrites() throws Exception {
        try (var fixture = new MembershipFixture()) {
            var backend = new PostgreSqlBackend(BACKEND_ID, new JdbcPostgreSqlClient(fixture.config));
            String newMember = fixture.fresh;
            var missing = roleMembershipState(List.of(member(newMember, true, List.of(Map.of("role", newMember + "_missing")))));
            assertThrows(BackendOperationException.class, () -> backend.apply(missing));
            assertFalse(fixture.roleExists(newMember));

            fixture.grant(fixture.readers, fixture.writers, "");
            var cycle = roleMembershipState(List.of(member(newMember, true, List.of(Map.of("role", fixture.readers))),
                    member(fixture.readers, false, List.of(Map.of("role", fixture.writers)))));
            assertThrows(BackendOperationException.class, () -> backend.apply(cycle));
            assertFalse(fixture.roleExists(newMember));

            fixture.grant(fixture.readers, fixture.grantor, " WITH ADMIN TRUE");
            fixture.grant(fixture.readers, fixture.member, " GRANTED BY " + quoteIdentifier(fixture.grantor));
            var blocked = roleMembershipState(List.of(member(newMember, true, null), member(fixture.grantor, false, List.of())));
            assertThrows(BackendOperationException.class, () -> backend.apply(blocked));
            assertFalse(fixture.roleExists(newMember));
            assertEquals(1, fixture.memberships(fixture.readers, fixture.member));

            var valid = roleMembershipState(List.of(member(newMember, true, List.of(Map.of("role", fixture.readers))),
                    member(fixture.grantor, false, List.of()), member(fixture.member, false, List.of())));
            var transaction = backend.prepareTransaction(PactState.empty(), valid);
            assertFalse(fixture.roleExists(newMember));
            assertEquals(1, fixture.memberships(fixture.readers, fixture.member));
            transaction.apply();
            assertTrue(fixture.roleExists(newMember));
            assertEquals(1, fixture.memberships(fixture.readers, newMember));
            assertEquals(0, fixture.memberships(fixture.readers, fixture.member));
            assertEquals(0, fixture.memberships(fixture.readers, fixture.grantor));
        }
    }

    @Test
    void restoresPreviouslyDeclaredMembershipsAfterAnotherBackendFails() throws Exception {
        try (var fixture = new MembershipFixture()) {
            var backend = new PostgreSqlBackend(BACKEND_ID, new JdbcPostgreSqlClient(fixture.config));
            Backend later = new Backend() {
                public String id() { return "zz-failure"; }
                public void apply(PactState state) throws BackendOperationException {
                    if (!state.accesses().isEmpty()) throw new BackendOperationException("Synthetic apply failure");
                }
            };
            var old = roleMembershipState(List.of(member(fixture.member, false, List.of(Map.of("role", fixture.readers)))));
            var changed = roleMembershipState(List.of(member(fixture.member, false, List.of(Map.of("role", fixture.writers))),
                    member(fixture.other, false, List.of(Map.of("role", fixture.writers)))));
            try (var core = new PactCore(List.of(backend, later))) {
                core.apply(old);
                var failure = new Access("probe", new Resource(later.id(), Map.of("name", "resource")), Map.of());
                assertThrows(ApplyException.class, () -> core.apply(new PactState(Set.of(failure), changed.identities())));
                assertEquals(1, fixture.memberships(fixture.readers, fixture.member));
                assertEquals(0, fixture.memberships(fixture.writers, fixture.member));
                assertEquals(1, fixture.memberships(fixture.writers, fixture.other), "No previous constraint for this identity");
                core.apply(changed);
                assertEquals(0, fixture.memberships(fixture.readers, fixture.member));
                assertEquals(1, fixture.memberships(fixture.writers, fixture.member));
                core.apply(PactState.empty());
                assertEquals(1, fixture.memberships(fixture.writers, fixture.member));
            }
        }
    }

    private static PactState roleMembershipState(List<Map<String, ?>> identities) {
        return new DataAccessCompiler().compile(List.of(Map.of("resources", List.of(), "identities", identities)));
    }

    private static Map<String, ?> member(String name, boolean ensure, List<Map<String, ?>> memberships) {
        var declaration = new HashMap<String, Object>(Map.of("name", name, "backend", BACKEND_ID, "ensure", ensure));
        if (memberships != null) declaration.put("roleMemberships", memberships);
        return declaration;
    }

    private static final class MembershipFixture implements AutoCloseable {
        final PostgreSqlConfig config = lifecycleConfig();
        final String suffix = UUID.randomUUID().toString().replace("-", "");
        final String readers = "Pact Read \"" + suffix;
        final String writers = "pact_write_" + suffix;
        final String member = "pact_member_" + suffix;
        final String other = "pact_other_" + suffix;
        final String grantor = "pact_grantor_" + suffix;
        final String fresh = "pact_fresh_" + suffix;

        MembershipFixture() throws SQLException {
            try (var connection = adminConnection(config); var statement = connection.createStatement()) {
                for (String role : List.of(readers, writers, member, other, grantor)) {
                    statement.execute("CREATE ROLE " + quoteIdentifier(role) + " NOLOGIN");
                }
            }
        }

        void grant(String role, String grantee, String options) throws SQLException {
            try (var connection = adminConnection(config); var statement = connection.createStatement()) {
                statement.execute("GRANT " + quoteIdentifier(role) + " TO " + quoteIdentifier(grantee) + options);
            }
        }

        int memberships(String role, String grantee) throws SQLException {
            try (var connection = adminConnection(config); var query = connection.prepareStatement("""
                    SELECT count(*) FROM pg_catalog.pg_auth_members a
                    JOIN pg_catalog.pg_roles r ON r.oid = a.roleid
                    JOIN pg_catalog.pg_roles m ON m.oid = a.member
                    WHERE r.rolname = ? AND m.rolname = ?
                    """)) {
                query.setString(1, role);
                query.setString(2, grantee);
                try (var rows = query.executeQuery()) { rows.next(); return rows.getInt(1); }
            }
        }

        boolean hasRole(String grantee, String role, String option) throws SQLException {
            try (var connection = adminConnection(config); var query = connection.prepareStatement(
                    "SELECT pg_catalog.pg_has_role(CAST(? AS name), CAST(? AS name), ?)")) {
                query.setString(1, grantee);
                query.setString(2, role);
                query.setString(3, option);
                try (var rows = query.executeQuery()) { rows.next(); return rows.getBoolean(1); }
            }
        }

        boolean roleExists(String role) throws SQLException {
            try (var connection = adminConnection(config); var query = connection.prepareStatement(
                    "SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = ?")) {
                query.setString(1, role);
                try (var rows = query.executeQuery()) { return rows.next(); }
            }
        }

        @Override public void close() throws SQLException {
            try (var connection = adminConnection(config); var statement = connection.createStatement()) {
                for (String role : List.of(fresh, member, grantor, other, writers, readers)) {
                    statement.execute("DROP ROLE IF EXISTS " + quoteIdentifier(role));
                }
            }
        }
    }

    @Test
    void deniesSubtractAcrossDataAccessSpecsAndPreviewMatchesLiveAcl() throws Exception {
        var config = lifecycleConfig();
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String database = "pact_deny_" + suffix, role = "pact_deny_role_" + suffix;
        createDatabase(config, database);
        try {
            createFixture(config, database, SCHEMA);
            try (var connection = adminConnection(config); var statement = connection.createStatement()) {
                statement.execute("CREATE ROLE " + quoteIdentifier(role));
            }
            String sibling = TABLE + "_other";
            try (var connection = databaseConnection(config, database, config.username(), config.password());
                 var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE " + quoteIdentifier(SCHEMA) + "." + quoteIdentifier(sibling)
                        + " (" + quoteIdentifier(COLUMN) + " text)");
            }
            var table = Map.of("database", database, "schema", SCHEMA, "table", TABLE);
            var allow = grantSpec(role, Map.of("database", database, "schema", SCHEMA, "table", TABLE + "*"),
                    "permissions", Map.of("database", List.of("CONNECT"), "schema", List.of("USAGE"),
                            "table", List.of("SELECT", "INSERT")));
            var deny = grantSpec(role, table, "denyPermissions", Map.of("table", List.of("SELECT")));
            var exactAllow = grantSpec(role, table, "permissions", Map.of("table", List.of("SELECT")));
            var columnDeny = grantSpec(role,
                    Map.of("database", database, "schema", SCHEMA, "table", TABLE, "column", COLUMN),
                    "denyPermissions", Map.of("column", List.of("SELECT")));
            var compiler = new DataAccessCompiler();
            var withoutTableDenial = compiler.compile(List.of(allow, exactAllow, columnDeny));
            var withTableDenial = compiler.compile(List.of(deny, columnDeny, allow, exactAllow));
            var backend = new PostgreSqlBackend(BACKEND_ID, new JdbcPostgreSqlClient(config));
            try (var core = new PactCore(List.of(backend))) {
                core.apply(withoutTableDenial);
                assertTablePrivilege(config, database, role, SCHEMA, TABLE, "SELECT", true);
                var preview = backend.preview(withoutTableDenial, withTableDenial);
                assertTrue(preview.incompleteReasons().isEmpty(), preview.incompleteReasons().toString());
                var aclStatements = preview.sql().stream()
                        .filter(sql -> sql.statement().startsWith("GRANT ") || sql.statement().startsWith("REVOKE "))
                        .toList();
                assertEquals(1, aclStatements.size());
                assertEquals(database, aclStatements.getFirst().database());
                assertTrue(aclStatements.getFirst().statement().startsWith("REVOKE SELECT"));
                assertTablePrivilege(config, database, role, SCHEMA, TABLE, "SELECT", true);

                core.apply(withTableDenial);
                assertTablePrivilege(config, database, role, SCHEMA, TABLE, "SELECT", false);
                assertTablePrivilege(config, database, role, SCHEMA, TABLE, "INSERT", true);
                assertTablePrivilege(config, database, role, SCHEMA, sibling, "SELECT", true);
                assertTrue(backend.preview(withTableDenial, withTableDenial).sql().isEmpty());

                core.apply(withoutTableDenial);
                assertTablePrivilege(config, database, role, SCHEMA, TABLE, "SELECT", true);
            }
        } finally { dropDatabaseAndRole(config, database, role); }
    }

    private static Map<String, ?> grantSpec(String role, Map<String, String> target, String field,
            Map<String, List<String>> privileges) {
        return Map.of("resources", List.of(Map.of(BACKEND_ID, target,
                "access", List.of(Map.of("users", List.of(role), field, privileges)))));
    }

    @Test
    void recreatedTableHasNewOidAndNameBoundGrantsRepairOnlyWhenReconciled() throws Exception {
        var config = lifecycleConfig();
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String database = "pact_b12_" + suffix, role = "pact_b12_role_" + suffix;
        createDatabase(config, database);
        try {
            createFixture(config, database, SCHEMA);
            try (var connection = adminConnection(config); var statement = connection.createStatement()) {
                statement.execute("CREATE ROLE " + quoteIdentifier(role) + " LOGIN PASSWORD " + quoteLiteral(INITIAL_PASSWORD));
            }
            var jdbc = new JdbcPostgreSqlClient(config);
            var backend = new PostgreSqlBackend(BACKEND_ID, jdbc);
            var desired = lifecycleState(database, role);
            var core = new io.github.pactproject.core.PactCore(java.util.List.of(backend));
            core.apply(desired);
            long oldOid = lifecycleTableOid(config, database);
            assertTrue(lifecycleCanSelect(config, database, role));
            try (var connection = databaseConnection(config, database, config.username(), config.password());
                 var statement = connection.createStatement()) {
                statement.execute("DROP TABLE " + quoteIdentifier(SCHEMA) + "." + quoteIdentifier(TABLE));
                statement.execute("CREATE TABLE " + quoteIdentifier(SCHEMA) + "." + quoteIdentifier(TABLE) + " (value text)");
            }
            assertFalse(oldOid == lifecycleTableOid(config, database));
            assertFalse(lifecycleCanSelect(config, database, role));
            core.apply(desired);
            assertFalse(lifecycleCanSelect(config, database, role), "Equal source does not repair external recreation in a running core");
            var restarted = new io.github.pactproject.core.PactCore(java.util.List.of(backend));
            restarted.restoreAppliedState(desired);
            restarted.apply(desired);
            assertTrue(lifecycleCanSelect(config, database, role));
            restarted.apply(PactState.empty());
            assertTrue(lifecycleCanSelect(config, database, role), "Releasing the final scope preserves committed ACLs");
            restarted.apply(emptyPolicy(database));
            assertFalse(lifecycleCanSelect(config, database, role));
        } finally { dropDatabaseAndRole(config, database, role); }
    }

    @ParameterizedTest
    @ValueSource(strings = {"database", "schema", "table", "column", "sequence", "function", "procedure"})
    void catalogChangesAfterPrepareDistinguishMissingDatabaseFromUnmatchedObjects(String level) throws Exception {
        var config = lifecycleConfig();
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String database = "pact_b12_" + suffix, role = "pact_b12_role_" + suffix;
        createDatabase(config, database);
        try {
            createFixture(config, database, SCHEMA);
            try (var connection = databaseConnection(config, database, config.username(), config.password());
                 var statement = connection.createStatement()) {
                statement.execute("CREATE SEQUENCE " + quoteIdentifier(SCHEMA) + ".standalone");
                statement.execute("CREATE PROCEDURE " + quoteIdentifier(SCHEMA) + ".run() LANGUAGE SQL AS 'SELECT 1'");
            }
            var target = new HashMap<String, String>();
            target.put("database", database);
            if (!level.equals("database")) target.put("schema", SCHEMA);
            if (level.equals("table") || level.equals("column")) target.put("table", TABLE);
            if (level.equals("column")) target.put("column", COLUMN);
            if (level.equals("sequence")) target.put("sequence", "standalone");
            if (level.equals("function")) target.put("function", FUNCTION + "(integer)");
            if (level.equals("procedure")) target.put("procedure", "run()");
            String privilege = switch (level) {
                case "database" -> "CONNECT";
                case "schema", "sequence" -> "USAGE";
                case "function", "procedure" -> "EXECUTE";
                default -> "SELECT";
            };
            var desired = new PactState(Set.of(permissionAccess(role, target, Map.of(level, Set.of(privilege)))),
                    Set.of(new Identity(BACKEND_ID, role, true, null, null, null)));
            var backend = new PostgreSqlBackend(BACKEND_ID, new JdbcPostgreSqlClient(config));
            var pending = backend.prepareTransaction(PactState.empty(), desired);
            try (var connection = level.equals("database") ? adminConnection(config)
                    : databaseConnection(config, database, config.username(), config.password());
                 var statement = connection.createStatement()) {
                String schema = quoteIdentifier(SCHEMA) + ".";
                statement.execute(switch (level) {
                    case "database" -> "DROP DATABASE " + quoteIdentifier(database);
                    case "schema" -> "DROP SCHEMA " + quoteIdentifier(SCHEMA) + " CASCADE";
                    case "table" -> "DROP TABLE " + schema + quoteIdentifier(TABLE);
                    case "column" -> "ALTER TABLE " + schema + quoteIdentifier(TABLE) + " DROP COLUMN " + quoteIdentifier(COLUMN);
                    case "sequence" -> "DROP SEQUENCE " + schema + "standalone";
                    case "function" -> "DROP FUNCTION " + schema + quoteIdentifier(FUNCTION) + "(integer)";
                    case "procedure" -> "DROP PROCEDURE " + schema + "run()";
                    default -> throw new AssertionError(level);
                });
            }
            if (level.equals("database")) {
                assertThrows(io.github.pactproject.api.exception.BackendDependencyException.class, pending::apply);
                assertThrows(io.github.pactproject.api.exception.BackendDependencyException.class,
                        () -> backend.prepareTransaction(PactState.empty(), desired));
            } else {
                pending.apply();
                assertTrue(new JdbcPostgreSqlClient(config).getManagedGrants(Set.of(database)).isEmpty(),
                        "An unmatched selector contributes no grants while keeping full authoritative scope");
            }
            try (var connection = adminConnection(config);
                 var query = connection.prepareStatement("SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = ?")) {
                query.setString(1, role);
                try (var rows = query.executeQuery()) {
                    assertEquals(!level.equals("database"), rows.next());
                }
            }
        } finally { dropDatabaseAndRole(config, database, role); }
    }

    @Test
    void batchedCatalogLookupsResolveExactMixedCaseDatabaseAndRoleNames() throws Exception {
        var config = lifecycleConfig();
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String first = "PACT\"Batch_" + suffix;
        String second = first.toLowerCase(java.util.Locale.ROOT);
        String role = "PACT\"Reader_" + suffix;
        String otherRole = role.toLowerCase(java.util.Locale.ROOT);
        createDatabase(config, first);
        try {
            createDatabase(config, second);
            createFixture(config, first, SCHEMA);
            createFixture(config, second, SCHEMA);
            try (var connection = adminConnection(config); var statement = connection.createStatement()) {
                statement.execute("CREATE ROLE " + quoteIdentifier(role));
                statement.execute("CREATE ROLE " + quoteIdentifier(otherRole));
            }
            var accesses = new java.util.HashSet<>(lifecycleState(first, role).accesses());
            accesses.addAll(lifecycleState(first, otherRole).accesses());
            accesses.addAll(lifecycleState(second, otherRole).accesses());
            var backend = new PostgreSqlBackend(BACKEND_ID, new JdbcPostgreSqlClient(config));
            backend.apply(new PactState(accesses));
            assertTrue(lifecycleCanSelect(config, first, role));
            assertTrue(lifecycleCanSelect(config, first, otherRole));
            assertFalse(lifecycleCanSelect(config, second, role));
            assertTrue(lifecycleCanSelect(config, second, otherRole));
        } finally {
            try { dropDatabaseAndRole(config, first); }
            finally { dropDatabaseAndRole(config, second, role, otherRole); }
        }
    }

    @Test
    void removedPreviousDatabaseDoesNotBlockCleanupOfRemainingDatabase() throws Exception {
        var config = lifecycleConfig();
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String gone = "pact_b12_gone_" + suffix, remaining = "pact_b12_kept_" + suffix, role = "pact_b12_role_" + suffix;
        createDatabase(config, gone);
        try {
            createDatabase(config, remaining);
            createFixture(config, gone, SCHEMA);
            createFixture(config, remaining, SCHEMA);
            try (var connection = adminConnection(config); var statement = connection.createStatement()) {
                statement.execute("CREATE ROLE " + quoteIdentifier(role));
            }
            var accesses = new java.util.HashSet<>(lifecycleState(gone, role).accesses());
            accesses.addAll(lifecycleState(remaining, role).accesses());
            var previous = new PactState(accesses);
            var backend = new PostgreSqlBackend(BACKEND_ID, new JdbcPostgreSqlClient(config));
            backend.apply(previous);
            try (var connection = adminConnection(config); var statement = connection.createStatement()) {
                statement.execute("DROP DATABASE " + quoteIdentifier(gone));
            }
            backend.prepareTransaction(previous, emptyPolicy(remaining), Set.of(previous)).apply();
            assertFalse(lifecycleCanSelect(config, remaining, role));
        } finally {
            dropDatabaseAndRole(config, gone);
            dropDatabaseAndRole(config, remaining, role);
        }
    }

    @Test
    void recreatedRoleUsesCurrentOidAndKeepsItsManualPasswordWhenGrantNamesAreReapplied() throws Exception {
        var config = lifecycleConfig();
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String database = "pact_b12_" + suffix, role = "pact_b12_role_" + suffix;
        createDatabase(config, database);
        try {
            createFixture(config, database, SCHEMA);
            try (var connection = adminConnection(config); var statement = connection.createStatement()) {
                statement.execute("CREATE ROLE " + quoteIdentifier(role) + " LOGIN PASSWORD " + quoteLiteral(INITIAL_PASSWORD));
            }
            var desired = lifecycleState(database, role);
            var backend = new PostgreSqlBackend(BACKEND_ID, new JdbcPostgreSqlClient(config));
            backend.apply(desired);
            var pending = backend.prepareTransaction(desired, desired);
            long oldOid = lifecycleRoleOid(config, role);
            try (var connection = databaseConnection(config, database, config.username(), config.password());
                 var statement = connection.createStatement()) {
                statement.execute("DROP OWNED BY " + quoteIdentifier(role));
            }
            try (var connection = adminConnection(config); var statement = connection.createStatement()) {
                statement.execute("DROP ROLE " + quoteIdentifier(role));
                statement.execute("CREATE ROLE " + quoteIdentifier(role) + " LOGIN PASSWORD " + quoteLiteral(UPDATED_PASSWORD));
            }
            assertFalse(oldOid == lifecycleRoleOid(config, role));
            assertFalse(lifecycleCanSelect(config, database, role));
            // PostgreSQL declarations bind exact names; there is no public OID selector.
            pending.apply();
            assertTrue(lifecycleCanSelect(config, database, role));
            try (var connection = databaseConnection(config, database, role, UPDATED_PASSWORD);
                 var statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT * FROM " + quoteIdentifier(SCHEMA) + "." + quoteIdentifier(TABLE))) {
                assertFalse(rows.next());
            }
            backend.prepareTransaction(desired, emptyPolicy(database)).apply();
            assertFalse(lifecycleCanSelect(config, database, role));
        } finally { dropDatabaseAndRole(config, database, role); }
    }

    private static long lifecycleRoleOid(PostgreSqlConfig config, String role) throws SQLException {
        try (var connection = adminConnection(config);
             var query = connection.prepareStatement("SELECT oid FROM pg_catalog.pg_roles WHERE rolname=?")) {
            query.setString(1, role);
            try (var rows = query.executeQuery()) { assertTrue(rows.next()); return rows.getLong(1); }
        }
    }

    private static PostgreSqlConfig lifecycleConfig() {
        return PostgreSqlConfig.from(Map.of("jdbc-url", required("PACT_IT_POSTGRESQL_JDBC_URL"),
                "username", required("PACT_IT_POSTGRESQL_USERNAME"), "password", required("PACT_IT_POSTGRESQL_PASSWORD")));
    }

    private static PactState lifecycleState(String database, String role) {
        return new PactState(Set.of(permissionAccess(role,
                Map.of("database", database, "schema", SCHEMA, "table", TABLE),
                Map.of("database", Set.of("CONNECT"), "schema", Set.of("USAGE"), "table", Set.of("SELECT")))));
    }

    private static long lifecycleTableOid(PostgreSqlConfig config, String database) throws SQLException {
        try (var connection = databaseConnection(config, database, config.username(), config.password());
             var query = connection.prepareStatement("SELECT c.oid FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n "
                     + "ON n.oid=c.relnamespace WHERE n.nspname=? AND c.relname=?")) {
            query.setString(1, SCHEMA); query.setString(2, TABLE);
            try (var rows = query.executeQuery()) { assertTrue(rows.next()); return rows.getLong(1); }
        }
    }

    private static boolean lifecycleCanSelect(PostgreSqlConfig config, String database, String role) throws SQLException {
        try (var connection = databaseConnection(config, database, config.username(), config.password());
             var query = connection.prepareStatement("SELECT pg_catalog.has_table_privilege(?, ?, 'SELECT')")) {
            query.setString(1, role); query.setString(2, quoteIdentifier(SCHEMA) + "." + quoteIdentifier(TABLE));
            try (var rows = query.executeQuery()) { assertTrue(rows.next()); return rows.getBoolean(1); }
        }
    }

    @Test
    void restoresPreviousDeclarationAfterRealDatabaseCommitAndInjectedLaterFailure() throws Exception {
        var config = PostgreSqlConfig.from(Map.of("jdbc-url", required("PACT_IT_POSTGRESQL_JDBC_URL"),
                "username", required("PACT_IT_POSTGRESQL_USERNAME"), "password", required("PACT_IT_POSTGRESQL_PASSWORD")));
        var jdbc = new JdbcPostgreSqlClient(config);
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String first = "pact_it_a_" + suffix;
        String second = "pact_it_z_" + suffix;
        String role = "pact_it_role_" + suffix;
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        // Fault injection is outside JDBC: the first database really commits before failure.
        var faulting = new io.github.pactproject.postgresql.api.PostgreSqlClient() {
            @Override
            public Map<String, io.github.pactproject.postgresql.client.PostgreSqlDatabasePlan> planPolicy(
                    io.github.pactproject.postgresql.compile.PostgreSqlPolicy policy, Set<Identity> identities)
                    throws io.github.pactproject.postgresql.api.PostgreSqlClientException {
                return jdbc.planPolicy(policy, identities);
            }
            @Override
            public void synchronizePolicyDatabase(String database,
                    List<io.github.pactproject.postgresql.compile.PostgreSqlPolicy.Rule> rules,
                    String physicalScope, io.github.pactproject.api.WriteScopeVerifier verifier)
                    throws io.github.pactproject.postgresql.api.PostgreSqlClientException,
                    io.github.pactproject.api.exception.BackendException {
                jdbc.synchronizePolicyDatabase(database, rules, physicalScope, verifier);
                if (armed.compareAndSet(true, false)) {
                    throw new io.github.pactproject.postgresql.api.PostgreSqlClientException("Injected failure after commit");
                }
            }
            public Set<Grant> getManagedGrants(Set<String> databases)
                    throws io.github.pactproject.postgresql.api.PostgreSqlClientException {
                return jdbc.getManagedGrants(databases);
            }
            public Set<DefaultPrivilegeGrant> getManagedDefaultPrivileges(Set<DefaultPrivilegeScope> scopes)
                    throws io.github.pactproject.postgresql.api.PostgreSqlClientException {
                return jdbc.getManagedDefaultPrivileges(scopes);
            }
            public void reconcileIdentities(Set<Identity> previous, Set<Identity> desired)
                    throws io.github.pactproject.postgresql.api.PostgreSqlClientException {
                jdbc.reconcileIdentities(previous, desired);
            }
            public void synchronize(Set<String> databases, Set<Grant> grants,
                    Set<DefaultPrivilegeGrant> defaults, Set<DefaultPrivilegeScope> scopes,
                    Set<io.github.pactproject.postgresql.model.DefaultPrivilegeOverride> overrides)
                    throws io.github.pactproject.postgresql.api.PostgreSqlClientException {
                jdbc.synchronize(databases, grants, defaults, scopes, overrides);
            }
        };
        try {
            createDatabase(config, first);
            createDatabase(config, second);
            try (var connection = adminConnection(config); var statement = connection.createStatement()) {
                statement.execute("CREATE ROLE " + quoteIdentifier(role) + " NOLOGIN");
            }
            var firstConnect = permissionAccess(role, Map.of("database", first), Map.of("database", Set.of("CONNECT")));
            var secondConnect = permissionAccess(role, Map.of("database", second), Map.of("database", Set.of("CONNECT")));
            var previous = new PactState(Set.of(firstConnect, new Access(role,
                    new Resource(BACKEND_ID, Map.of("database", second)), Map.of())));
            var desired = new PactState(Set.of(secondConnect), Set.of(), emptyPolicy(first).resourceScopes());
            var backend = new PostgreSqlBackend(BACKEND_ID, faulting);
            backend.prepareTransaction(PactState.empty(), previous).apply();
            var expected = Set.of(new Grant(new GrantTarget(first, null, null, null), role, Privilege.CONNECT));
            assertEquals(expected, jdbc.getManagedGrants(Set.of(first, second)));

            var transaction = backend.prepareTransaction(previous, desired);
            armed.set(true);
            assertThrows(BackendOperationException.class, transaction::apply);
            assertTrue(jdbc.getManagedGrants(Set.of(first, second)).isEmpty(), "The first commit is visible externally");
            transaction.rollback();
            assertEquals(expected, jdbc.getManagedGrants(Set.of(first, second)));
            backend.prepareTransaction(previous, desired).apply();
            assertEquals(Set.of(new Grant(new GrantTarget(second, null, null, null), role, Privilege.CONNECT)),
                    jdbc.getManagedGrants(Set.of(first, second)));
        } finally {
            try { dropDatabaseAndRole(config, first); }
            finally { dropDatabaseAndRole(config, second, role); }
        }
    }

    @Test
    void reconcilesDatabaseObjectGrantsAndRoleIdentity() throws Exception {
        PostgreSqlConfig config = PostgreSqlConfig.from(Map.of(
                "jdbc-url", required("PACT_IT_POSTGRESQL_JDBC_URL"),
                "username", required("PACT_IT_POSTGRESQL_USERNAME"),
                "password", required("PACT_IT_POSTGRESQL_PASSWORD")
        ));
        JdbcPostgreSqlClient client = new JdbcPostgreSqlClient(config);
        String database = "pact_it_" + UUID.randomUUID().toString()
                .replace("-", "");
        String role = "pact_it_role_" + UUID.randomUUID().toString()
                .replace("-", "");
        String schemaName = SCHEMA;
        PostgreSqlBackend backend = new PostgreSqlBackend(BACKEND_ID, client);

        createDatabase(config, database);
        try {
            createFixture(config, database, schemaName);

            PactState initial = state(
                    database,
                    schemaName,
                    role,
                    INITIAL_PASSWORD,
                    "v1",
                    Set.of("SELECT")
            );
            backend.prepareTransaction(PactState.empty(), initial).apply();
            assertEquals(
                    expectedGrants(database, schemaName, role, "SELECT"),
                    client.getManagedGrants(Set.of(database))
            );
            assertCanLogin(config, database, role, INITIAL_PASSWORD);

            PactState updated = state(
                    database,
                    schemaName,
                    role,
                    UPDATED_PASSWORD,
                    "v2",
                    Set.of("INSERT")
            );
            backend.prepareTransaction(initial, updated).apply();
            assertEquals(
                    expectedGrants(database, schemaName, role, "INSERT"),
                    client.getManagedGrants(Set.of(database))
            );
            assertCanLogin(config, database, role, UPDATED_PASSWORD);

            backend.prepareTransaction(updated, emptyPolicy(database)).apply();
            assertTrue(client.getManagedGrants(Set.of(database)).isEmpty());
        }
        finally {
            dropDatabaseAndRole(config, database, role);
        }
    }

    @Test
    void authoritativeDefaultReconcilesAclAcrossGrantorsAndRevokesUndeclaredPublicDefaults()
            throws Exception {
        PostgreSqlConfig adminConfig = PostgreSqlConfig.from(Map.of(
                "jdbc-url", required("PACT_IT_POSTGRESQL_JDBC_URL"),
                "username", required("PACT_IT_POSTGRESQL_USERNAME"),
                "password", required("PACT_IT_POSTGRESQL_PASSWORD")
        ));
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String database = "pact_it_authoritative_" + suffix;
        String owner = "pact_it_owner_" + suffix;
        String oldGrantor = "pact_it_old_grantor_" + suffix;
        String appRole = "pact_it_app_" + suffix;
        String oldGrantorPassword = "PactOld-" + suffix;
        String appPassword = "PactApp-" + suffix;
        String schema = "managed";

        try {
            createAuthoritativeFixture(
                    adminConfig,
                    database,
                    owner,
                    oldGrantor,
                    oldGrantorPassword,
                    appRole,
                    appPassword,
                    schema
            );

            PostgreSqlConfig authoritativeConfig = PostgreSqlConfig.from(
                    Map.of(
                            "jdbc-url", adminConfig.jdbcUrl(),
                            "username", adminConfig.username(),
                            "password", adminConfig.password()
                    )
            );
            JdbcPostgreSqlClient client =
                    new JdbcPostgreSqlClient(authoritativeConfig);
            PostgreSqlBackend backend =
                    new PostgreSqlBackend(BACKEND_ID, client);
            PactState desired = authoritativeState(
                    database,
                    schema,
                    appRole
            );

            PostgreSqlConfig nonSuperuserAuthoritativeConfig =
                    PostgreSqlConfig.from(Map.of(
                            "jdbc-url", adminConfig.jdbcUrl(),
                            "username", oldGrantor,
                            "password", oldGrantorPassword
                    ));
            PostgreSqlBackend nonSuperuserBackend = new PostgreSqlBackend(
                    BACKEND_ID,
                    new JdbcPostgreSqlClient(
                            nonSuperuserAuthoritativeConfig
                    )
            );
            assertThrows(
                    BackendOperationException.class,
                    () -> nonSuperuserBackend.prepareTransaction(
                            PactState.empty(),
                            desired
                    )
            );

            backend.prepareTransaction(PactState.empty(), desired).apply();
            assertEquals(
                    Set.of(
                            grant(
                                    new GrantTarget(database, null, null, null),
                                    appRole,
                                    Privilege.CONNECT
                            ),
                            grant(
                                    new GrantTarget(database, schema, null, null),
                                    appRole,
                                    Privilege.USAGE
                            ),
                            grant(
                                    new GrantTarget(
                                            database, schema, TABLE, null
                                    ),
                                    appRole,
                                    Privilege.SELECT
                            ),
                            grant(
                                    new GrantTarget(database, schema, null, null),
                                    "PUBLIC",
                                    Privilege.USAGE
                            ),
                            grant(
                                    new GrantTarget(
                                            database, schema, TABLE, null
                                    ),
                                    "PUBLIC",
                                    Privilege.SELECT
                            )
                    ),
                    client.getManagedGrants(Set.of(database))
            );
            assertCanSelect(
                    adminConfig,
                    database,
                    appRole,
                    appPassword,
                    schema
            );
            assertThrows(SQLException.class, () -> assertCanSelect(
                    adminConfig,
                    database,
                    oldGrantor,
                    oldGrantorPassword,
                    schema
            ));
            assertPublicDefaultsRevoked(
                    adminConfig,
                    database,
                    schema
            );
            assertNoGrantOptions(adminConfig, database, schema);

            backend.prepareTransaction(desired, emptyPolicy(database)).apply();
            assertTrue(client.getManagedGrants(Set.of(database)).isEmpty());
            assertPublicDefaultsRevoked(
                    adminConfig,
                    database,
                    schema
            );

        }
        finally {
            dropDatabaseAndRole(
                    adminConfig,
                    database,
                    owner,
                    oldGrantor,
                    appRole
            );
        }
    }

    @Test
    void authoritativeAdoptionPreservesObjectsAndRollbackReappliesEmptyDeclaration()
            throws Exception {
        PostgreSqlConfig adminConfig = PostgreSqlConfig.from(Map.of(
                "jdbc-url", required("PACT_IT_POSTGRESQL_JDBC_URL"),
                "username", required("PACT_IT_POSTGRESQL_USERNAME"),
                "password", required("PACT_IT_POSTGRESQL_PASSWORD")
        ));
        PostgreSqlConfig authoritativeConfig = PostgreSqlConfig.from(Map.of(
                "jdbc-url", adminConfig.jdbcUrl(),
                "username", adminConfig.username(),
                "password", adminConfig.password()
        ));
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String database = "pact_it_adopt_" + suffix;
        String owner = "pact_it_adopt_owner_" + suffix;
        String oldGrantor = "pact_it_adopt_grantor_" + suffix;
        String runtime = "pact_it_adopt_runtime_" + suffix;
        String reporter = "pact_it_adopt_reporter_" + suffix;
        String obsoleteRole = "pact_it_adopt_obsolete_" + suffix;
        String salesSchema = "sales";
        String reportingSchema = "reporting";
        String ordersTable = "orders";
        String reportTable = "daily";
        JdbcPostgreSqlClient client =
                new JdbcPostgreSqlClient(authoritativeConfig);
        PostgreSqlBackend backend = new PostgreSqlBackend(BACKEND_ID, client);

        try {
            try (Connection connection = adminConnection(adminConfig);
                 Statement statement = connection.createStatement()) {
                for (String role : Set.of(
                        owner, oldGrantor, runtime, reporter, obsoleteRole
                )) {
                    statement.execute(
                            "CREATE ROLE " + quoteIdentifier(role) + " NOLOGIN"
                    );
                }
                statement.execute(
                        "CREATE DATABASE " + quoteIdentifier(database)
                                + " OWNER " + quoteIdentifier(owner)
                );
            }

            try (Connection connection = databaseConnection(
                    adminConfig,
                    database,
                    adminConfig.username(),
                    adminConfig.password()
            ); Statement statement = connection.createStatement()) {
                statement.execute("SET ROLE " + quoteIdentifier(owner));
                statement.execute(
                        "CREATE SCHEMA " + quoteIdentifier(salesSchema)
                );
                statement.execute(
                        "CREATE TABLE " + quoteIdentifier(salesSchema) + "."
                                + quoteIdentifier(ordersTable)
                                + " (id integer PRIMARY KEY, note text)"
                );
                statement.execute(
                        "INSERT INTO " + quoteIdentifier(salesSchema) + "."
                                + quoteIdentifier(ordersTable)
                                + " VALUES (1, 'kept data')"
                );
                statement.execute(
                        "CREATE SCHEMA " + quoteIdentifier(reportingSchema)
                );
                statement.execute(
                        "CREATE TABLE " + quoteIdentifier(reportingSchema) + "."
                                + quoteIdentifier(reportTable) + " (day date)"
                );
                statement.execute(
                        "INSERT INTO " + quoteIdentifier(reportingSchema) + "."
                                + quoteIdentifier(reportTable)
                                + " VALUES (DATE '2026-10-01')"
                );
                statement.execute(
                        "GRANT CONNECT ON DATABASE " + quoteIdentifier(database)
                                + " TO " + quoteIdentifier(oldGrantor)
                                + " WITH GRANT OPTION"
                );
                statement.execute(
                        "GRANT USAGE ON SCHEMA " + quoteIdentifier(salesSchema)
                                + " TO " + quoteIdentifier(oldGrantor)
                                + " WITH GRANT OPTION"
                );
                statement.execute(
                        "GRANT SELECT, UPDATE ON TABLE "
                                + quoteIdentifier(salesSchema) + "."
                                + quoteIdentifier(ordersTable) + " TO "
                                + quoteIdentifier(oldGrantor)
                                + " WITH GRANT OPTION"
                );
                statement.execute(
                        "GRANT CONNECT ON DATABASE " + quoteIdentifier(database)
                                + " TO " + quoteIdentifier(reporter)
                );
                statement.execute(
                        "GRANT USAGE ON SCHEMA "
                                + quoteIdentifier(reportingSchema)
                                + " TO " + quoteIdentifier(reporter)
                );
                statement.execute(
                        "GRANT SELECT ON TABLE "
                                + quoteIdentifier(reportingSchema) + "."
                                + quoteIdentifier(reportTable) + " TO "
                                + quoteIdentifier(reporter)
                );
                statement.execute("RESET ROLE");

                statement.execute("SET ROLE " + quoteIdentifier(oldGrantor));
                statement.execute(
                        "GRANT CONNECT ON DATABASE " + quoteIdentifier(database)
                                + " TO " + quoteIdentifier(runtime)
                );
                statement.execute(
                        "GRANT USAGE ON SCHEMA " + quoteIdentifier(salesSchema)
                                + " TO " + quoteIdentifier(runtime)
                );
                statement.execute(
                        "GRANT SELECT, UPDATE ON TABLE "
                                + quoteIdentifier(salesSchema) + "."
                                + quoteIdentifier(ordersTable) + " TO "
                                + quoteIdentifier(runtime)
                );
                statement.execute(
                        "GRANT SELECT ON TABLE "
                                + quoteIdentifier(salesSchema) + "."
                                + quoteIdentifier(ordersTable) + " TO "
                                + quoteIdentifier(obsoleteRole)
                );
                statement.execute("RESET ROLE");
            }

            PactState desired = new PactState(Set.of(
                    permissionAccess(
                            runtime,
                            Map.of(
                                    "database", database,
                                    "schema", salesSchema,
                                    "table", ordersTable
                            ),
                            Map.of(
                                    "database", Set.of("CONNECT"),
                                    "schema", Set.of("USAGE"),
                                    "table", Set.of("SELECT")
                            )
                    ),
                    permissionAccess(
                            reporter,
                            Map.of(
                                    "database", database,
                                    "schema", reportingSchema,
                                    "table", reportTable
                            ),
                            Map.of(
                                    "database", Set.of("CONNECT"),
                                    "schema", Set.of("USAGE"),
                                    "table", Set.of("SELECT")
                            )
                    )
            ));
            Set<Grant> existingGrants = client.getManagedGrants(Set.of(database));
            assertTrue(hasPrivilege(
                    adminConfig,
                    database,
                    "SELECT has_table_privilege("
                            + quoteLiteral(runtime) + ", "
                            + quoteLiteral(salesSchema + "." + ordersTable)
                            + ", 'UPDATE')"
            ));

            var transaction = backend.prepareTransaction(PactState.empty(), desired);
            transaction.apply();
            Set<Grant> expectedGrants = Set.of(
                    grant(new GrantTarget(database, null, null, null),
                            runtime, Privilege.CONNECT),
                    grant(new GrantTarget(database, salesSchema, null, null),
                            runtime, Privilege.USAGE),
                    grant(new GrantTarget(database, salesSchema, ordersTable, null),
                            runtime, Privilege.SELECT),
                    grant(new GrantTarget(database, null, null, null),
                            reporter, Privilege.CONNECT),
                    grant(new GrantTarget(database, reportingSchema, null, null),
                            reporter, Privilege.USAGE),
                    grant(new GrantTarget(
                            database, reportingSchema, reportTable, null
                    ), reporter, Privilege.SELECT)
            );
            assertEquals(
                    expectedGrants,
                    client.getManagedGrants(Set.of(database))
            );
            assertTablePrivilege(
                    adminConfig, database, runtime, salesSchema, ordersTable,
                    "UPDATE", false
            );
            assertTablePrivilege(
                    adminConfig, database, obsoleteRole, salesSchema, ordersTable,
                    "SELECT", false
            );
            assertTablePrivilege(
                    adminConfig, database, reporter, reportingSchema, reportTable,
                    "SELECT", true
            );
            assertEquals(
                    owner,
                    tableOwner(adminConfig, database, salesSchema, ordersTable)
            );
            assertEquals(
                    1,
                    tableRowCount(adminConfig, database, salesSchema, ordersTable)
            );
            assertEquals(
                    1,
                    tableRowCount(
                            adminConfig, database, reportingSchema, reportTable
                    )
            );

            transaction.rollback();
            assertEquals(
                    Set.of(),
                    client.getManagedGrants(Set.of(database))
            );
            assertTablePrivilege(
                    adminConfig, database, runtime, salesSchema, ordersTable,
                    "UPDATE", false
            );
            assertTablePrivilege(
                    adminConfig, database, obsoleteRole, salesSchema, ordersTable,
                    "SELECT", false
            );
            assertEquals(
                    owner,
                    tableOwner(adminConfig, database, salesSchema, ordersTable)
            );
            assertEquals(
                    1,
                    tableRowCount(adminConfig, database, salesSchema, ordersTable)
            );
        }
        finally {
            dropDatabaseAndRole(
                    adminConfig,
                    database,
                    owner,
                    oldGrantor,
                    runtime,
                    reporter,
                    obsoleteRole
            );
        }
    }

    @Test
    void authoritativeModeAcceptsColumnPrivilegeForTableOwner()
            throws Exception {
        PostgreSqlConfig adminConfig = PostgreSqlConfig.from(Map.of(
                "jdbc-url", required("PACT_IT_POSTGRESQL_JDBC_URL"),
                "username", required("PACT_IT_POSTGRESQL_USERNAME"),
                "password", required("PACT_IT_POSTGRESQL_PASSWORD")
        ));
        PostgreSqlConfig authoritativeConfig = PostgreSqlConfig.from(Map.of(
                "jdbc-url", adminConfig.jdbcUrl(),
                "username", adminConfig.username(),
                "password", adminConfig.password()
        ));
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String database = "pact_it_owner_column_" + suffix;
        String owner = "pact_it_column_owner_" + suffix;
        String table = "foo";
        String column = "name";
        JdbcPostgreSqlClient client =
                new JdbcPostgreSqlClient(authoritativeConfig);
        PostgreSqlBackend backend = new PostgreSqlBackend(BACKEND_ID, client);

        try {
            createDatabase(adminConfig, database);
            try (Connection connection = databaseConnection(
                    adminConfig,
                    database,
                    adminConfig.username(),
                    adminConfig.password()
            ); Statement statement = connection.createStatement()) {
                statement.execute(
                        "CREATE ROLE " + quoteIdentifier(owner) + " NOLOGIN"
                );
                statement.execute(
                        "CREATE TABLE public." + quoteIdentifier(table)
                                + " (" + quoteIdentifier(column) + " text)"
                );
                statement.execute(
                        "ALTER TABLE public." + quoteIdentifier(table)
                                + " OWNER TO " + quoteIdentifier(owner)
                );
            }

            PactState desired = new PactState(Set.of(permissionAccess(
                    owner,
                    Map.of(
                            "database", database,
                            "schema", "public",
                            "table", table,
                            "column", column
                    ),
                    Map.of("column", Set.of("SELECT"))
            )));
            backend.prepareTransaction(PactState.empty(), desired).apply();

            assertTrue(hasPrivilege(
                    adminConfig,
                    database,
                    "SELECT has_column_privilege("
                            + quoteLiteral(owner) + ", "
                            + quoteLiteral("public." + table) + ", "
                            + quoteLiteral(column) + ", 'SELECT')"
            ));

            backend.prepareTransaction(desired, emptyPolicy(database)).apply();
        }
        finally {
            dropDatabaseAndRole(adminConfig, database, owner);
        }
    }

    @Test
    void leavesNativeDefaultsAndReconcilesTheirMaterializedGrantsOnEveryPass() throws Exception {
        var config = lifecycleConfig();
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String database = "pact_defaults_" + suffix;
        String role = "pact_defaults_role_" + suffix;
        createDatabase(config, database);
        try {
            try (var connection = adminConnection(config); var statement = connection.createStatement()) {
                statement.execute("CREATE ROLE " + quoteIdentifier(role));
            }
            try (var connection = databaseConnection(config, database, config.username(), config.password());
                 var statement = connection.createStatement()) {
                statement.execute("CREATE SCHEMA " + SCHEMA);
                statement.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA " + SCHEMA
                        + " GRANT SELECT ON TABLES TO " + quoteIdentifier(role));
                String catalogQuery = """
                        SELECT oid::text || ':' || xmin::text || ':' || defaclacl::text
                        FROM pg_default_acl
                        WHERE defaclnamespace = 'pact_it'::regnamespace
                        """;
                String before;
                try (var rows = statement.executeQuery(catalogQuery)) {
                    assertTrue(rows.next());
                    before = rows.getString(1);
                    assertFalse(rows.next());
                }
                var backend = new PostgreSqlBackend(BACKEND_ID, new JdbcPostgreSqlClient(config));
                var empty = emptyPolicy(database);
                for (String table : List.of("existing_table", "future_table")) {
                    statement.execute("CREATE TABLE " + SCHEMA + "." + table + " (id integer)");
                    assertTablePrivilege(config, database, role, SCHEMA, table, "SELECT", true);
                    backend.prepareTransaction(empty, empty).apply();
                    assertTablePrivilege(config, database, role, SCHEMA, table, "SELECT", false);
                    try (var rows = statement.executeQuery(catalogQuery)) {
                        assertTrue(rows.next());
                        assertEquals(before, rows.getString(1));
                        assertFalse(rows.next());
                    }
                }
            }
        } finally {
            dropDatabaseAndRole(config, database, role);
        }
    }

    @Test
    void reconcilesApplicationDeveloperAndAnalystAccess() throws Exception {
            PostgreSqlConfig adminConfig = PostgreSqlConfig.from(Map.of(
                    "jdbc-url", required("PACT_IT_POSTGRESQL_JDBC_URL"),
                    "username", required("PACT_IT_POSTGRESQL_USERNAME"),
                    "password", required("PACT_IT_POSTGRESQL_PASSWORD")
            ));
            PostgreSqlConfig authoritativeConfig = PostgreSqlConfig.from(Map.of(
                    "jdbc-url", adminConfig.jdbcUrl(),
                    "username", adminConfig.username(),
                    "password", adminConfig.password()
            ));
            String suffix = UUID.randomUUID().toString().replace("-", "");
            String database = "pact_it_app_" + suffix;
            String app = "pact_it_app_role_" + suffix;
            String developer = "pact_it_developer_" + suffix;
            String analystOne = "pact_it_analyst_one_" + suffix;
            String analystTwo = "pact_it_analyst_two_" + suffix;
            String appSchema = "app_data";
            String analystSchema = "analyst_scratch";
            JdbcPostgreSqlClient client =
                    new JdbcPostgreSqlClient(authoritativeConfig);
            PostgreSqlBackend backend = new PostgreSqlBackend(BACKEND_ID, client);

            try {
                createDatabase(adminConfig, database);
                try (Connection connection = databaseConnection(
                        adminConfig,
                        database,
                        adminConfig.username(),
                        adminConfig.password()
                ); Statement statement = connection.createStatement()) {
                    for (String role : Set.of(
                            app, developer, analystOne, analystTwo
                    )) {
                        statement.execute(
                                "CREATE ROLE " + quoteIdentifier(role) + " NOLOGIN"
                        );
                    }
                }

                PactState bootstrap = new PactState(Set.of(
                        permissionAccess(
                                app,
                                Map.of("database", database),
                                Map.of("database", Set.of("CONNECT", "CREATE"))
                        ),
                        permissionAccess(
                                developer,
                                Map.of("database", database),
                                Map.of("database", Set.of("CONNECT"))
                        ),
                        permissionAccess(
                                analystOne,
                                Map.of("database", database),
                                Map.of("database", Set.of("CONNECT", "CREATE"))
                        ),
                        permissionAccess(
                                analystTwo,
                                Map.of("database", database),
                                Map.of("database", Set.of("CONNECT", "CREATE"))
                        )
                ));
                backend.prepareTransaction(PactState.empty(), bootstrap).apply();

                try (Connection connection = databaseConnection(
                        adminConfig,
                        database,
                        adminConfig.username(),
                        adminConfig.password()
                ); Statement statement = connection.createStatement()) {
                    statement.execute("SET ROLE " + quoteIdentifier(app));
                    statement.execute(
                            "CREATE SCHEMA " + quoteIdentifier(appSchema)
                    );
                    statement.execute(
                            "CREATE TABLE " + quoteIdentifier(appSchema)
                                    + ".records (id integer PRIMARY KEY, payload text)"
                    );
                    statement.execute(
                            "CREATE SEQUENCE " + quoteIdentifier(appSchema)
                                    + ".existing_sequence"
                    );
                    statement.execute(
                            "INSERT INTO " + quoteIdentifier(appSchema)
                                    + ".records VALUES (1, 'initial')"
                    );
                    statement.execute("RESET ROLE");
                }

                var desiredAccesses = new java.util.HashSet<>(Set.of(
                        permissionAccess(
                                app,
                                Map.of("database", database),
                                Map.of("database", Set.of("CONNECT", "CREATE"))
                        ),
                        permissionAccess(
                                developer,
                                Map.of("database", database),
                                Map.of("database", Set.of("CONNECT"))
                        ),
                        permissionAccess(
                                analystOne,
                                Map.of("database", database),
                                Map.of("database", Set.of("CONNECT", "CREATE"))
                        ),
                        permissionAccess(
                                analystTwo,
                                Map.of("database", database),
                                Map.of("database", Set.of("CONNECT", "CREATE"))
                        )
                ));
                desiredAccesses.addAll(ownerSelectedAccess(developer, database, appSchema, app,
                        Set.of("SELECT", "INSERT", "UPDATE", "DELETE"), Set.of("USAGE", "SELECT", "UPDATE")));
                for (String analyst : Set.of(analystOne, analystTwo)) {
                    desiredAccesses.addAll(ownerSelectedAccess(analyst, database, appSchema, app,
                            Set.of("SELECT"), Set.of("SELECT")));
                }
                PactState desired = new PactState(desiredAccesses);
                backend.prepareTransaction(bootstrap, desired).apply();

                assertTablePrivilege(
                        adminConfig, database, developer, appSchema, "records",
                        "SELECT", true
                );
                assertTablePrivilege(
                        adminConfig, database, developer, appSchema, "records",
                        "INSERT", true
                );
                assertTablePrivilege(
                        adminConfig, database, developer, appSchema, "records",
                        "UPDATE", true
                );
                assertTablePrivilege(
                        adminConfig, database, developer, appSchema, "records",
                        "DELETE", true
                );
                assertSequencePrivilege(
                        adminConfig, database, developer, appSchema,
                        "existing_sequence", "USAGE", true
                );
                for (String analyst : Set.of(analystOne, analystTwo)) {
                    assertTablePrivilege(
                            adminConfig, database, analyst, appSchema, "records",
                            "SELECT", true
                    );
                    assertTablePrivilege(
                            adminConfig, database, analyst, appSchema, "records",
                            "INSERT", false
                    );
                    assertTablePrivilege(
                            adminConfig, database, analyst, appSchema, "records",
                            "UPDATE", false
                    );
                    assertTablePrivilege(
                            adminConfig, database, analyst, appSchema, "records",
                            "DELETE", false
                    );
                    assertSequencePrivilege(
                            adminConfig, database, analyst, appSchema,
                            "existing_sequence", "SELECT", true
                    );
                    assertSequencePrivilege(
                            adminConfig, database, analyst, appSchema,
                            "existing_sequence", "USAGE", false
                    );
                }
                assertFalse(hasPrivilege(
                        adminConfig, database,
                        "SELECT has_database_privilege("
                                + quoteLiteral(developer) + ", "
                                + quoteLiteral(database) + ", 'CREATE')"
                ));

                try (Connection connection = databaseConnection(
                        adminConfig,
                        database,
                        adminConfig.username(),
                        adminConfig.password()
                ); Statement statement = connection.createStatement()) {
                    statement.execute("SET ROLE " + quoteIdentifier(developer));
                    statement.execute(
                            "INSERT INTO " + quoteIdentifier(appSchema)
                                    + ".records VALUES (2, 'developer write')"
                    );
                    statement.execute(
                            "UPDATE " + quoteIdentifier(appSchema)
                                    + ".records SET payload = 'updated' WHERE id = 2"
                    );
                    statement.execute("RESET ROLE");

                    statement.execute("SET ROLE " + quoteIdentifier(analystOne));
                    try (var rows = statement.executeQuery(
                            "SELECT count(*) FROM " + quoteIdentifier(appSchema)
                                    + ".records"
                    )) {
                        assertTrue(rows.next());
                        assertEquals(2, rows.getInt(1));
                    }
                    statement.execute("RESET ROLE");
                }

                try (Connection connection = databaseConnection(
                        adminConfig,
                        database,
                        adminConfig.username(),
                        adminConfig.password()
                ); Statement statement = connection.createStatement()) {
                    statement.execute("SET ROLE " + quoteIdentifier(app));
                    statement.execute(
                            "CREATE TABLE " + quoteIdentifier(appSchema)
                                    + ".future_records (id integer, payload text)"
                    );
                    statement.execute(
                            "CREATE SEQUENCE " + quoteIdentifier(appSchema)
                                    + ".future_sequence"
                    );
                    statement.execute("RESET ROLE");
                }
                assertTablePrivilege(adminConfig, database, analystOne, appSchema,
                        "future_records", "SELECT", false);
                backend.prepareTransaction(desired, desired).apply();
                for (String analyst : Set.of(analystOne, analystTwo)) {
                    assertTablePrivilege(
                            adminConfig, database, analyst, appSchema,
                            "future_records", "SELECT", true
                    );
                    assertTablePrivilege(
                            adminConfig, database, analyst, appSchema,
                            "future_records", "UPDATE", false
                    );
                    assertSequencePrivilege(
                            adminConfig, database, analyst, appSchema,
                            "future_sequence", "SELECT", true
                    );
                }
                assertSequencePrivilege(
                        adminConfig, database, developer, appSchema,
                        "future_sequence", "USAGE", true
                );

                try (Connection connection = databaseConnection(
                        adminConfig,
                        database,
                        adminConfig.username(),
                        adminConfig.password()
                ); Statement statement = connection.createStatement()) {
                    statement.execute(
                            "SET ROLE " + quoteIdentifier(analystOne)
                    );
                    statement.execute(
                            "CREATE SCHEMA " + quoteIdentifier(analystSchema)
                    );
                    statement.execute(
                            "CREATE TABLE " + quoteIdentifier(analystSchema)
                                    + ".scratch (id integer)"
                    );
                    statement.execute(
                            "INSERT INTO " + quoteIdentifier(analystSchema)
                                    + ".scratch VALUES (1)"
                    );
                    statement.execute(
                            "ALTER TABLE " + quoteIdentifier(analystSchema)
                                    + ".scratch ADD COLUMN note text"
                    );
                    statement.execute(
                            "DROP TABLE " + quoteIdentifier(analystSchema)
                                    + ".scratch"
                    );
                    statement.execute("RESET ROLE");
                }
                assertFalse(hasPrivilege(
                        adminConfig, database,
                        "SELECT has_schema_privilege("
                                + quoteLiteral(analystTwo) + ", "
                                + quoteLiteral(analystSchema) + ", 'USAGE')"
                ));
                assertFalse(hasPrivilege(
                        adminConfig, database,
                        "SELECT has_database_privilege("
                                + quoteLiteral(developer) + ", "
                                + quoteLiteral(database) + ", 'CREATE')"
                ));

                backend.prepareTransaction(desired, emptyPolicy(database)).apply();
            }
            finally {
                dropDatabaseAndRole(
                        adminConfig,
                        database,
                        app,
                        developer,
                        analystOne,
                        analystTwo
                );
            }
    }

    private static void createAuthoritativeFixture(
            PostgreSqlConfig config,
            String database,
            String owner,
            String oldGrantor,
            String oldGrantorPassword,
            String appRole,
            String appPassword,
            String schema
    ) throws SQLException {
        try (Connection connection = adminConnection(config);
             Statement statement = connection.createStatement()) {
            statement.execute(
                    "CREATE ROLE " + quoteIdentifier(owner) + " NOLOGIN"
            );
            statement.execute(
                    "CREATE ROLE " + quoteIdentifier(oldGrantor)
                            + " LOGIN PASSWORD "
                            + quoteLiteral(oldGrantorPassword)
            );
            statement.execute(
                    "CREATE ROLE " + quoteIdentifier(appRole)
                            + " LOGIN PASSWORD " + quoteLiteral(appPassword)
            );
            statement.execute(
                    "CREATE DATABASE " + quoteIdentifier(database)
                            + " OWNER " + quoteIdentifier(owner)
            );
        }

        try (Connection connection = databaseConnection(
                config,
                database,
                config.username(),
                config.password()
        ); Statement statement = connection.createStatement()) {
            statement.execute("SET ROLE " + quoteIdentifier(owner));
            statement.execute("CREATE SCHEMA " + quoteIdentifier(schema));
            statement.execute(
                    "CREATE TABLE " + quoteIdentifier(schema) + "."
                            + quoteIdentifier(TABLE) + " (id integer)"
            );
            statement.execute(
                    "CREATE FUNCTION " + quoteIdentifier(schema)
                            + ".increment(integer) RETURNS integer "
                            + "LANGUAGE SQL IMMUTABLE AS 'SELECT $1 + 1'"
            );
            statement.execute(
                    "GRANT CONNECT ON DATABASE " + quoteIdentifier(database)
                            + " TO " + quoteIdentifier(oldGrantor)
                            + " WITH GRANT OPTION"
            );
            statement.execute(
                    "GRANT USAGE ON SCHEMA " + quoteIdentifier(schema)
                            + " TO " + quoteIdentifier(oldGrantor)
                            + " WITH GRANT OPTION"
            );
            statement.execute(
                    "GRANT SELECT, UPDATE ON TABLE "
                            + quoteIdentifier(schema) + "."
                            + quoteIdentifier(TABLE) + " TO "
                            + quoteIdentifier(oldGrantor)
                            + " WITH GRANT OPTION"
            );
            statement.execute(
                    "GRANT SELECT ON TABLE " + quoteIdentifier(schema) + "."
                            + quoteIdentifier(TABLE) + " TO "
                            + quoteIdentifier(appRole)
                            + " WITH GRANT OPTION"
            );
            statement.execute("RESET ROLE");
            statement.execute("SET ROLE " + quoteIdentifier(oldGrantor));
            statement.execute(
                    "GRANT CONNECT ON DATABASE " + quoteIdentifier(database)
                            + " TO " + quoteIdentifier(appRole)
            );
            statement.execute(
                    "GRANT USAGE ON SCHEMA " + quoteIdentifier(schema)
                            + " TO " + quoteIdentifier(appRole)
            );
            statement.execute(
                    "GRANT SELECT, UPDATE ON TABLE "
                            + quoteIdentifier(schema) + "."
                            + quoteIdentifier(TABLE) + " TO "
                            + quoteIdentifier(appRole)
            );
        }
    }

    private static PactState authoritativeState(
            String database,
            String schema,
            String appRole
    ) {
        PactState appState = new PactState(Set.of(permissionAccess(appRole,
                Map.of("database", database, "schema", schema, "table", TABLE),
                Map.of("database", Set.of("CONNECT"), "schema", Set.of("USAGE"), "table", Set.of("SELECT")))));
        Access publicAccess = new Access(
                "PUBLIC",
                new Resource(
                        BACKEND_ID,
                        Map.of(
                                "database", database,
                                "schema", schema,
                                "table", TABLE
                        )
                ),
                Map.of(
                        "permissions",
                        Value.object(
                                Map.of(
                                        "schema",
                                        Value.set(Set.of(
                                                Value.string("USAGE")
                                        )),
                                        "table",
                                        Value.set(Set.of(
                                                Value.string("SELECT")
                                        ))
                                )
                        )
                )
        );
        Set<Access> accesses = new java.util.HashSet<>(
                appState.accesses()
        );
        accesses.add(publicAccess);
        return new PactState(Set.copyOf(accesses), Set.of());
    }

    private static void assertPublicDefaultsRevoked(
            PostgreSqlConfig config,
            String database,
            String schema
    ) throws SQLException {
        String sql = """
                SELECT
                    EXISTS (
                        SELECT 1
                        FROM pg_catalog.pg_database AS d
                        CROSS JOIN LATERAL pg_catalog.aclexplode(
                            COALESCE(
                                d.datacl,
                                pg_catalog.acldefault('d', d.datdba)
                            )
                        ) AS acl
                        WHERE d.datname = %s
                          AND acl.grantee = 0
                          AND acl.privilege_type IN ('CONNECT', 'TEMPORARY')
                    ),
                    EXISTS (
                        SELECT 1
                        FROM pg_catalog.pg_proc AS p
                        JOIN pg_catalog.pg_namespace AS n
                          ON n.oid = p.pronamespace
                        CROSS JOIN LATERAL pg_catalog.aclexplode(
                            COALESCE(
                                p.proacl,
                                pg_catalog.acldefault('f', p.proowner)
                            )
                        ) AS acl
                        WHERE n.nspname = %s
                          AND p.proname = 'increment'
                          AND acl.grantee = 0
                          AND acl.privilege_type = 'EXECUTE'
                    )
                """.formatted(
                quoteLiteral(database),
                quoteLiteral(schema)
        );
        try (Connection connection = databaseConnection(
                config,
                database,
                config.username(),
                config.password()
        ); Statement statement = connection.createStatement();
             var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            assertFalse(rows.getBoolean(1));
            assertFalse(rows.getBoolean(2));
        }
    }

    private static void assertNoGrantOptions(
            PostgreSqlConfig config,
            String database,
            String schema
    ) throws SQLException {
        String sql = """
                SELECT EXISTS (
                    SELECT 1
                    FROM pg_catalog.pg_namespace AS n
                    CROSS JOIN LATERAL pg_catalog.aclexplode(
                        COALESCE(
                            n.nspacl,
                            pg_catalog.acldefault('n', n.nspowner)
                        )
                    ) AS acl
                    WHERE n.nspname = %s
                      AND acl.grantee <> n.nspowner
                      AND acl.is_grantable
                    UNION ALL
                    SELECT 1
                    FROM pg_catalog.pg_class AS c
                    JOIN pg_catalog.pg_namespace AS n
                      ON n.oid = c.relnamespace
                    CROSS JOIN LATERAL pg_catalog.aclexplode(
                        COALESCE(
                            c.relacl,
                            pg_catalog.acldefault('r', c.relowner)
                        )
                    ) AS acl
                    WHERE n.nspname = %s
                      AND c.relname = %s
                      AND acl.grantee <> c.relowner
                      AND acl.is_grantable
                )
                """.formatted(
                quoteLiteral(schema),
                quoteLiteral(schema),
                quoteLiteral(TABLE)
        );
        try (Connection connection = databaseConnection(
                config,
                database,
                config.username(),
                config.password()
        ); Statement statement = connection.createStatement();
             var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            assertFalse(rows.getBoolean(1));
        }
    }

    private static void assertCanSelect(
            PostgreSqlConfig config,
            String database,
            String role,
            String password,
            String schema
    ) throws SQLException {
        try (Connection connection = databaseConnection(
                config,
                database,
                role,
                password
        ); Statement statement = connection.createStatement()) {
            statement.executeQuery(
                    "SELECT * FROM " + quoteIdentifier(schema) + "."
                            + quoteIdentifier(TABLE)
            ).close();
        }
    }

    private static void createDatabase(
            PostgreSqlConfig config,
            String database
    ) throws SQLException {
        try (Connection connection = adminConnection(config);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE " + quoteIdentifier(database));
        }
    }

    private static void createFixture(
            PostgreSqlConfig config,
            String database,
            String schema
    ) throws SQLException {
        try (Connection connection = databaseConnection(
                config,
                database,
                config.username(),
                config.password()
        ); Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + quoteIdentifier(schema));
            statement.execute(
                    "CREATE TABLE " + quoteIdentifier(schema) + "."
                            + quoteIdentifier(TABLE)
                            + " (id bigint GENERATED BY DEFAULT AS IDENTITY, "
                            + quoteIdentifier(COLUMN) + " text)"
            );
            statement.execute(
                    "CREATE FUNCTION " + quoteIdentifier(schema) + "."
                            + quoteIdentifier(FUNCTION)
                            + "(integer) RETURNS integer LANGUAGE SQL "
                            + "IMMUTABLE AS 'SELECT $1 + 1'"
            );
        }
    }

    private static PactState state(
            String database,
            String schema,
            String role,
            String password,
            String passwordVersion,
            Set<String> tablePrivileges
    ) {
        Map<String, String> target = Map.of(
                "database", database,
                "schema", schema,
                "table", TABLE,
                "column", COLUMN,
                "sequence", SEQUENCE,
                "function", FUNCTION + "(integer)"
        );
        Map<String, Value> permissions = new HashMap<>();
        permissions.put("database", Value.set(Set.of(Value.string("CONNECT"))));
        permissions.put("schema", Value.set(Set.of(Value.string("USAGE"))));
        permissions.put(
                "table",
                Value.set(tablePrivileges.stream().map(Value::string)
                        .collect(java.util.stream.Collectors.toSet()))
        );
        permissions.put("column", Value.set(Set.of(Value.string("UPDATE"))));
        permissions.put("sequence", Value.set(Set.of(Value.string("USAGE"))));
        permissions.put("function", Value.set(Set.of(Value.string("EXECUTE"))));

        Identity identity = new Identity(
                BACKEND_ID,
                role,
                true,
                "integration-test/" + role,
                passwordVersion,
                new SecretValue(password)
        );
        Access access = new Access(
                role,
                new Resource(BACKEND_ID, target),
                Map.of("permissions", Value.object(permissions))
        );
        return new PactState(Set.of(access), Set.of(identity));
    }

    private static boolean hasPrivilege(
            PostgreSqlConfig config,
            String database,
            String query
    ) throws SQLException {
        try (Connection connection = databaseConnection(
                config,
                database,
                config.username(),
                config.password()
        ); Statement statement = connection.createStatement();
             var rows = statement.executeQuery(query)) {
            assertTrue(rows.next());
            return rows.getBoolean(1);
        }
    }

    private static String tableOwner(
            PostgreSqlConfig config,
            String database,
            String schema,
            String table
    ) throws SQLException {
        String sql = """
                SELECT pg_catalog.pg_get_userbyid(c.relowner)
                FROM pg_catalog.pg_class AS c
                JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
                WHERE n.nspname = %s AND c.relname = %s
                """.formatted(quoteLiteral(schema), quoteLiteral(table));
        try (Connection connection = databaseConnection(
                config, database, config.username(), config.password()
        ); Statement statement = connection.createStatement();
             var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getString(1);
        }
    }

    private static int tableRowCount(
            PostgreSqlConfig config,
            String database,
            String schema,
            String table
    ) throws SQLException {
        String sql = "SELECT count(*) FROM " + quoteIdentifier(schema) + "."
                + quoteIdentifier(table);
        try (Connection connection = databaseConnection(
                config, database, config.username(), config.password()
        ); Statement statement = connection.createStatement();
             var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getInt(1);
        }
    }

    private static void assertTablePrivilege(
            PostgreSqlConfig config,
            String database,
            String role,
            String schema,
            String table,
            String privilege,
            boolean expected
    ) throws SQLException {
        assertEquals(
                expected,
                hasPrivilege(
                        config,
                        database,
                        "SELECT has_table_privilege("
                                + quoteLiteral(role) + ", "
                                + quoteLiteral(schema + "." + table) + ", "
                                + quoteLiteral(privilege) + ")"
                ),
                role + " table privilege " + privilege + " on "
                        + schema + "." + table
        );
    }

    private static void assertSequencePrivilege(
            PostgreSqlConfig config,
            String database,
            String role,
            String schema,
            String sequence,
            String privilege,
            boolean expected
    ) throws SQLException {
        assertEquals(
                expected,
                hasPrivilege(
                        config,
                        database,
                        "SELECT has_sequence_privilege("
                                + quoteLiteral(role) + ", "
                                + quoteLiteral(schema + "." + sequence) + ", "
                                + quoteLiteral(privilege) + ")"
                ),
                role + " sequence privilege " + privilege + " on "
                        + schema + "." + sequence
        );
    }

    private static Access permissionAccess(
            String role,
            Map<String, String> target,
            Map<String, Set<String>> permissions
    ) {
        return new Access(
                role,
                new Resource(BACKEND_ID, target),
                Map.of("permissions", Value.object(valueSets(permissions)))
        );
    }

    private static Set<Access> ownerSelectedAccess(String role, String database, String schema, String owner,
            Set<String> tablePrivileges, Set<String> sequencePrivileges) {
        return Set.of(
                permissionAccess(role, Map.of("database", database, "schema", schema),
                        Map.of("schema", Set.of("USAGE"))),
                permissionAccess(role, Map.of("database", database, "schema", schema, "table", "*", "owner", owner),
                        Map.of("table", tablePrivileges)),
                permissionAccess(role, Map.of("database", database, "schema", schema, "sequence", "*", "owner", owner),
                        Map.of("sequence", sequencePrivileges)));
    }

    private static PactState emptyPolicy(String database) {
        return new PactState(Set.of(), Set.of(), Set.of(new Resource(BACKEND_ID, Map.of("database", database))));
    }

    private static Map<String, Value> valueSets(
            Map<String, Set<String>> values
    ) {
        Map<String, Value> result = new HashMap<>();
        values.forEach((key, strings) -> result.put(
                key,
                Value.set(strings.stream()
                        .map(Value::string)
                        .collect(java.util.stream.Collectors.toSet()))
        ));
        return result;
    }

    private static Set<Grant> expectedGrants(
            String database,
            String schema,
            String role,
            String tablePrivilege
    ) {
        return Set.of(
                grant(new GrantTarget(database, null, null, null), role,
                        Privilege.CONNECT),
                grant(new GrantTarget(database, schema, null, null), role,
                        Privilege.USAGE),
                grant(new GrantTarget(database, schema, TABLE, null), role,
                        Privilege.valueOf(tablePrivilege)),
                grant(new GrantTarget(database, schema, TABLE, COLUMN), role,
                        Privilege.UPDATE),
                grant(new GrantTarget(
                        database, schema, null, null, SEQUENCE
                ), role, Privilege.USAGE),
                grant(new GrantTarget(
                        database,
                        schema,
                        null,
                        null,
                        null,
                        new RoutineSignature(FUNCTION, "integer")
                ), role, Privilege.EXECUTE)
        );
    }

    private static Grant grant(
            GrantTarget target,
            String role,
            Privilege privilege
    ) {
        return new Grant(target, role, privilege);
    }

    private static void assertCanLogin(
            PostgreSqlConfig config,
            String database,
            String role,
            String password
    ) throws SQLException {
        try (Connection connection = databaseConnection(
                config,
                database,
                role,
                password
        ); Statement statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("SELECT current_user")) {
                assertTrue(rows.next());
                assertEquals(role, rows.getString(1));
            }
        }
    }

    private static Connection adminConnection(PostgreSqlConfig config)
            throws SQLException {
        return DriverManager.getConnection(
                config.jdbcUrl(),
                config.username(),
                config.password()
        );
    }

    private static Connection databaseConnection(
            PostgreSqlConfig config,
            String database,
            String username,
            String password
    ) throws SQLException {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl(config.jdbcUrl());
        dataSource.setDatabaseName(database);
        return dataSource.getConnection(username, password);
    }

    private static void dropDatabaseAndRole(
            PostgreSqlConfig config,
            String database,
            String... roles
    ) throws SQLException {
        try (Connection connection = adminConnection(config);
             Statement statement = connection.createStatement()) {
            statement.execute(
                    "DROP DATABASE IF EXISTS " + quoteIdentifier(database)
            );
            for (String role : roles) {
                statement.execute(
                        "DROP ROLE IF EXISTS " + quoteIdentifier(role)
                );
            }
        }
    }

    private static String quoteLiteral(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    private static String quoteIdentifier(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "Missing required integration-test environment variable: "
                            + name
            );
        }
        return value;
    }
}
