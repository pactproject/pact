package io.github.pactproject.postgresql.client;

import io.github.pactproject.postgresql.compile.PostgreSqlPolicy.Rule;
import io.github.pactproject.postgresql.compile.PostgreSqlPolicy.Selector;
import io.github.pactproject.postgresql.model.*;

import java.sql.*;
import java.util.*;

import static io.github.pactproject.postgresql.client.JdbcPostgreSqlClient.quoteIdentifier;

final class JdbcPolicyCatalog {
    private static final String SCHEMAS = "n.nspname NOT LIKE 'pg!_%' ESCAPE '!' AND n.nspname <> 'information_schema'";
    private static final String TABLES = "c.relkind IN ('r','p','v','m','f')";
    private static final String RELATIONS = "FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace ";
    private static final String ROUTINES = "FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid=p.pronamespace ";

    private final Connection connection;
    private final String database;
    private final Map<GrantTarget, ObjectRow> catalog = new HashMap<>();
    private final Map<LeafKey, List<GrantTarget>> candidates = new HashMap<>();
    // A null name selects the whole level for patterns. Keep all schema and overload
    // variants until matchesPath checks their parents and canonical routine OIDs.
    private record LeafKey(GrantLevel level, String name) {
        static LeafKey of(Rule rule) {
            var level = rule.leaf();
            return new LeafKey(level, level == GrantLevel.DATABASE ? null : rule.selectors().get(level).name().exact());
        }
    }
    private final Map<RoutineLookup, Long> routineLookup = new HashMap<>();
    private final Map<Long, Long> ownedSequences = new HashMap<>();
    private final List<Rule> rules;

    JdbcPolicyCatalog(Connection connection, String database, List<Rule> rules) throws SQLException {
        this(connection, database, rules, false);
    }

    static NativeDefaults schemaDefaults(Connection connection, String database, List<Rule> rules, int version)
            throws SQLException {
        if (rules.stream().noneMatch(r -> r.defaults() != null)) return new NativeDefaults(Set.of(), Set.of());
        // Used only when no ownership transitions need projection.
        return new JdbcPolicyCatalog(connection, database, rules, true).defaults(Map.of(), version);
    }

    private JdbcPolicyCatalog(Connection connection, String database, List<Rule> rules, boolean schemasOnly)
            throws SQLException {
        this.connection = connection;
        this.database = database;
        this.rules = rules;
        for (Rule rule : rules) {
            candidates.computeIfAbsent(LeafKey.of(rule), ignored -> new ArrayList<>());
        }
        read(database, GrantLevel.DATABASE, """
                SELECT d.oid, NULL, NULL, d.datname, pg_catalog.pg_get_userbyid(d.datdba), NULL, NULL
                FROM pg_catalog.pg_database d WHERE d.datname = pg_catalog.current_database() AND NOT d.datistemplate
                """);
        if (!catalog.containsKey(new GrantTarget(database, null, null, null))) {
            throw new SQLException("PostgreSQL connection did not reach scope database " + database);
        }
        read(database, GrantLevel.SCHEMA, "SELECT n.oid, NULL, NULL, n.nspname, pg_catalog.pg_get_userbyid(n.nspowner), NULL, NULL "
                + "FROM pg_catalog.pg_namespace n WHERE " + SCHEMAS);
        if (schemasOnly) return;
        read(database, GrantLevel.TABLE, "SELECT c.oid, n.nspname, NULL, c.relname, pg_catalog.pg_get_userbyid(c.relowner), c.relkind, NULL "
                + RELATIONS + "WHERE " + TABLES + " AND " + SCHEMAS);
        read(database, GrantLevel.COLUMN, "SELECT c.oid, n.nspname, c.relname, a.attname, pg_catalog.pg_get_userbyid(c.relowner), c.relkind, a.attnum "
                + RELATIONS + "JOIN pg_catalog.pg_attribute a ON a.attrelid=c.oid WHERE a.attnum > 0 AND NOT a.attisdropped AND "
                + TABLES + " AND " + SCHEMAS);
        read(database, GrantLevel.SEQUENCE, "SELECT c.oid, n.nspname, NULL, c.relname, pg_catalog.pg_get_userbyid(c.relowner), c.relkind, NULL "
                + RELATIONS + "WHERE c.relkind='S' AND " + SCHEMAS);
        String routineColumns = "SELECT p.oid, n.nspname, pg_catalog.oidvectortypes(p.proargtypes), p.proname, pg_catalog.pg_get_userbyid(p.proowner), p.prokind, NULL ";
        read(database, GrantLevel.FUNCTION, routineColumns + ROUTINES + "WHERE p.prokind IN ('a','f','w') AND " + SCHEMAS);
        read(database, GrantLevel.PROCEDURE, routineColumns + ROUTINES + "WHERE p.prokind='p' AND " + SCHEMAS);
        read(database, GrantLevel.FOREIGN_DATA_WRAPPER, """
                SELECT oid, NULL, NULL, fdwname, pg_catalog.pg_get_userbyid(fdwowner), NULL, NULL
                FROM pg_catalog.pg_foreign_data_wrapper
                """);
        read(database, GrantLevel.FOREIGN_SERVER, """
                SELECT oid, NULL, NULL, srvname, pg_catalog.pg_get_userbyid(srvowner), NULL, NULL
                FROM pg_catalog.pg_foreign_server
                """);
        if (rules.stream().anyMatch(rule -> !rule.ownership().isEmpty())) readDependencies();
    }

