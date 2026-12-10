package io.github.pactproject.postgresql.client;

import io.github.pactproject.postgresql.PostgreSqlConfig;
import io.github.pactproject.postgresql.PostgreSqlReconciliationMode;
import io.github.pactproject.postgresql.api.PostgreSqlClient;
import io.github.pactproject.postgresql.api.PostgreSqlClientException;
import io.github.pactproject.postgresql.api.ForeignServerWriteProgress;
import io.github.pactproject.api.Identity;
import io.github.pactproject.api.WriteScopeVerifier;
import io.github.pactproject.api.exception.BackendException;
import io.github.pactproject.postgresql.compile.PostgreSqlPolicy;
import io.github.pactproject.postgresql.api.PostgreSqlDatabaseDependencyException;
import io.github.pactproject.postgresql.model.DefaultPrivilegeGrant;
import io.github.pactproject.postgresql.model.DefaultPrivilegeOverride;
import io.github.pactproject.postgresql.model.DefaultPrivilegeScope;
import io.github.pactproject.postgresql.model.DefaultPrivilegeType;
import io.github.pactproject.postgresql.model.Grant;
import io.github.pactproject.postgresql.model.Ownership;
import io.github.pactproject.postgresql.model.GrantLevel;
import io.github.pactproject.postgresql.model.GrantTarget;
import io.github.pactproject.postgresql.model.RoutineSignature;
import io.github.pactproject.postgresql.model.Privilege;
import io.github.pactproject.postgresql.model.ForeignDataWrapperScope;
import io.github.pactproject.postgresql.model.ForeignServerScope;
import io.github.pactproject.postgresql.sync.GrantDiff;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class JdbcPostgreSqlClient implements PostgreSqlClient {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(JdbcPostgreSqlClient.class);
    private static final Pattern JDBC_URL = Pattern.compile(
            "^(jdbc:postgresql:(?://[^/?]*)?)(?:/?([^?]*))?(\\?.*)?$"
    );

    private static final String ACL_GRANTEE =
            "CASE WHEN acl.grantee = 0 THEN 'PUBLIC' ELSE grantee.rolname END";
    private static final String USER_SCHEMA =
            "n.nspname NOT LIKE 'pg!_%' ESCAPE '!' "
                    + "AND n.nspname <> 'information_schema'";
    private static final String RELATION_KINDS =
            "c.relkind IN ('r', 'p', 'v', 'm', 'f')";

    private static final String DATABASE_GRANTS = "SELECT "
            + ACL_GRANTEE + """
            , acl.privilege_type,
                   acl.is_grantable, grantor.rolname,
                   acl.grantor = d.datdba, acl.grantee = d.datdba
            FROM pg_catalog.pg_database AS d
            CROSS JOIN LATERAL pg_catalog.aclexplode(
                COALESCE(d.datacl, pg_catalog.acldefault('d', d.datdba))
            ) AS acl
            LEFT JOIN pg_catalog.pg_roles AS grantee
                ON grantee.oid = acl.grantee
            LEFT JOIN pg_catalog.pg_roles AS grantor ON grantor.oid = acl.grantor
            WHERE d.datname = current_database()""";

    private static final String SCHEMA_GRANTS = "SELECT n.nspname, "
            + ACL_GRANTEE + """
            ,
                   acl.privilege_type, acl.is_grantable, grantor.rolname,
                   acl.grantor = n.nspowner, acl.grantee = n.nspowner
            FROM pg_catalog.pg_namespace AS n
            CROSS JOIN LATERAL pg_catalog.aclexplode(
                COALESCE(n.nspacl, pg_catalog.acldefault('n', n.nspowner))
            ) AS acl
            LEFT JOIN pg_catalog.pg_roles AS grantee
                ON grantee.oid = acl.grantee
            LEFT JOIN pg_catalog.pg_roles AS grantor ON grantor.oid = acl.grantor
            WHERE\s""" + USER_SCHEMA;

    private static final String TABLE_GRANTS =
            "SELECT n.nspname, c.relname, " + ACL_GRANTEE + """
            ,
                   acl.privilege_type, acl.is_grantable, grantor.rolname,
                   acl.grantor = c.relowner, acl.grantee = c.relowner
            FROM pg_catalog.pg_class AS c
            JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
            CROSS JOIN LATERAL pg_catalog.aclexplode(
                COALESCE(c.relacl, pg_catalog.acldefault('r', c.relowner))
            ) AS acl
            LEFT JOIN pg_catalog.pg_roles AS grantee
                ON grantee.oid = acl.grantee
            LEFT JOIN pg_catalog.pg_roles AS grantor ON grantor.oid = acl.grantor
            WHERE\s""" + RELATION_KINDS + " AND " + USER_SCHEMA;

    private static final String COLUMN_GRANTS =
            "SELECT n.nspname, c.relname, a.attname, " + ACL_GRANTEE + """
            ,
                   acl.privilege_type, acl.is_grantable, grantor.rolname,
                   acl.grantor = c.relowner, acl.grantee = c.relowner
            FROM pg_catalog.pg_attribute AS a
            JOIN pg_catalog.pg_class AS c ON c.oid = a.attrelid
            JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
            CROSS JOIN LATERAL pg_catalog.aclexplode(a.attacl) AS acl
            LEFT JOIN pg_catalog.pg_roles AS grantee
                ON grantee.oid = acl.grantee
            LEFT JOIN pg_catalog.pg_roles AS grantor ON grantor.oid = acl.grantor
            WHERE a.attnum > 0 AND NOT a.attisdropped AND\s"""
            + RELATION_KINDS + " AND " + USER_SCHEMA;

    private static final String SEQUENCE_GRANTS =
            "SELECT n.nspname, c.relname, " + ACL_GRANTEE + """
            ,
                   acl.privilege_type, acl.is_grantable, grantor.rolname,
                   acl.grantor = c.relowner, acl.grantee = c.relowner
            FROM pg_catalog.pg_class AS c
            JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace
            CROSS JOIN LATERAL pg_catalog.aclexplode(
                COALESCE(c.relacl, pg_catalog.acldefault('s', c.relowner))
            ) AS acl
            LEFT JOIN pg_catalog.pg_roles AS grantee
                ON grantee.oid = acl.grantee
            LEFT JOIN pg_catalog.pg_roles AS grantor ON grantor.oid = acl.grantor
            WHERE c.relkind = 'S' AND\s""" + USER_SCHEMA;

    private static final String FUNCTION_GRANTS =
            "SELECT n.nspname, p.proname, "
                   + "pg_catalog.oidvectortypes(p.proargtypes), "
                   + ACL_GRANTEE + """
            , acl.privilege_type,
                   acl.is_grantable, grantor.rolname,
                   acl.grantor = p.proowner, acl.grantee = p.proowner
            FROM pg_catalog.pg_proc AS p
            JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
            CROSS JOIN LATERAL pg_catalog.aclexplode(
                COALESCE(p.proacl, pg_catalog.acldefault('f', p.proowner))
            ) AS acl
            LEFT JOIN pg_catalog.pg_roles AS grantee
                ON grantee.oid = acl.grantee
            LEFT JOIN pg_catalog.pg_roles AS grantor ON grantor.oid = acl.grantor
            WHERE p.prokind IN ('f', 'a', 'w') AND\s""" + USER_SCHEMA;

    private static final String PROCEDURE_GRANTS =
            "SELECT n.nspname, p.proname, "
                   + "pg_catalog.oidvectortypes(p.proargtypes), "
                   + ACL_GRANTEE + """
            , acl.privilege_type,
                   acl.is_grantable, grantor.rolname,
                   acl.grantor = p.proowner, acl.grantee = p.proowner
            FROM pg_catalog.pg_proc AS p
            JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
            CROSS JOIN LATERAL pg_catalog.aclexplode(
                COALESCE(p.proacl, pg_catalog.acldefault('f', p.proowner))
            ) AS acl
            LEFT JOIN pg_catalog.pg_roles AS grantee
                ON grantee.oid = acl.grantee
            LEFT JOIN pg_catalog.pg_roles AS grantor ON grantor.oid = acl.grantor
            WHERE p.prokind = 'p' AND\s""" + USER_SCHEMA;

    private static final String LIST_SCHEMAS =
            "SELECT n.nspname FROM pg_catalog.pg_namespace AS n WHERE "
                    + USER_SCHEMA;
    private static final String LIST_TABLES =
            "SELECT c.relname, owner.rolname "
                    + "FROM pg_catalog.pg_class AS c "
                    + "JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace "
                    + "JOIN pg_catalog.pg_roles AS owner ON owner.oid = c.relowner "
                    + "WHERE n.nspname = ? AND " + RELATION_KINDS;
    private static final String LIST_SEQUENCES =
            "SELECT c.relname, owner.rolname "
                    + "FROM pg_catalog.pg_class AS c "
                    + "JOIN pg_catalog.pg_namespace AS n ON n.oid = c.relnamespace "
                    + "JOIN pg_catalog.pg_roles AS owner ON owner.oid = c.relowner "
                    + "WHERE n.nspname = ? AND c.relkind = 'S'";
    private static final String LIST_ROUTINES = """
            SELECT p.proname,
                   pg_catalog.oidvectortypes(p.proargtypes),
                   p.prokind,
                   owner.rolname
            FROM pg_catalog.pg_proc AS p
            JOIN pg_catalog.pg_namespace AS n ON n.oid = p.pronamespace
            JOIN pg_catalog.pg_roles AS owner ON owner.oid = p.proowner
            WHERE n.nspname = ? AND p.prokind IN ('f', 'a', 'w', 'p')
            """;
    private static final String DEFAULT_PRIVILEGE_ACL = """
            SELECT CASE WHEN acl.grantee = 0 THEN 'PUBLIC' ELSE grantee.rolname END,
                   acl.privilege_type, acl.is_grantable, grantor.rolname,
                   acl.grantee = owner.oid
            FROM pg_catalog.pg_default_acl AS d
            JOIN pg_catalog.pg_roles AS owner ON owner.oid = d.defaclrole
            JOIN pg_catalog.pg_namespace AS n ON n.oid = d.defaclnamespace
            CROSS JOIN LATERAL pg_catalog.aclexplode(d.defaclacl) AS acl
            LEFT JOIN pg_catalog.pg_roles AS grantee
                ON grantee.oid = acl.grantee
            LEFT JOIN pg_catalog.pg_roles AS grantor ON grantor.oid = acl.grantor
            WHERE owner.rolname = ? AND n.nspname = ? AND d.defaclobjtype = ?
            """;

    private final PostgreSqlConfig config;

    public JdbcPostgreSqlClient(PostgreSqlConfig config) {
        this.config = config;
    }

    @Override
    public Map<String, PostgreSqlDatabasePlan> planPolicy(PostgreSqlPolicy policy, Set<Identity> identities)
            throws PostgreSqlClientException {
        return inspectPolicy(policy, Set.of(), identities, false).databases();
    }

    @Override
    public PolicyPreview previewPolicy(PostgreSqlPolicy policy, Set<Identity> previous, Set<Identity> identities)
            throws PostgreSqlClientException {
        return inspectPolicy(policy, previous, identities, true);
    }

    private PolicyPreview inspectPolicy(PostgreSqlPolicy policy, Set<Identity> previous,
            Set<Identity> identities, boolean preview)
            throws PostgreSqlClientException {
        if (policy.databases().isEmpty() && identities.isEmpty()) return new PolicyPreview(Map.of(), Map.of(), List.of());
        Set<String> ensured = identities.stream().filter(Identity::ensure).map(Identity::principal)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        Map<String, String> scope;
        Map<String, Boolean> logins;
        List<String> incomplete = new ArrayList<>();
        try (Connection connection = connectConfiguredDatabase()) {
            beginPolicyTransaction(connection, true);
            for (Identity identity : identities) {
                if (config.username().equals(identity.principal())) {
                    throw new SQLException("PostgreSQL JDBC login is protected from identity management");
                }
            }
            logins = JdbcReferences.identityLogins(connection, identities, preview);
            var memberships = JdbcRoleMemberships.plan(connection, config, identities, true);
            if (preview) {
                var previousByPrincipal = previous.stream()
                        .collect(java.util.stream.Collectors.toMap(Identity::principal, identity -> identity));
                for (Identity identity : identities.stream().sorted(java.util.Comparator.comparing(Identity::principal)).toList()) {
                    if (!logins.containsKey(identity.principal())) {
                        incomplete.add("Reconciliation would create role '" + identity.principal() + "'");
                    }
                    if (maySetPassword(previousByPrincipal.get(identity.principal()), identity)) {
                        incomplete.add("Reconciliation may set a password for role '" + identity.principal() + "'");
                    }
                }
                if (!memberships.isEmpty()) {
                    incomplete.add("Reconciliation would grant " + memberships.grants().size() + " and revoke "
                            + memberships.revokes().size() + " direct role membership(s)");
                }
            }
            scope = physicalScopes(connection, clusterIdentifier(connection), policy.databases().keySet());
        } catch (SQLException | RuntimeException e) {
            throw new PostgreSqlClientException("Failed to prepare PostgreSQL database or role scope", e);
        }

        Map<String, PostgreSqlDatabasePlan> plans = new java.util.TreeMap<>();
        for (String database : new java.util.TreeSet<>(scope.keySet())) {
            try (Connection connection = connect(database)) {
                int version = beginPolicyTransaction(connection, true);
                verifyDatabaseScope(connection, database, scope.get(database));
                var rules = policy.databases().get(database);
                validateRuleRoles(connection, rules, ensured);
                JdbcPolicyCatalog catalog = new JdbcPolicyCatalog(connection, database, rules);
                var desired = catalog.materialize(version);
                var ownership = JdbcOwnership.resolve(connection, database, desired.ownerships(), ensured);
                Set<AclGrant> acl = loadAclGrants(connection, database);
                var owners = new java.util.HashMap<GrantTarget, String>();
                catalog.objects().forEach((target, row) -> owners.put(target, row.owner()));
                if (preview && incomplete.isEmpty()) {
                    var sql = JdbcPolicySql.plan(connection, catalog, desired, ownership, acl);
                    plans.put(database, new PostgreSqlDatabasePlan(scope.get(database), owners, acl,
                            desired.grants(), desired.ownerships(), sql.statements(), sql.incompleteReason()));
                } else {
                    boolean unchanged = catalog.projectOwners(desired.ownerships()).entrySet().stream()
                            .allMatch(entry -> entry.getValue().equals(owners.get(entry.getKey())))
                            && JdbcPolicySql.aclMatches(desired.grants(), acl);
                    plans.put(database, new PostgreSqlDatabasePlan(scope.get(database), owners, acl,
                            desired.grants(), desired.ownerships(), List.of(), null, unchanged));
                }
            } catch (SQLException | RuntimeException e) {
                throw new PostgreSqlDatabaseDependencyException(database,
                        "Failed to plan PostgreSQL policy in database '" + database + "'", e);
            }
        }
        return new PolicyPreview(plans, logins, incomplete);
    }

    @Override
    public void synchronizePolicyDatabase(String database, List<PostgreSqlPolicy.Rule> rules, String physicalScope,
            WriteScopeVerifier verifier) throws PostgreSqlClientException, BackendException {
        try (Connection connection = connect(database)) {
            int version = beginPolicyTransaction(connection, false);
            verifyDatabaseScope(connection, database, physicalScope);
            try {
                acquireDatabaseWriteLock(connection);
                validateRuleRoles(connection, rules, Set.of());
                JdbcPolicyCatalog before = new JdbcPolicyCatalog(connection, database, rules);
                var desired = before.materialize(version);
                var ownership = JdbcOwnership.resolve(connection, database, desired.ownerships(), Set.of());
                var sql = JdbcPolicySql.plan(connection, before, desired, ownership, loadAclGrants(connection, database));
                // A complete, empty plan proves that owners and the full authoritative
                // direct ACL (including grant options and built-in ACL entries) already
                // match. Reuse that proof instead of repeating catalog and ACL reads.
                // The transaction advisory lock serializes PACT writers for this database;
                // external writers remain subject to PostgreSQL transaction isolation.
                if (sql.incompleteReason() == null && sql.ownership().isEmpty()
                        && sql.revocations().isEmpty() && sql.additions().isEmpty()) {
                    connection.commit();
                    return;
                }
                verifier.verify();
                if (sql.incompleteReason() == null) executeSql(connection, database, sql.ownership());
                else JdbcOwnership.apply(connection, database, desired.ownerships());
                JdbcPolicyCatalog after = new JdbcPolicyCatalog(connection, database, rules);
                var verified = after.materialize(version);
                verifyCatalogIdentities(before, after);
                if (!verified.equals(desired)) {
                    throw new SQLException("PostgreSQL owner or selector policy changed during reconciliation");
                }
                if (sql.incompleteReason() == null) {
                    var actual = after.objects();
                    if (sql.ownersAfterOwnership().entrySet().stream().anyMatch(entry ->
                            !entry.getValue().equals(actual.get(entry.getKey()).owner()))) {
                        throw new SQLException("PostgreSQL did not apply the planned owners");
                    }
                    if (sql.aclAfterOwnership().equals(loadAclGrants(connection, database))) {
                        executeSql(connection, database, sql.revocations());
                        Set<Grant> remaining = authoritativeGrants(loadAclGrants(connection, database), verified.grants());
                        var additions = remaining.equals(sql.grantsAfterRevocations()) ? sql.additions()
                                : grantCommands(verified.grants(), remaining);
                        executeSql(connection, database, additions);
                        verifyAuthoritativeAcl(connection, database, verified.grants());
                    } else {
                        synchronizeAuthoritativeDatabase(connection, database, verified.grants());
                    }
                } else {
                    synchronizeAuthoritativeDatabase(connection, database, verified.grants());
                }
                verifyCatalogIdentities(after, new JdbcPolicyCatalog(connection, database, rules));
                connection.commit();
            } catch (BackendException | SQLException | RuntimeException e) {
                rollback(connection, e);
                throw e;
            }
        } catch (SQLException | RuntimeException e) {
            throw new PostgreSqlDatabaseDependencyException(database,
                    "Failed to synchronize PostgreSQL policy in database '" + database + "'", e);
        }
    }

    private static void verifyCatalogIdentities(JdbcPolicyCatalog before, JdbcPolicyCatalog after) throws SQLException {
        var existing = before.objects();
        var current = after.objects();
        if (!existing.keySet().equals(current.keySet())) throw new SQLException("PostgreSQL object paths changed");
        for (var entry : existing.entrySet()) {
            var next = current.get(entry.getKey());
            if (entry.getValue().oid() != next.oid() || entry.getValue().subId() != next.subId()
                    || !java.util.Objects.equals(entry.getValue().kind(), next.kind())) {
                throw new SQLException("PostgreSQL object identity changed: " + entry.getKey());
            }
        }
    }

    private void validateRuleRoles(Connection connection, List<PostgreSqlPolicy.Rule> rules, Set<String> ensured)
            throws SQLException {
        Set<String> referenced = new HashSet<>();
        for (var rule : rules) {
            if (!"PUBLIC".equals(rule.principal())) referenced.add(rule.principal());
            if (rule.owner() != null) referenced.add(rule.owner());
            if (!rule.ownership().isEmpty() && config.username().equals(rule.principal())) {
                throw new SQLException("PostgreSQL JDBC login is protected from ownership management");
            }
        }
        JdbcReferences.requireRoles(connection, referenced, ensured);
    }

    static final String POLICY_SEARCH_PATH = "SET LOCAL search_path TO pg_catalog";

    private int beginPolicyTransaction(Connection connection, boolean readOnly) throws SQLException {
        if (config.reconciliationMode() != PostgreSqlReconciliationMode.AUTHORITATIVE) {
            throw new SQLException("PostgreSQL object policies require authoritative reconciliation");
        }
        connection.setReadOnly(readOnly);
        connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        connection.setAutoCommit(false);
        try (var statement = connection.createStatement()) {
            statement.execute(POLICY_SEARCH_PATH);
        }
        verifyAuthoritativeSuperuser(connection);
        try (var query = connection.createStatement(); var rows = query.executeQuery("SHOW server_version_num")) {
            if (!rows.next()) throw new SQLException("Missing PostgreSQL server version");
            int version = rows.getInt(1);
            if (version < 160000 || rows.next()) throw new SQLException("PostgreSQL object policies require PostgreSQL 16 or later");
            return version;
        }
    }

    private static String clusterIdentifier(Connection connection) throws SQLException {
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT system_identifier::text FROM pg_catalog.pg_control_system()")) {
            if (!rows.next()) throw new SQLException("Missing PostgreSQL cluster identity");
            String id = JdbcPolicyCatalog.required(rows, 1);
            if (!id.matches("[0-9]+") || rows.next()) throw new SQLException("Invalid PostgreSQL cluster identity");
            return id;
        }
    }

    static Map<String, String> physicalScopes(Connection connection, String cluster, Set<String> databases)
            throws SQLException, PostgreSqlDatabaseDependencyException {
        if (databases.isEmpty()) return Map.of();
        Map<String, String> scopes = new HashMap<>();
        var names = connection.createArrayOf("text", databases.stream().sorted().toArray(String[]::new));
        try (var query = connection.prepareStatement("""
                SELECT oid, datistemplate, datallowconn, datname
                FROM pg_catalog.pg_database WHERE datname::text COLLATE pg_catalog."C" = ANY (?)
                """)) {
            query.setArray(1, names);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    String database = JdbcPolicyCatalog.required(rows, 4);
                    if (!databases.contains(database)) throw new SQLException("Unexpected PostgreSQL database: " + database);
                    try {
                        String scope = physicalScope(rows, cluster, database);
                        if (scopes.putIfAbsent(database, scope) != null) {
                            throw new SQLException("Ambiguous PostgreSQL database: " + database);
                        }
                    } catch (SQLException e) {
                        throw unavailableDatabase(database, e);
                    }
                }
            }
        } finally {
            names.free();
        }
        for (String database : new java.util.TreeSet<>(databases)) {
            if (!scopes.containsKey(database)) {
                throw unavailableDatabase(database, new SQLException("PostgreSQL database does not exist: " + database));
            }
        }
        return scopes;
    }

    private static PostgreSqlDatabaseDependencyException unavailableDatabase(String database, SQLException cause) {
        return new PostgreSqlDatabaseDependencyException(database, "Unavailable PostgreSQL database '" + database + "'", cause);
    }

    private static String physicalScope(ResultSet rows, String cluster, String database) throws SQLException {
        long oid = JdbcPolicyCatalog.oid(rows, 1);
        boolean template = rows.getBoolean(2);
        if (rows.wasNull() || template) throw new SQLException("PostgreSQL template database is outside reconciliation scope");
        boolean acceptsConnections = rows.getBoolean(3);
        if (rows.wasNull() || !acceptsConnections) throw new SQLException("PostgreSQL database is unavailable: " + database);
        return "postgresql:" + cluster + ":" + oid;
    }

    private static void verifyDatabaseScope(Connection connection, String database, String expected) throws SQLException {
        try (var query = connection.prepareStatement("""
                SELECT d.oid, d.datistemplate, d.datallowconn, c.system_identifier::text
                FROM pg_catalog.pg_database AS d CROSS JOIN pg_catalog.pg_control_system() AS c
                WHERE d.datname = pg_catalog.current_database()
                  AND d.datname::text COLLATE pg_catalog."C" = ?
                """)) {
            query.setString(1, database);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("PostgreSQL connection did not resolve expected database: " + database);
                String cluster = JdbcPolicyCatalog.required(rows, 4);
                if (!cluster.matches("[0-9]+") || !physicalScope(rows, cluster, database).equals(expected) || rows.next()) {
                    throw new SQLException("Physical PostgreSQL database identity changed: " + database);
                }
            }
        }
    }

    private static void acquireDatabaseWriteLock(Connection connection) throws SQLException {
        try (var query = connection.createStatement();
             var rows = query.executeQuery("SELECT pg_catalog.pg_try_advisory_xact_lock(1346454356, 1)")) {
            if (!rows.next() || !rows.getBoolean(1) || rows.next()) {
                throw new SQLException("Another PACT writer holds the PostgreSQL database reconciliation lock");
            }
        }
    }

    @Override
    public Set<Grant> getManagedGrants(Set<String> databases)
            throws PostgreSqlClientException {
        Set<Grant> result = new HashSet<>();
        for (String database : new java.util.TreeSet<>(databases)) {
            try (Connection connection = connectScopeDatabase(database, false)) {
                if (connection == null) continue;
                verifyAuthoritativeSuperuser(connection);
                try (Statement statement = connection.createStatement()) {
                    statement.execute("SET search_path TO pg_catalog");
                }
                result.addAll(loadManagedGrants(connection, database));
            }
            catch (SQLException | RuntimeException e) {
                throw new PostgreSqlClientException(
                        "Failed to read PACT-owned PostgreSQL grants in database '"
                                + database + "'",
                        e
                );
            }
        }
        return Set.copyOf(result);
    }

    @Override
    public Set<DefaultPrivilegeGrant> getManagedDefaultPrivileges(
            Set<DefaultPrivilegeScope> scopes
    ) throws PostgreSqlClientException {
        Set<DefaultPrivilegeGrant> result = new HashSet<>();
        Set<String> databases = scopes.stream()
                .map(DefaultPrivilegeScope::database)
                .collect(java.util.stream.Collectors.toSet());
        for (String database : databases) {
            Set<DefaultPrivilegeScope> databaseScopes = scopes.stream()
                    .filter(scope -> scope.database().equals(database))
                    .collect(java.util.stream.Collectors.toSet());
            try (Connection connection = connectScopeDatabase(database, false)) {
                if (connection == null) continue;
                verifyAuthoritativeSuperuser(connection);
                try (Statement statement = connection.createStatement()) {
                    statement.execute("SET search_path TO pg_catalog");
                }
                for (AclDefaultPrivilege acl
                        : loadAclDefaultPrivileges(connection, databaseScopes)) {
                    if (isManagedDefaultPrivilege(acl, database)) {
                        result.add(acl.grant());
                    }
                }
            }
            catch (SQLException e) {
                throw new PostgreSqlClientException(
                        "Failed to read PACT-owned PostgreSQL default "
                                + "privileges in database '" + database + "'",
                        e
                );
            }
        }
        return Set.copyOf(result);
    }

    @Override
    public void validateReferences(Set<Grant> grants, Set<DefaultPrivilegeGrant> defaults,
            Set<Identity> identities) throws PostgreSqlClientException {
        Set<String> ensured = identities.stream().filter(Identity::ensure).map(Identity::principal)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        if (!identities.isEmpty()) {
            try (Connection connection = connectConfiguredDatabase()) {
                verifyAuthoritativeSuperuser(connection);
                connection.setReadOnly(true);
                JdbcReferences.identities(connection, identities);
                JdbcRoleMemberships.plan(connection, config, identities, true);
            } catch (SQLException | RuntimeException e) {
                throw new PostgreSqlClientException("Failed to validate PostgreSQL identity references", e);
            }
        }
        Set<String> databases = grants.stream().map(Grant::database)
                .collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new));
        defaults.forEach(value -> databases.add(value.scope().database()));
        for (String database : databases) {
            try (Connection connection = connect(database)) {
                verifyAuthoritativeSuperuser(connection);
                connection.setReadOnly(true);
                connection.setSchema("pg_catalog");
                JdbcReferences.grants(connection, database, grants, defaults, ensured);
            } catch (SQLException | RuntimeException e) {
                throw new PostgreSqlClientException("Failed to validate PostgreSQL references in database '"
                        + database + "'", e);
            }
        }
    }

    @Override
    public void reconcileIdentities(
            Set<Identity> previous,
            Set<Identity> desired
    ) throws PostgreSqlClientException {
        try {
            reconcileIdentities(previous, desired, () -> {});
        } catch (BackendException e) {
            throw new PostgreSqlClientException("Failed to verify PostgreSQL identity scope", e);
        }
    }

    @Override
    public boolean reconcileIdentities(Set<Identity> previous, Set<Identity> desired, WriteScopeVerifier verifier)
            throws PostgreSqlClientException, BackendException {
        if (desired.isEmpty()) {
            return false;
        }
        for (Identity identity : desired) {
            if (identity.passwordSource() != null
                    && identity.password() == null) {
                throw new PostgreSqlClientException(
                        "Password Secret was not resolved for PostgreSQL role '"
                                + identity.principal() + "'"
                );
            }
        }

        Map<String, Identity> previousByPrincipal = new java.util.HashMap<>();
        for (Identity identity : previous) {
            previousByPrincipal.put(identity.principal(), identity);
        }

        return inIdentityTransaction("reconcile PostgreSQL identities", connection -> {
            var memberships = JdbcRoleMemberships.plan(connection, config, desired, true);
            List<Identity> ordered = desired.stream().sorted(java.util.Comparator.comparing(Identity::principal)).toList();
            boolean changed = false;
            for (Identity identity : ordered) {
                changed |= reconcileIdentity(connection, previousByPrincipal.get(identity.principal()), identity, verifier);
            }
            if (!memberships.isEmpty()) verifier.verify();
            JdbcRoleMemberships.apply(connection, config, desired, memberships);
            return changed || !memberships.isEmpty();
        });
    }

    @Override
    public void restoreRoleMemberships(Set<Identity> identities) throws PostgreSqlClientException {
        try {
            restoreRoleMemberships(identities, () -> {});
        } catch (BackendException e) {
            throw new PostgreSqlClientException("Failed to verify PostgreSQL membership scope", e);
        }
    }

    @Override
    public void restoreRoleMemberships(Set<Identity> identities, WriteScopeVerifier verifier)
            throws PostgreSqlClientException, BackendException {
        if (identities.isEmpty()) return;
        inIdentityTransaction("restore PostgreSQL role memberships", connection -> {
            var memberships = JdbcRoleMemberships.plan(connection, config, identities, false);
            if (!memberships.isEmpty()) verifier.verify();
            JdbcRoleMemberships.apply(connection, config, identities, memberships);
            return !memberships.isEmpty();
        });
    }

    private boolean inIdentityTransaction(String operation, IdentityOperation work)
            throws PostgreSqlClientException, BackendException {
        try (Connection connection = connectConfiguredDatabase()) {
            verifyAuthoritativeSuperuser(connection);
            connection.setAutoCommit(false);
            try {
                boolean changed = work.run(connection);
                connection.commit();
                log.debug("phase=identity_sync result=committed operation={}", operation);
                return changed;
            } catch (BackendException | SQLException | RuntimeException e) {
                rollback(connection, e);
                throw e;
            }
        } catch (SQLException | RuntimeException e) {
            throw new PostgreSqlClientException("Failed to " + operation, e);
        }
    }

    @FunctionalInterface
    private interface IdentityOperation { boolean run(Connection connection) throws SQLException, BackendException; }

    @Override
    public void validateOwnerships(Set<Ownership> desired, Set<String> ensuredRoles)
            throws PostgreSqlClientException {
        if (desired.isEmpty()) return;
        requireOwnershipMode();
        for (String database : desired.stream().map(owner -> owner.target().database())
                .collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new))) {
            try (Connection connection = connect(database)) {
                verifyAuthoritativeSuperuser(connection);
                JdbcOwnership.resolve(connection, database, desired, ensuredRoles);
            } catch (SQLException | RuntimeException e) {
                throw new PostgreSqlClientException("Failed to validate PostgreSQL ownership in database '"
                        + database + "'", e);
            }
        }
    }

    private void requireOwnershipMode() throws PostgreSqlClientException {
        if (config.reconciliationMode() != PostgreSqlReconciliationMode.AUTHORITATIVE) {
            throw new PostgreSqlClientException("PostgreSQL ownership requires authoritative reconciliation mode");
        }
    }

    @Override
    public void validateForeignServerAccess(Set<ForeignServerScope> usages,
            Set<ForeignServerScope> transitionScope, Set<ForeignDataWrapperScope> wrapperUsages,
            Set<ForeignDataWrapperScope> wrapperScope, Set<Identity> identities,
            ForeignServerWriteProgress progress) throws PostgreSqlClientException {
        if ((!usages.isEmpty() || !transitionScope.isEmpty() || !wrapperUsages.isEmpty() || !wrapperScope.isEmpty())
                && config.reconciliationMode() != PostgreSqlReconciliationMode.AUTHORITATIVE) {
            throw new PostgreSqlClientException("PostgreSQL foreign-server and foreign-data-wrapper USAGE require authoritative reconciliation mode");
        }
        Set<String> ensuredRoles = identities.stream().filter(Identity::ensure).map(Identity::principal)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        Set<String> databases = new java.util.TreeSet<>();
        usages.forEach(value -> databases.add(value.database()));
        transitionScope.forEach(value -> databases.add(value.database()));
        wrapperUsages.forEach(value -> databases.add(value.database()));
        wrapperScope.forEach(value -> databases.add(value.database()));
        for (String database : databases) {
            boolean required = usages.stream().anyMatch(value -> database.equals(value.database()))
                    || wrapperUsages.stream().anyMatch(value -> database.equals(value.database()));
            try (Connection connection = connectScopeDatabase(database, required)) {
                if (connection == null) continue;
                verifyAuthoritativeSuperuser(connection);
                connection.setReadOnly(true);
                Set<ForeignServerScope> dbUsages = usages.stream().filter(value -> database.equals(value.database()))
                        .collect(java.util.stream.Collectors.toUnmodifiableSet());
                Set<ForeignServerScope> dbScope = transitionScope.stream().filter(value -> database.equals(value.database()))
                        .collect(java.util.stream.Collectors.toUnmodifiableSet());
                Set<ForeignDataWrapperScope> dbWrapperUsages = wrapperUsages.stream()
                        .filter(value -> database.equals(value.database())).collect(java.util.stream.Collectors.toUnmodifiableSet());
                Set<ForeignDataWrapperScope> dbWrapperScope = wrapperScope.stream()
                        .filter(value -> database.equals(value.database())).collect(java.util.stream.Collectors.toUnmodifiableSet());
                JdbcForeignServers.validate(connection, dbUsages, dbScope, ensuredRoles, progress);
                JdbcForeignDataWrappers.validate(connection, dbWrapperUsages, dbWrapperScope, ensuredRoles, progress);
            } catch (SQLException | RuntimeException e) {
                throw new PostgreSqlClientException("Failed to validate PostgreSQL foreign-server access in database '"
                        + database + "'", e);
            }
        }
    }

    @Override
    public void synchronizeForeignServerAccess(Set<ForeignServerScope> transitionScope,
            Set<ForeignServerScope> usages, Set<ForeignDataWrapperScope> wrapperScope,
            Set<ForeignDataWrapperScope> wrapperUsages, ForeignServerWriteProgress progress)
            throws PostgreSqlClientException {
        validateForeignServerAccess(usages, transitionScope, wrapperUsages, wrapperScope, Set.of(), progress);
        Set<String> databases = java.util.stream.Stream.concat(
                        transitionScope.stream().map(ForeignServerScope::database),
                        wrapperScope.stream().map(ForeignDataWrapperScope::database))
                .collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new));
        for (String database : databases) {
            boolean required = usages.stream().anyMatch(value -> database.equals(value.database()))
                    || wrapperUsages.stream().anyMatch(value -> database.equals(value.database()));
            try (Connection connection = connectScopeDatabase(database, required)) {
                if (connection == null) continue;
                verifyAuthoritativeSuperuser(connection);
                connection.setAutoCommit(false);
                try {
                    try (Statement statement = connection.createStatement()) {
                        statement.execute("SET LOCAL search_path TO pg_catalog");
                    }
                    JdbcForeignServers.synchronize(connection, database, transitionScope, usages, progress);
                    JdbcForeignDataWrappers.synchronize(connection, database, wrapperScope, wrapperUsages, progress);
                    connection.commit();
                } catch (SQLException | RuntimeException e) {
                    rollback(connection, e);
                    throw e;
                }
            } catch (SQLException | RuntimeException e) {
                throw new PostgreSqlClientException("Failed to reconcile PostgreSQL foreign-server access in database '"
                        + database + "'", e);
            }
        }
    }

    @Override
    public void synchronize(
            Set<String> databases,
            Set<Grant> desired,
            Set<DefaultPrivilegeGrant> desiredDefaults,
            Set<DefaultPrivilegeScope> defaultScopes,
            Set<DefaultPrivilegeOverride> overrides
    )
            throws PostgreSqlClientException {
        synchronize(databases, desired, desiredDefaults, defaultScopes, overrides, Set.of());
    }

    @Override
    public void synchronize(Set<String> databases, Set<Grant> desired,
            Set<DefaultPrivilegeGrant> desiredDefaults, Set<DefaultPrivilegeScope> defaultScopes,
            Set<DefaultPrivilegeOverride> overrides, Set<Ownership> ownerships)
            throws PostgreSqlClientException {
        // Identities have been ensured by the backend. Recheck every desired
        // reference across databases before even the first ACL transaction.
        validateReferences(desired, desiredDefaults, Set.of());
        if (!ownerships.isEmpty()) {
            requireOwnershipMode();
            if (ownerships.stream().anyMatch(owner -> !databases.contains(owner.target().database()))) {
                throw new PostgreSqlClientException("Desired ownership is outside PostgreSQL reconciliation scope");
            }
            // Preflight every database before the first database can commit.
            validateOwnerships(ownerships, Set.of());
        }
        for (Grant grant : desired) {
            if (!databases.contains(grant.database())) {
                throw new PostgreSqlClientException(
                        "Desired grant is outside its PostgreSQL reconciliation scope"
                );
            }
        }
        for (DefaultPrivilegeScope scope : defaultScopes) {
            if (!databases.contains(scope.database())) {
                throw new PostgreSqlClientException(
                        "Default privilege scope is outside its PostgreSQL "
                                + "reconciliation scope"
                );
            }
        }
        for (DefaultPrivilegeGrant grant : desiredDefaults) {
            if (!defaultScopes.contains(grant.scope())) {
                throw new PostgreSqlClientException(
                        "Desired default privilege is outside its PostgreSQL "
                                + "reconciliation scope"
                );
            }
        }
        // Each database needs its own connection, so the sync is atomic per
        // database only; the backend transaction compensates across databases.
        for (String database : new java.util.TreeSet<>(databases)) {
            boolean required = desired.stream().anyMatch(grant -> database.equals(grant.database()))
                    || desiredDefaults.stream().anyMatch(grant -> database.equals(grant.scope().database()))
                    || ownerships.stream().anyMatch(owner -> database.equals(owner.target().database()));
            try (Connection connection = connectScopeDatabase(database, required)) {
                if (connection == null) continue;
                verifyAuthoritativeSuperuser(connection);
                connection.setAutoCommit(false);
                log.debug("database={} phase=database_sync result=started", database);
                try {
                    synchronizeDatabase(
                            connection,
                            database,
                            desired,
                            desiredDefaults,
                            defaultScopes,
                            overrides,
                            ownerships
                    );
                    connection.commit();
                    log.debug("database={} phase=database_sync result=committed", database);
                }
                catch (SQLException | RuntimeException e) {
                    log.debug("database={} action=rollback result=attempted error_type={}", database, e.getClass().getSimpleName());
                    rollback(connection, e);
                    throw e;
                }
            }
            catch (SQLException | RuntimeException e) {
                throw new PostgreSqlClientException(
                        "Failed to synchronize PostgreSQL grants in database '"
                                + database + "'",
                        e
                );
            }
        }
    }

    private void synchronizeDatabase(
            Connection connection,
            String database,
            Set<Grant> desired,
            Set<DefaultPrivilegeGrant> desiredDefaults,
            Set<DefaultPrivilegeScope> defaultScopes,
            Set<DefaultPrivilegeOverride> overrides,
            Set<Ownership> ownerships
    ) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET LOCAL search_path TO pg_catalog");
        }
        JdbcOwnership.apply(connection, database, ownerships);
        List<Grant> databaseGrants = desired.stream()
                .filter(grant -> grant.database().equals(database))
                .toList();
        Set<Grant> wanted = expand(
                connection,
                database,
                databaseGrants
        );
        Set<DefaultPrivilegeScope> databaseDefaultScopes = defaultScopes.stream()
                .filter(scope -> scope.database().equals(database))
                .collect(java.util.stream.Collectors.toSet());
        Set<DefaultPrivilegeGrant> databaseDefaults = desiredDefaults.stream()
                .filter(grant -> grant.scope().database().equals(database))
                .collect(java.util.stream.Collectors.toSet());
        Set<Grant> inherited = expandDefaultPrivileges(
                connection,
                database,
                databaseDefaults
        );
        inherited.removeIf(grant -> overrides.stream()
                .anyMatch(override -> override.matches(grant)));
        wanted.addAll(inherited);

        if (config.reconciliationMode()
                == PostgreSqlReconciliationMode.AUTHORITATIVE) {
            synchronizeAuthoritativeDatabase(connection, database, wanted);
        }
        else {
            if (wanted.stream().anyMatch(grant -> "PUBLIC".equals(grant.role()))) {
                throw new SQLException(
                        "PostgreSQL PUBLIC grants require authoritative "
                                + "reconciliation mode"
                );
            }
            Set<Grant> actual = loadManagedGrants(connection, database);
            GrantDiff.Result diff = GrantDiff.diff(actual, wanted);
            if (!diff.delete().isEmpty() || !diff.create().isEmpty()) {
                for (Grant grant : diff.delete()) {
                    execute(connection, "REVOKE", grant);
                }
                actual = loadManagedGrants(connection, database);
                for (Grant grant : GrantDiff.diff(actual, wanted).create()) {
                    execute(connection, "GRANT", grant);
                }
                GrantDiff.Result remaining = GrantDiff.diff(
                        loadManagedGrants(connection, database),
                        wanted
                );
                if (!remaining.create().isEmpty()
                        || !remaining.delete().isEmpty()) {
                    throw new SQLException(
                            "PostgreSQL did not apply the complete desired ACL "
                                    + "in database '" + database + "' ("
                                    + remaining.create().size()
                                    + " grant(s) missing, "
                                    + remaining.delete().size()
                                    + " stale grant(s) remain); verify the "
                                    + "grantor's authority and GRANT OPTION"
                    );
                }
            }
        }
        synchronizeDefaultPrivileges(
                connection,
                database,
                databaseDefaults,
                databaseDefaultScopes
        );
    }

    private void synchronizeDefaultPrivileges(
            Connection connection,
            String database,
            Set<DefaultPrivilegeGrant> desired,
            Set<DefaultPrivilegeScope> scopes
    ) throws SQLException {
        if (scopes.isEmpty()) {
            return;
        }
        if (config.reconciliationMode()
                == PostgreSqlReconciliationMode.GRANTOR
                && desired.stream().anyMatch(
                        grant -> "PUBLIC".equals(grant.role()))) {
            throw new SQLException(
                    "PostgreSQL PUBLIC default privileges require "
                            + "authoritative reconciliation mode"
            );
        }

        List<AclDefaultPrivilege> revocations = new ArrayList<>();
        for (AclDefaultPrivilege acl
                : loadAclDefaultPrivileges(connection, scopes)) {
            if (isManagedDefaultPrivilege(acl, database)
                    && (!desired.contains(acl.grant()) || acl.grantable())) {
                revocations.add(acl);
            }
        }
        revocations.sort(java.util.Comparator
                .comparing(AclDefaultPrivilege::grantor)
                .thenComparing(acl -> acl.grant().toString()));
        for (AclDefaultPrivilege acl : revocations) {
            executeDefaultPrivilege(
                    connection,
                    "REVOKE",
                    acl.grant(),
                    acl.grantable() && desired.contains(acl.grant()),
                    acl.grantor()
            );
        }

        Set<DefaultPrivilegeGrant> actual = managedDefaultPrivileges(
                loadAclDefaultPrivileges(connection, scopes),
                database
        );
        for (DefaultPrivilegeGrant grant : desired.stream()
                .sorted(java.util.Comparator.comparing(
                        DefaultPrivilegeGrant::toString
                ))
                .toList()) {
            if (!actual.contains(grant)) {
                executeDefaultPrivilege(
                        connection, "GRANT", grant, false, null
                );
            }
        }

        Set<AclDefaultPrivilege> finalAcl =
                loadAclDefaultPrivileges(connection, scopes);
        Set<DefaultPrivilegeGrant> finalPrivileges =
                managedDefaultPrivileges(finalAcl, database);
        Set<DefaultPrivilegeGrant> missing = new HashSet<>(desired);
        missing.removeAll(finalPrivileges);
        Set<DefaultPrivilegeGrant> stale =
                new HashSet<>(finalPrivileges);
        stale.removeAll(desired);
        long grantOptions = 0;
        for (AclDefaultPrivilege acl : finalAcl) {
            if (isManagedDefaultPrivilege(acl, database) && acl.grantable()) {
                grantOptions++;
            }
        }
        if (!missing.isEmpty() || !stale.isEmpty() || grantOptions > 0) {
            throw new SQLException(
                    "PostgreSQL default privilege reconciliation is "
                            + "incomplete in database '" + database + "' ("
                            + missing.size() + " missing, "
                            + stale.size() + " stale, "
                            + grantOptions + " grant option(s) remain)"
            );
        }
    }

    private Set<DefaultPrivilegeGrant> managedDefaultPrivileges(
            Set<AclDefaultPrivilege> acl,
            String database
    ) throws SQLException {
        Set<DefaultPrivilegeGrant> result = new HashSet<>();
        for (AclDefaultPrivilege entry : acl) {
            if (isManagedDefaultPrivilege(entry, database)) {
                result.add(entry.grant());
            }
        }
        return result;
    }

    private void executeDefaultPrivilege(
            Connection connection,
            String operation,
            DefaultPrivilegeGrant grant,
            boolean grantOptionOnly,
            String grantor
    ) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            if (grantor != null) {
                statement.execute(
                        "SET LOCAL ROLE " + quoteIdentifier(grantor)
                );
            }
            String sql = defaultPrivilegeStatement(operation, grant, grantOptionOnly);
            log.debug("database={} action=default_privilege result=started grant={} sql={}", grant.scope().database(), grant, sql);
            statement.execute(sql);
            log.debug("database={} action=default_privilege result=executed grant={}", grant.scope().database(), grant);
            if (grantor != null) {
                statement.execute("SET LOCAL ROLE NONE");
            }
        }
    }

    static String defaultPrivilegeStatement(
            String operation,
            DefaultPrivilegeGrant grant,
            boolean grantOptionOnly
    ) {
        DefaultPrivilegeScope scope = grant.scope();
        String prefix = "ALTER DEFAULT PRIVILEGES FOR ROLE "
                + quoteIdentifier(scope.creator()) + " IN SCHEMA "
                + quoteIdentifier(scope.schema()) + " ";
        String action = operation + " ";
        if (grantOptionOnly) {
            action += "GRANT OPTION FOR ";
        }
        action += grant.privilege().name() + " ON "
                + scope.type().sqlType()
                + ("GRANT".equals(operation) ? " TO " : " FROM ")
                + grantee(grant.role());
        return prefix + action;
    }

    private void synchronizeAuthoritativeDatabase(
            Connection connection,
            String database,
            Set<Grant> wanted
    ) throws SQLException {
        Set<AclGrant> actual = loadAclGrants(connection, database);
        for (AclGrant acl : revocations(actual, wanted)) {
            executeSql(connection, database, revokeCommands(connection, acl, wanted.contains(acl.grant())));
        }
        Set<Grant> actualGrants = authoritativeGrants(loadAclGrants(connection, database), wanted);
        executeSql(connection, database, grantCommands(wanted, actualGrants));
        verifyAuthoritativeAcl(connection, database, wanted);
    }

    static List<AclGrant> revocations(Set<AclGrant> actual, Set<Grant> wanted) {
        return actual.stream()
            .filter(acl -> !acl.granteeIsOwner())
            .filter(acl -> !wanted.contains(acl.grant())
                    || acl.grantable())
            .sorted(java.util.Comparator
                    .comparingInt((AclGrant acl) -> revokeOrder(
                            acl.grant().target().level()
                    ))
                    .reversed()
                    .thenComparing(AclGrant::grantor)
                    .thenComparing(acl -> acl.grant().toString()))
                .toList();
    }

    static List<String> grantCommands(Set<Grant> wanted, Set<Grant> actual) {
        return wanted.stream().filter(grant -> !actual.contains(grant))
                .map(grant -> statement("GRANT", grant)).sorted().toList();
    }

    private void verifyAuthoritativeAcl(Connection connection, String database, Set<Grant> wanted)
            throws SQLException {
        Set<AclGrant> finalAcl = loadAclGrants(connection, database);
        Set<Grant> finalGrants = authoritativeGrants(finalAcl, wanted);
        Set<Grant> missing = new HashSet<>(wanted);
        missing.removeAll(finalGrants);
    Set<Grant> stale = authoritativeManagedGrants(finalAcl);
        stale.removeAll(wanted);
        long grantOptions = finalAcl.stream()
                .filter(acl -> !acl.granteeIsOwner()
                        && acl.grantable())
                .count();
        if (!missing.isEmpty() || !stale.isEmpty() || grantOptions > 0) {
            throw new SQLException(
                    "PostgreSQL authoritative ACL reconciliation is incomplete "
                            + "in database '" + database + "' ("
                            + missing.size() + " missing grant(s), "
                            + stale.size() + " stale grant(s), "
                            + grantOptions + " grant option(s) remain)"
            );
        }
    }

    private static int revokeOrder(GrantLevel level) {
        return switch (level) {
            case COLUMN -> 4;
            case TABLE, SEQUENCE, FUNCTION, PROCEDURE, FOREIGN_SERVER, FOREIGN_DATA_WRAPPER -> 3;
            case SCHEMA -> 2;
            case DATABASE -> 1;
        };
    }

    static Set<Grant> authoritativeGrants(
            Set<AclGrant> aclGrants,
            Set<Grant> wanted
    ) {
        Set<Grant> result = new HashSet<>();
        Map<GrantTarget, Set<String>> ownerGranteesByTarget = new HashMap<>();
        for (AclGrant acl : aclGrants) {
            if (!acl.granteeIsOwner()) {
                result.add(acl.grant());
            } else {
                ownerGranteesByTarget.computeIfAbsent(acl.grant().target(), ignored -> new HashSet<>())
                        .add(acl.grant().role());
            }
        }
        for (Grant grant : wanted) {
            GrantTarget ownedTarget = grant.target().level() == GrantLevel.COLUMN
                    ? grant.target().pathTo(GrantLevel.TABLE)
                    : grant.target();
            if (ownerGranteesByTarget.getOrDefault(ownedTarget, Set.of()).contains(grant.role())) {
                result.add(grant);
            }
        }
        return result;
    }

    private Set<Grant> authoritativeManagedGrants(Set<AclGrant> aclGrants) {
        Set<Grant> result = new HashSet<>();
        for (AclGrant acl : aclGrants) {
            if (!acl.granteeIsOwner()) {
                result.add(acl.grant());
            }
        }
        return result;
    }

    static List<String> revokeCommands(
            Connection connection,
            AclGrant acl,
            boolean grantOptionOnly
    ) throws SQLException {
        Grant temporaryUsage = null;
        GrantTarget target = acl.grant().target();
        if (target.schema() != null && target.level() != GrantLevel.SCHEMA) {
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT pg_catalog.has_schema_privilege(r.oid, n.oid, 'USAGE')
                    FROM pg_catalog.pg_roles r CROSS JOIN pg_catalog.pg_namespace n
                    WHERE r.rolname = ? AND n.nspname = ?
                    """)) {
                query.setString(1, acl.grantor());
                query.setString(2, target.schema());
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) throw new SQLException("Missing PostgreSQL ACL grantor/schema reference");
                    boolean usage = rows.getBoolean(1);
                    if (rows.wasNull() || rows.next()) throw new SQLException("Malformed PostgreSQL grantor privilege catalog");
                    if (!usage) {
                        // Ownership need not include schema USAGE. Resolve REVOKE as
                        // the recorded grantor without leaving it any extra rights.
                        // This grant and its revoke are invisible outside this transaction.
                        temporaryUsage = new Grant(new GrantTarget(target.database(), target.schema(), null, null),
                                acl.grantor(), Privilege.USAGE);
                    }
                }
            }
        }
        List<String> sql = new ArrayList<>();
        if (temporaryUsage != null) sql.add(statement("GRANT", temporaryUsage));
        sql.add("SET LOCAL ROLE " + quoteIdentifier(acl.grantor()));
        sql.add(revokeStatement(acl.grant(), grantOptionOnly) + " CASCADE");
        sql.add("SET LOCAL ROLE NONE");
        if (temporaryUsage != null) sql.add(statement("REVOKE", temporaryUsage));
        return List.copyOf(sql);
    }

    private static void executeSql(Connection connection, String database, List<String> sql) throws SQLException {
        if (sql.isEmpty()) return;
        try (Statement statement = connection.createStatement()) {
            for (String command : sql) {
                log.debug("database={} action=policy_sql result=started sql={}", database, command);
                statement.execute(command);
                log.debug("database={} action=policy_sql result=executed sql={}", database, command);
            }
        }
    }

    private void verifyAuthoritativeSuperuser(Connection connection)
            throws SQLException {
        if (config.reconciliationMode()
                != PostgreSqlReconciliationMode.AUTHORITATIVE) {
            return;
        }
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT rolsuper FROM pg_catalog.pg_roles "
                             + "WHERE rolname = current_user"
             )) {
            if (!rows.next() || !rows.getBoolean(1)) {
                throw new SQLException(
                        "PostgreSQL authoritative reconciliation requires "
                                + "a superuser login"
                );
            }
        }
    }

    static String jdbcUrlFor(String jdbcUrl, String database) {
        Matcher matcher = JDBC_URL.matcher(jdbcUrl);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Unsupported PostgreSQL jdbc-url");
        }
        String prefix = matcher.group(1);
        String query = matcher.group(3) == null ? "" : matcher.group(3);
        String encoded = URLEncoder.encode(database, StandardCharsets.UTF_8)
                .replace("+", "%20");
        String separator = prefix.contains("//") ? "/" : "";
        return prefix + separator + encoded + query;
    }

    private Connection connect(String database) throws SQLException {
        return DriverManager.getConnection(
                jdbcUrlFor(config.jdbcUrl(), database),
                config.username(),
                config.password()
        );
    }

    private Connection connectConfiguredDatabase() throws SQLException {
        return DriverManager.getConnection(
                config.jdbcUrl(),
                config.username(),
                config.password()
        );
    }

    private boolean reconcileIdentity(
            Connection connection,
            Identity previous,
            Identity desired,
            WriteScopeVerifier verifier
    ) throws SQLException, BackendException {
        Boolean canLogin = roleCanLogin(connection, desired.principal());
        if (canLogin == null) {
            if (!desired.ensure()) {
                throw new SQLException(
                        "PostgreSQL role '" + desired.principal()
                                + "' does not exist; set ensure: true to create it"
                );
            }
            String sql = "CREATE ROLE " + quoteIdentifier(desired.principal())
                    + " LOGIN"
                    + (desired.password() == null
                    ? ""
                    : " PASSWORD " + quotePassword(desired.password().reveal()));
            verifier.verify();
            executeIdentityDdl(
                    connection,
                    sql,
                    desired.principal(),
                    "create"
            );
            return true;
        }

        if (desired.password() != null
                && !canLogin) {
            throw new SQLException(
                    "PostgreSQL role '" + desired.principal()
                            + "' does not have LOGIN; PACT does not alter existing role attributes"
            );
        }
        if (desired.password() != null
                && passwordChanged(previous, desired)) {
            String sql = "ALTER ROLE " + quoteIdentifier(desired.principal())
                    + " PASSWORD " + quotePassword(desired.password().reveal());
            verifier.verify();
            executeIdentityDdl(
                    connection,
                    sql,
                    desired.principal(),
                    "set password for"
            );
            return true;
        }
        return false;
    }

    private Boolean roleCanLogin(Connection connection, String role)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT rolcanlogin FROM pg_catalog.pg_roles WHERE rolname = ?"
        )) {
            statement.setString(1, role);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getBoolean(1) : null;
            }
        }
    }

    private static boolean passwordChanged(
            Identity previous,
            Identity desired
    ) {
        return previous == null
                || !java.util.Objects.equals(
                        previous.passwordSource(),
                        desired.passwordSource()
                )
                || !java.util.Objects.equals(
                        previous.passwordVersion(),
                        desired.passwordVersion()
                );
    }

    static boolean maySetPassword(Identity previous, Identity desired) {
        return desired.passwordSource() != null
                && (desired.passwordVersion() == null || passwordChanged(previous, desired));
    }

    private static void executeIdentityDdl(
            Connection connection,
            String sql,
            String role,
            String operation
    ) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            // Identity SQL can contain a password: log only the operation and role.
            log.debug("action=identity_ddl result=started principal={} operation={}", role, operation);
            statement.execute(sql);
            log.debug("action=identity_ddl result=executed principal={} operation={}", role, operation);
        }
        catch (SQLException e) {
            throw new SQLException(
                    "Failed to " + operation + " PostgreSQL role '"
                            + role + "' (SQLState " + e.getSQLState() + ")",
                    e.getSQLState()
            );
        }
    }

    static String quotePassword(String password) throws SQLException {
        if (password.indexOf('\0') >= 0) {
            throw new SQLException(
                    "PostgreSQL passwords cannot contain a zero byte"
            );
        }
        StringBuilder literal = new StringBuilder("E'");
        for (int i = 0; i < password.length(); i++) {
            char current = password.charAt(i);
            if (current == '\\') {
                literal.append("\\\\");
            }
            else if (current == '\'') {
                literal.append("''");
            }
            else {
                literal.append(current);
            }
        }
        return literal.append('\'').toString();
    }

    private Set<Grant> loadManagedGrants(Connection connection, String database)
            throws SQLException {
        Set<Grant> result = new HashSet<>();
        for (AclGrant acl : loadAclGrants(connection, database)) {
            Grant grant = acl.grant();
            if (config.reconciliationMode()
                    == PostgreSqlReconciliationMode.AUTHORITATIVE) {
                if (!acl.granteeIsOwner()) {
                    result.add(grant);
                }
                continue;
            }

            if (!config.username().equals(acl.grantor())
                    || config.username().equals(grant.role())
                    || "PUBLIC".equals(grant.role())) {
                continue;
            }
            if (acl.grantable()) {
                throw new SQLException(
                        "PACT grantor has a grant-option privilege on "
                                + grant.target().level().key()
                                + " in database '" + database
                                + "'; grant options are outside the managed contract"
                );
            }
            result.add(grant);
        }
        return Set.copyOf(result);
    }

    private Set<AclGrant> loadAclGrants(
            Connection connection,
            String database
    ) throws SQLException {
        Set<AclGrant> result = new HashSet<>();
        try (Statement statement = connection.createStatement()) {
            try (ResultSet rows = statement.executeQuery(DATABASE_GRANTS)) {
                while (rows.next()) {
                    result.add(aclGrant(
                            new GrantTarget(database, null, null, null),
                            rows.getString(1),
                            rows.getString(2),
                            rows.getBoolean(3),
                            rows.getString(4),
                            rows.getBoolean(5),
                            rows.getBoolean(6)
                    ));
                }
            }
            try (ResultSet rows = statement.executeQuery(SCHEMA_GRANTS)) {
                while (rows.next()) {
                    result.add(aclGrant(
                            new GrantTarget(database, rows.getString(1), null, null),
                            rows.getString(2),
                            rows.getString(3),
                            rows.getBoolean(4),
                            rows.getString(5),
                            rows.getBoolean(6),
                            rows.getBoolean(7)
                    ));
                }
            }
            try (ResultSet rows = statement.executeQuery(TABLE_GRANTS)) {
                while (rows.next()) {
                    result.add(aclGrant(
                            new GrantTarget(
                                    database,
                                    rows.getString(1),
                                    rows.getString(2),
                                    null
                            ),
                            rows.getString(3),
                            rows.getString(4),
                            rows.getBoolean(5),
                            rows.getString(6),
                            rows.getBoolean(7),
                            rows.getBoolean(8)
                    ));
                }
            }
            try (ResultSet rows = statement.executeQuery(COLUMN_GRANTS)) {
                while (rows.next()) {
                    result.add(aclGrant(
                            new GrantTarget(
                                    database,
                                    rows.getString(1),
                                    rows.getString(2),
                                    rows.getString(3)
                            ),
                            rows.getString(4),
                            rows.getString(5),
                            rows.getBoolean(6),
                            rows.getString(7),
                            rows.getBoolean(8),
                            rows.getBoolean(9)
                    ));
                }
            }
            try (ResultSet rows = statement.executeQuery(SEQUENCE_GRANTS)) {
                while (rows.next()) {
                    result.add(aclGrant(
                            new GrantTarget(
                                    database,
                                    rows.getString(1),
                                    null,
                                    null,
                                    rows.getString(2)
                            ),
                            rows.getString(3),
                            rows.getString(4),
                            rows.getBoolean(5),
                            rows.getString(6),
                            rows.getBoolean(7),
                            rows.getBoolean(8)
                    ));
                }
            }
            try (ResultSet rows = statement.executeQuery(FUNCTION_GRANTS)) {
                while (rows.next()) {
                    result.add(aclGrant(
                            new GrantTarget(
                                    database,
                                    rows.getString(1),
                                    null,
                                    null,
                                    null,
                                    RoutineSignature.parse(
                                            quoteIdentifier(rows.getString(2))
                                                    + "(" + rows.getString(3) + ")"
                                    ),
                                    null
                            ),
                            rows.getString(4),
                            rows.getString(5),
                            rows.getBoolean(6),
                            rows.getString(7),
                            rows.getBoolean(8),
                            rows.getBoolean(9)
                    ));
                }
            }
            try (ResultSet rows = statement.executeQuery(PROCEDURE_GRANTS)) {
                while (rows.next()) {
                    result.add(aclGrant(
                            new GrantTarget(
                                    database,
                                    rows.getString(1),
                                    null,
                                    null,
                                    null,
                                    null,
                                    RoutineSignature.parse(
                                            quoteIdentifier(rows.getString(2))
                                                    + "(" + rows.getString(3) + ")"
                                    )
                            ),
                            rows.getString(4),
                            rows.getString(5),
                            rows.getBoolean(6),
                            rows.getString(7),
                            rows.getBoolean(8),
                            rows.getBoolean(9)
                    ));
                }
            }
        }
        loadForeignObjectAcl(connection, database, result, true);
        loadForeignObjectAcl(connection, database, result, false);
        return Set.copyOf(result);
    }

    private static void loadForeignObjectAcl(Connection connection, String database, Set<AclGrant> result,
            boolean wrapper) throws SQLException {
        String catalog = wrapper ? "pg_foreign_data_wrapper" : "pg_foreign_server";
        String prefix = wrapper ? "fdw" : "srv";
        String sql = """
                SELECT o.%1$sname, %2$s, acl.privilege_type, acl.is_grantable, grantor.rolname,
                    acl.grantor = o.%1$sowner, acl.grantee = o.%1$sowner
                FROM pg_catalog.%3$s o
                CROSS JOIN LATERAL pg_catalog.aclexplode(
                    COALESCE(o.%1$sacl, pg_catalog.acldefault('%4$s', o.%1$sowner))
                ) AS acl
                LEFT JOIN pg_catalog.pg_roles grantee ON grantee.oid = acl.grantee
                LEFT JOIN pg_catalog.pg_roles grantor ON grantor.oid = acl.grantor
                """.formatted(prefix, ACL_GRANTEE, catalog, wrapper ? "F" : "S");
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                String name = JdbcPolicyCatalog.required(rows, 1);
                GrantTarget target = new GrantTarget(database, null, null, null, null, null, null,
                        wrapper ? name : null, wrapper ? null : name);
                if (!result.add(aclGrant(target, rows.getString(2), rows.getString(3), rows.getBoolean(4),
                        rows.getString(5), rows.getBoolean(6), rows.getBoolean(7)))) {
                    throw new SQLException("Duplicate PostgreSQL foreign object ACL for " + target);
                }
            }
        }
    }

    private Set<AclDefaultPrivilege> loadAclDefaultPrivileges(
            Connection connection,
            Set<DefaultPrivilegeScope> scopes
    ) throws SQLException {
        Set<AclDefaultPrivilege> result = new HashSet<>();
        for (DefaultPrivilegeScope scope : scopes) {
            try (PreparedStatement statement =
                         connection.prepareStatement(DEFAULT_PRIVILEGE_ACL)) {
                statement.setString(1, scope.creator());
                statement.setString(2, scope.schema());
                statement.setString(3, scope.type().catalogType());
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        String privilegeName = rows.getString(2);
                        Privilege privilege;
                        try {
                            privilege = Privilege.parse(
                                    scope.type().privilegeLevel(),
                                    privilegeName
                            );
                        }
                        catch (IllegalArgumentException e) {
                            throw new SQLException(
                                    "Unsupported PostgreSQL default ACL "
                                            + "privilege: " + privilegeName,
                                    e
                            );
                        }
                        result.add(new AclDefaultPrivilege(
                                new DefaultPrivilegeGrant(
                                        scope,
                                        rows.getString(1),
                                        privilege
                                ),
                                rows.getString(4),
                                rows.getBoolean(3),
                                rows.getBoolean(5)
                        ));
                    }
                }
            }
        }
        return Set.copyOf(result);
    }

    private boolean isManagedDefaultPrivilege(
            AclDefaultPrivilege acl,
            String database
    ) throws SQLException {
        if (acl.granteeIsOwner()) {
            return false;
        }
        if (config.reconciliationMode()
                == PostgreSqlReconciliationMode.AUTHORITATIVE) {
            return true;
        }
        DefaultPrivilegeGrant grant = acl.grant();
        if (!config.username().equals(acl.grantor())
                || config.username().equals(grant.role())
                || "PUBLIC".equals(grant.role())) {
            return false;
        }
        if (acl.grantable()) {
            throw new SQLException(
                    "PACT grantor has a grant-option default privilege in "
                            + "database '" + database + "'; grant options are "
                            + "outside the managed contract"
            );
        }
        return true;
    }

    private static AclGrant aclGrant(
            GrantTarget target,
            String role,
            String privilege,
            boolean grantable,
            String grantor,
            boolean grantorIsOwner,
            boolean granteeIsOwner
    ) throws SQLException {
        try {
            return new AclGrant(
                    new Grant(
                            target,
                            role,
                            Privilege.parse(target.level(), privilege)
                    ),
                    grantor,
                    grantable,
                    grantorIsOwner,
                    granteeIsOwner
            );
        }
        catch (IllegalArgumentException e) {
            throw new SQLException(
                    "Unsupported PostgreSQL ACL privilege: " + privilege, e
            );
        }
    }

    private Connection connectScopeDatabase(String database, boolean required) throws SQLException {
        try {
            return connect(database);
        } catch (SQLException e) {
            // PostgreSQL's exact invalid_catalog_name response is native cascade
            // cleanup for a removed previous scope. Never hide authorization or
            // transport failures, and never skip a required desired database.
            if (!required && "3D000".equals(e.getSQLState())) {
                log.debug("database={} phase=scope result=absent reason=database_not_found", database);
                return null;
            }
            throw e;
        }
    }

    private Set<Grant> expand(
            Connection connection,
            String database,
            List<Grant> grants
    ) throws SQLException {
        Set<Grant> result = new HashSet<>();
        for (Grant grant : grants) {
            if (grant.target().level() == GrantLevel.FUNCTION
                    || grant.target().level() == GrantLevel.PROCEDURE) {
                result.add(resolveRoutine(connection, grant));
            }
            else {
                result.add(grant);
            }
        }
        return result;
    }

    private Set<Grant> expandDefaultPrivileges(
            Connection connection,
            String database,
            Set<DefaultPrivilegeGrant> defaults
    ) throws SQLException {
        Set<Grant> result = new HashSet<>();
        for (DefaultPrivilegeGrant defaultGrant : defaults) {
            DefaultPrivilegeScope scope = defaultGrant.scope();
            if (!database.equals(scope.database())) {
                continue;
            }
            switch (scope.type()) {
                case TABLES -> {
                    for (OwnedObject object : listOwnedObjects(
                            connection, LIST_TABLES, scope.schema())) {
                        if (scope.creator().equals(object.owner())) {
                            result.add(new Grant(
                                    new GrantTarget(
                                            database, scope.schema(),
                                            object.name(), null
                                    ),
                                    defaultGrant.role(),
                                    defaultGrant.privilege()
                            ));
                        }
                    }
                }
                case SEQUENCES -> {
                    for (OwnedObject object : listOwnedObjects(
                            connection, LIST_SEQUENCES, scope.schema())) {
                        if (scope.creator().equals(object.owner())) {
                            result.add(new Grant(
                                    new GrantTarget(
                                            database, scope.schema(), null,
                                            null, object.name()
                                    ),
                                    defaultGrant.role(),
                                    defaultGrant.privilege()
                            ));
                        }
                    }
                }
                case ROUTINES -> {
                    for (RoutineObject object
                            : listOwnedRoutines(connection, scope.schema())) {
                        if (scope.creator().equals(object.owner())) {
                            RoutineSignature signature =
                                    RoutineSignature.parse(
                                            quoteIdentifier(object.name())
                                                    + "(" + object.arguments()
                                                    + ")"
                                    );
                            boolean procedure = "p".equals(object.kind());
                            result.add(new Grant(
                                    new GrantTarget(
                                            database,
                                            scope.schema(),
                                            null,
                                            null,
                                            null,
                                            procedure ? null : signature,
                                            procedure ? signature : null
                                    ),
                                    defaultGrant.role(),
                                    defaultGrant.privilege()
                            ));
                        }
                    }
                }
            }
        }
        return result;
    }

    private List<OwnedObject> listOwnedObjects(
            Connection connection,
            String sql,
            String schema
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            try (ResultSet rows = statement.executeQuery()) {
                List<OwnedObject> result = new ArrayList<>();
                while (rows.next()) {
                    result.add(new OwnedObject(
                            rows.getString(1),
                            rows.getString(2)
                    ));
                }
                return result;
            }
        }
    }

    private List<RoutineObject> listOwnedRoutines(
            Connection connection,
            String schema
    ) throws SQLException {
        try (PreparedStatement statement =
                     connection.prepareStatement(LIST_ROUTINES)) {
            statement.setString(1, schema);
            try (ResultSet rows = statement.executeQuery()) {
                List<RoutineObject> result = new ArrayList<>();
                while (rows.next()) {
                    result.add(new RoutineObject(
                            rows.getString(1),
                            rows.getString(2),
                            rows.getString(3),
                            rows.getString(4)
                    ));
                }
                return result;
            }
        }
    }

    private record OwnedObject(String name, String owner) {
    }

    private record RoutineObject(
            String name,
            String arguments,
            String kind,
            String owner
    ) {
    }

    private Grant resolveRoutine(Connection connection, Grant grant)
            throws SQLException {
        boolean procedure = grant.target().level() == GrantLevel.PROCEDURE;
        RoutineSignature signature = procedure
                ? grant.target().procedure()
                : grant.target().function();
        String identity = quoteIdentifier(grant.target().schema()) + "."
                + quoteIdentifier(signature.name()) + "("
                + signature.arguments() + ")";
        long oid;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT pg_catalog.to_regprocedure(?)::oid"
        )) {
            statement.setString(1, identity);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next() || rows.getObject(1) == null) {
                    throw new SQLException(
                            "PostgreSQL routine does not exist: "
                                    + grant.target().schema() + "."
                                    + signature.display()
                    );
                }
                oid = rows.getLong(1);
            }
        }

        String kindPredicate = procedure
                ? "p.prokind = 'p'"
                : "p.prokind IN ('f', 'a', 'w')";
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT p.proname,
                       pg_catalog.oidvectortypes(p.proargtypes)
                FROM pg_catalog.pg_proc AS p
                WHERE p.oid = ? AND %s
                """.formatted(kindPredicate))) {
            statement.setLong(1, oid);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException(
                            "Target is not a PostgreSQL "
                                    + (procedure ? "procedure: " : "function: ")
                                    + grant.target().schema() + "."
                                    + signature.display()
                    );
                }
                RoutineSignature canonical = RoutineSignature.parse(
                        quoteIdentifier(rows.getString(1))
                                + "(" + rows.getString(2) + ")"
                );
                return new Grant(
                        new GrantTarget(
                                grant.target().database(),
                                grant.target().schema(),
                                null,
                                null,
                                null,
                                procedure ? null : canonical,
                                procedure ? canonical : null
                        ),
                        grant.role(),
                        grant.privilege()
                );
            }
        }
    }

    private void execute(Connection connection, String operation, Grant grant)
            throws SQLException {
        try (Statement statement = connection.createStatement()) {
            String sql = statement(operation, grant);
            log.debug("database={} action={} result=started grant={} sql={}", grant.database(), operation, grant, sql);
            statement.execute(sql);
            log.debug("database={} action={} result=executed grant={}", grant.database(), operation, grant);
        }
    }

    static String statement(String operation, Grant grant) {
        GrantTarget target = grant.target();
        String privilege = grant.privilege().name();
        String relation = target.level() == GrantLevel.TABLE
                || target.level() == GrantLevel.COLUMN
                ? quoteIdentifier(target.schema()) + "."
                + quoteIdentifier(target.table())
                : null;
        String subject = switch (target.level()) {
            case DATABASE -> privilege + " ON DATABASE "
                    + quoteIdentifier(target.database());
            case SCHEMA -> privilege + " ON SCHEMA "
                    + quoteIdentifier(target.schema());
            case TABLE -> privilege + " ON TABLE " + relation;
            case COLUMN -> privilege + " (" + quoteIdentifier(target.column())
                    + ") ON TABLE " + relation;
            case SEQUENCE -> privilege + " ON SEQUENCE "
                    + quoteIdentifier(target.schema()) + "."
                    + quoteIdentifier(target.sequence());
            case FUNCTION -> privilege + " ON FUNCTION "
                    + quoteIdentifier(target.schema()) + "."
                    + quoteIdentifier(target.function().name()) + "("
                    + target.function().arguments() + ")";
            case FOREIGN_DATA_WRAPPER -> privilege + " ON FOREIGN DATA WRAPPER " + quoteIdentifier(target.foreignDataWrapper());
            case FOREIGN_SERVER -> privilege + " ON FOREIGN SERVER " + quoteIdentifier(target.foreignServer());
            case PROCEDURE -> privilege + " ON PROCEDURE "
                    + quoteIdentifier(target.schema()) + "."
                    + quoteIdentifier(target.procedure().name()) + "("
                    + target.procedure().arguments() + ")";
        };
        return operation + " " + subject
                + ("GRANT".equals(operation) ? " TO " : " FROM ")
                + grantee(grant.role());
    }

    private static String revokeStatement(
            Grant grant,
            boolean grantOptionOnly
    ) {
        String revoke = statement("REVOKE", grant);
        return grantOptionOnly
                ? revoke.replaceFirst("^REVOKE ", "REVOKE GRANT OPTION FOR ")
                : revoke;
    }

    private static String grantee(String role) {
        return "PUBLIC".equals(role) ? "PUBLIC" : quoteIdentifier(role);
    }

    static String quoteIdentifier(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    static String quoteLiteral(String value) throws SQLException { return quotePassword(value); }

    private static void rollback(Connection connection, Throwable failure) {
        try {
            connection.rollback();
        }
        catch (SQLException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }
}