    static GrantTarget target(String database, GrantLevel level, String schema, String parentOrArgs, String name) {
        return switch (level) {
            case DATABASE -> new GrantTarget(name, null, null, null);
            case SCHEMA -> new GrantTarget(database, name, null, null);
            case TABLE -> new GrantTarget(database, schema, name, null);
            case COLUMN -> new GrantTarget(database, schema, parentOrArgs, name);
            case SEQUENCE -> new GrantTarget(database, schema, null, null, name);
            case FUNCTION -> new GrantTarget(database, schema, null, null, null,
                    new RoutineSignature(name, parentOrArgs));
            case PROCEDURE -> new GrantTarget(database, schema, null, null, null, null,
                    new RoutineSignature(name, parentOrArgs));
            case FOREIGN_DATA_WRAPPER -> new GrantTarget(database, null, null, null, null, null, null, name, null);
            case FOREIGN_SERVER -> new GrantTarget(database, null, null, null, null, null, null, null, name);
        };
    }

    private void read(String database, GrantLevel level, String sql) throws SQLException {
        var all = candidates.get(new LeafKey(level, null));
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                long oid = oid(rows, 1);
                String schema = rows.getString(2);
                String parentOrArgs = rows.getString(3);
                String name = required(rows, 4);
                String owner = required(rows, 5);
                String kind = rows.getString(6);
                int subId = rows.getInt(7);
                GrantTarget target = target(database, level, schema, parentOrArgs, name);
                if (target.level() != level || catalog.putIfAbsent(target, new ObjectRow(oid, subId, owner, kind)) != null) {
                    throw new SQLException("Invalid or duplicate PostgreSQL catalog target: " + target);
                }
                if (all != null) all.add(target);
                var exact = candidates.get(new LeafKey(level, name));
                if (exact != null) exact.add(target);
            }
        }
    }

    private void readDependencies() throws SQLException {
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("""
                SELECT s.oid, d.refobjid FROM pg_catalog.pg_depend d
                JOIN pg_catalog.pg_class s ON s.oid=d.objid AND s.relkind='S'
                WHERE d.classid='pg_catalog.pg_class'::pg_catalog.regclass
                  AND d.refclassid='pg_catalog.pg_class'::pg_catalog.regclass
                  AND d.objsubid=0 AND d.refobjsubid>0 AND d.deptype IN ('a','i')
                """)) {
            while (rows.next()) {
                if (ownedSequences.putIfAbsent(oid(rows, 1), oid(rows, 2)) != null) {
                    throw new SQLException("Duplicate PostgreSQL owned sequence in dependency catalog");
                }
            }
        }
    }

    record OwnerPolicy(Set<Ownership> assignments, Map<GrantTarget, String> changes, NativeDefaults defaults) {}

    OwnerPolicy ownerPolicy(int serverVersion) throws SQLException {
        Map<GrantTarget, String> declared = owners(Map.of());
        Map<GrantTarget, String> projected = projectOwners(declared);
        if (!declared.equals(owners(projected))) {
            throw new SQLException("PostgreSQL owner-filtered ownership does not stabilize after projected assignment");
        }
        var defaults = defaults(projected, serverVersion);
        Set<Ownership> ownerships = new HashSet<>();
        declared.forEach((target, role) -> ownerships.add(new Ownership(target, role)));
        projected.entrySet().removeIf(entry -> entry.getValue().equals(catalog.get(entry.getKey()).owner()));
        return new OwnerPolicy(Set.copyOf(ownerships), Map.copyOf(projected), defaults);
    }

    Materialized materialize(int serverVersion) throws SQLException {
        var policy = ownerPolicy(serverVersion);
        var grants = grants(policy.changes(), serverVersion, policy.defaults());
        return new Materialized(Set.copyOf(grants), policy.assignments(), policy.defaults());
    }

    Map<GrantTarget, ObjectRow> objects() {
        return Map.copyOf(catalog);
    }

    Map<GrantTarget, String> projectOwners(Set<Ownership> ownerships) throws SQLException {
        Map<GrantTarget, String> declared = new HashMap<>();
        ownerships.forEach(ownership -> declared.put(ownership.target(), ownership.role()));
        return projectOwners(declared);
    }

    boolean followsTableOwner(GrantTarget target) {
        return target.level() == GrantLevel.SEQUENCE && ownedSequences.containsKey(catalog.get(target).oid());
    }

    private Map<GrantTarget, String> owners(Map<GrantTarget, String> projected) throws SQLException {
        Map<GrantTarget, String> result = new HashMap<>();
        for (Rule rule : rules) {
            if (rule.ownership().isEmpty()) continue;
            for (GrantTarget leaf : matchingLeaves(rule, projected)) {
                for (GrantLevel level : rule.ownership()) {
                    GrantTarget target = leaf.pathTo(level);
                    if ("a".equals(catalog.get(target).kind())) {
                        throw new SQLException("PostgreSQL aggregate ownership is unsupported: " + target);
                    }
                    String existing = result.putIfAbsent(target, rule.principal());
                    if (existing != null && !existing.equals(rule.principal())) {
                        throw new SQLException("Conflicting PostgreSQL owners for canonical object " + target);
                    }
                }
            }
        }
        return result;
    }

    private Map<GrantTarget, String> projectOwners(Map<GrantTarget, String> declared) throws SQLException {
        Map<GrantTarget, String> projected = new HashMap<>(declared);
        Map<Long, GrantTarget> tables = new HashMap<>();
        catalog.forEach((target, row) -> {
            if (target.level() == GrantLevel.TABLE) tables.put(row.oid(), target);
        });
        for (var entry : catalog.entrySet()) {
            GrantTarget target = entry.getKey();
            if (target.level() == GrantLevel.COLUMN) {
                String role = declared.get(target.pathTo(GrantLevel.TABLE));
                if (role != null) projected.put(target, role);
            } else if (target.level() == GrantLevel.SEQUENCE) {
                Long relation = ownedSequences.get(entry.getValue().oid());
                if (relation == null) continue;
                GrantTarget table = tables.get(relation);
                if (table == null) throw new SQLException("PostgreSQL owned sequence refers to a table outside the managed catalog");
                String tableOwner = declared.getOrDefault(table, catalog.get(table).owner());
                String sequenceOwner = declared.get(target);
                if (sequenceOwner != null && !sequenceOwner.equals(tableOwner)) {
                    throw new SQLException("Owned PostgreSQL sequence must keep the owner of its table: " + target);
                }
                projected.put(target, tableOwner);
            }
        }
        return projected;
    }

    private NativeDefaults defaults(Map<GrantTarget, String> projected, int version) throws SQLException {
        Set<DefaultPrivilegeScope> scopes = new HashSet<>();
        Set<DefaultPrivilegeGrant> grants = new HashSet<>();
        for (Rule rule : rules) {
            if (rule.defaults() == null) continue;
            String schema = rule.selectors().get(GrantLevel.SCHEMA).name().exact();
            var target = new GrantTarget(database, schema, null, null);
            if (!catalog.containsKey(target)) throw new SQLException("Missing default privilege schema");
            String creator = rule.defaults().creator();
            if (creator == null) {
                creator = projected.getOrDefault(target, catalog.get(target).owner());
                if ("pg_database_owner".equals(creator)) {
                    var db = target.pathTo(GrantLevel.DATABASE);
                    creator = projected.getOrDefault(db, catalog.get(db).owner());
                }
            }
            for (var entry : rule.defaults().permissions().entrySet()) {
                var scope = new DefaultPrivilegeScope(database, schema, creator, entry.getKey());
                scopes.add(scope);
                for (var privilege : entry.getValue()) {
                    validatePrivilege(target, privilege, version);
                    grants.add(new DefaultPrivilegeGrant(scope, rule.principal(), privilege));
                }
            }
        }
        return new NativeDefaults(Set.copyOf(scopes), Set.copyOf(grants));
    }

    private Set<Grant> grants(Map<GrantTarget, String> projected, int serverVersion, NativeDefaults defaults) throws SQLException {
        Set<Grant> grants = new HashSet<>();
        Set<Grant> denied = new HashSet<>();
        Set<DefaultPrivilegeOverride> overrides = new HashSet<>();
        for (Rule rule : rules) {
            for (GrantTarget leaf : matchingLeaves(rule, projected)) {
                collectGrants(rule.permissions(), leaf, rule.principal(), serverVersion, grants);
                collectGrants(rule.denyPermissions(), leaf, rule.principal(), serverVersion, denied);
                if (!defaults.grants().isEmpty() && rule.exact()) {
                    for (var level : rule.permissions().keySet()) {
                        if (isDefaultLevel(level)) {
                            overrides.add(new DefaultPrivilegeOverride(leaf.pathTo(level), rule.principal(),
                                    DefaultPrivilegeType.forLevel(level)));
                        }
                    }
                }
            }
        }
        if (!defaults.grants().isEmpty()) {
            Map<DefaultPrivilegeScope, List<DefaultPrivilegeGrant>> byScope = new HashMap<>();
            for (var grant : defaults.grants()) {
                byScope.computeIfAbsent(grant.scope(), ignored -> new ArrayList<>()).add(grant);
            }
            for (var target : catalog.keySet()) {
                if (!isDefaultLevel(target.level())) continue;
                var type = DefaultPrivilegeType.forLevel(target.level());
                String owner = projected.getOrDefault(target, catalog.get(target).owner());
                var scope = new DefaultPrivilegeScope(database, target.schema(), owner, type);
                for (var grant : byScope.getOrDefault(scope, List.of())) {
                    if (!overrides.contains(new DefaultPrivilegeOverride(target, grant.role(), type))) {
                        grants.add(new Grant(target, grant.role(), grant.privilege()));
                    }
                }
            }
        }
        grants.removeAll(denied);
        return grants;
    }

    private static boolean isDefaultLevel(GrantLevel level) {
        return switch (level) {
            case TABLE, SEQUENCE, FUNCTION, PROCEDURE -> true;
            default -> false;
        };
    }

    private void collectGrants(Map<GrantLevel, Set<Privilege>> permissions, GrantTarget leaf, String principal,
            int serverVersion, Set<Grant> grants) throws SQLException {
        for (var entry : permissions.entrySet()) {
            GrantLevel level = entry.getKey();
            GrantTarget target = leaf.pathTo(level);
            for (Privilege privilege : entry.getValue()) {
                validatePrivilege(target, privilege, serverVersion);
                grants.add(new Grant(target, principal, privilege));
            }
        }
    }

    private void validatePrivilege(GrantTarget target, Privilege privilege, int serverVersion) throws SQLException {
        if (privilege == Privilege.MAINTAIN && serverVersion < 170000) {
            throw new SQLException("PostgreSQL MAINTAIN requires PostgreSQL 17 or later");
        }
        // PostgreSQL accepts relation ACL entries uniformly across views and tables;
        // the relation's SQL capabilities remain separate from its direct ACL.
        if (!catalog.containsKey(target)) throw new SQLException("PostgreSQL catalog is missing the selected object's parent");
    }

    private List<GrantTarget> matchingLeaves(Rule rule, Map<GrantTarget, String> projected) throws SQLException {
        List<GrantTarget> result = new ArrayList<>();
        for (GrantTarget target : candidates.get(LeafKey.of(rule))) {
            ObjectRow row = catalog.get(target);
            if (matchesPath(rule, target, row)
                    && (rule.owner() == null || rule.owner().equals(projected.getOrDefault(target, row.owner())))) {
                result.add(target);
            }
        }
        return result;
    }

    private boolean matchesPath(Rule rule, GrantTarget target, ObjectRow row) throws SQLException {
        for (var entry : rule.selectors().entrySet()) {
            GrantLevel level = entry.getKey();
            Selector selector = entry.getValue();
            String name = switch (level) {
                case SCHEMA -> target.schema();
                case TABLE -> target.table();
                case COLUMN -> target.column();
                case SEQUENCE -> target.sequence();
                case FUNCTION -> target.function().name();
                case PROCEDURE -> target.procedure().name();
                case FOREIGN_DATA_WRAPPER -> target.foreignDataWrapper();
                case FOREIGN_SERVER -> target.foreignServer();
                case DATABASE -> target.database();
            };
            if (!selector.name().matches(name)) return false;
            if (selector.arguments() != null
                    && row.oid() != exactRoutineOid(target.schema(), selector.name().exact(), selector.arguments())) return false;
        }
        return true;
    }

    private long exactRoutineOid(String schema, String name, String arguments) throws SQLException {
        RoutineLookup lookup = new RoutineLookup(schema, name, arguments);
        Long cached = routineLookup.get(lookup);
        if (cached != null) return cached;
        try (var query = connection.prepareStatement("SELECT pg_catalog.to_regprocedure(?)::oid")) {
            query.setString(1, quoteIdentifier(schema) + "." + quoteIdentifier(name) + "(" + arguments + ")");
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Malformed PostgreSQL routine lookup");
                long oid = rows.getLong(1);
                if (rows.next()) throw new SQLException("Ambiguous PostgreSQL routine lookup");
                routineLookup.put(lookup, oid);
                return oid;
            }
        }
    }

    static long oid(ResultSet row, int column) throws SQLException {
        long oid = row.getLong(column);
        if (row.wasNull() || oid <= 0) throw new SQLException("Malformed PostgreSQL catalog OID");
        return oid;
    }

    static String required(ResultSet row, int column) throws SQLException {
        String value = row.getString(column);
        if (value == null || value.isEmpty()) throw new SQLException("Malformed PostgreSQL catalog name");
        return value;
    }

    record ObjectRow(long oid, int subId, String owner, String kind) { }
    private record RoutineLookup(String schema, String name, String arguments) { }
    record NativeDefaults(Set<DefaultPrivilegeScope> scopes, Set<DefaultPrivilegeGrant> grants) {}
    record Materialized(Set<Grant> grants, Set<Ownership> ownerships, NativeDefaults defaults) { }
}
