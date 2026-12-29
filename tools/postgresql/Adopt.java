package io.github.pactproject.postgresql.client;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.github.pactproject.kubernetes.compile.DataAccessCompiler;
import io.github.pactproject.postgresql.compile.PostgreSqlPolicy;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.*;
import java.util.*;

import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** Offline adoption aid. No controller, state store, Kubernetes connection or write client. */
public final class Adopt {
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String database, backend, namespace, name;
    private final Path directory;

    private Adopt(String[] args) {
        database = args[0];
        backend = args[1];
        namespace = args[2];
        name = args[3];
        directory = Path.of(args[4]);
    }

    public static void main(String[] args) {
        if (args.length != 5 || Arrays.stream(args).anyMatch(String::isBlank)
                || args[1].equals("access") || args[1].equals("<<")) {
            System.err.println("Usage: Adopt DATABASE BACKEND NAMESPACE NAME NEW_DIRECTORY");
            System.exit(2);
        }
        try {
            var tool = new Adopt(args);
            var props = new Properties();
            props.setProperty("user", required("PACT_PG_USER"));
            props.setProperty("password", required("PACT_PG_PASSWORD"));
            String url = required("PACT_PG_URL");
            if (!url.startsWith("jdbc:postgresql://")) throw new Blocked("Expected a PostgreSQL JDBC URL");
            try (var connection = DriverManager.getConnection(url, props)) {
                tool.run(connection);
            }
        } catch (Blocked e) {
            System.err.println(e.getMessage());
            System.exit(1);
        } catch (Exception e) {
            // Do not leak credentials, JDBC messages, SQL or catalog values.
            System.err.println("Export failed: " + e.getClass().getSimpleName()
                    + (e instanceof SQLException sql ? " SQLSTATE " + sql.getSQLState() : "")
                    + ". Check connection, output path and supported object names. Discard partial output.");
            System.exit(1);
        }
    }

    private static String required(String key) throws Blocked {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new Blocked("Missing " + key);
        return value;
    }

    private void run(Connection connection) throws Exception {
        connection.setReadOnly(true);
        connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        connection.setAutoCommit(false);
        int version;
        try (var statement = connection.createStatement()) {
            statement.execute(JdbcPostgreSqlClient.POLICY_SEARCH_PATH);
            try (var rows = statement.executeQuery("""
                    SELECT current_database(), current_setting('server_version_num')::int,
                           current_setting('transaction_read_only')::boolean,
                           EXISTS (SELECT FROM pg_roles WHERE rolname='PUBLIC')
                    """)) {
                rows.next();
                version = rows.getInt(2);
                if (!database.equals(rows.getString(1)) || version < 160000 || !rows.getBoolean(3))
                    throw new Blocked("Expected the requested PostgreSQL 16+ database in read-only mode");
                if (rows.getBoolean(4)) throw new Blocked("A role named PUBLIC is ambiguous");
            }
        }
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } else {
            Files.createDirectory(directory);
        }
        var objects = new JdbcPolicyCatalog(connection, database, List.of()).objects();
        var acl = JdbcPostgreSqlClient.loadAclGrants(connection, database);
        var defaults = new DefaultPolicies(connection, database, objects);
        var inventory = objects.entrySet().stream()
                .map(e -> Map.of("target", e.getKey(), "object", e.getValue())).toList();
        try (var stream = Files.newOutputStream(directory.resolve("snapshot.json"), CREATE_NEW)) {
            JSON.writeValue(stream, Map.of("database", database, "objects", inventory, "acl", acl,
                    "nativeDefaults", defaults.catalog()));
        }
        var options = acl.stream().filter(a -> !a.granteeIsOwner() && a.grantable()).count();
        if (options != 0) throw new Blocked("Snapshot only. Non-owner WITH GRANT OPTION entries: " + options);
        var declarations = new Declarations(objects.keySet(), acl);
        var exact = declarations.resources(backend, database, false);
        if (exact.isEmpty() && defaults.scopes().isEmpty()) throw new Blocked("Snapshot only. No adoptable grants");
        var hints = defaults.suggestions(acl);
        System.out.printf("Native ACL rows: %d, adopted categories in defaults.yaml: %d, skipped grant-option categories: %d, suggestions: %d%n",
                defaults.catalog().size(), defaults.scopes().size(), defaults.blocked().size(), hints.size());
        var drafts = new LinkedHashMap<String, byte[]>();
        if (!exact.isEmpty()) {
            drafts.put("exact.yaml", verify(connection, exact, "exact", version, null));
            drafts.put("patterns.yaml", verify(connection, declarations.resources(backend, database, true),
                    "patterns", version, null));
        }
        if (!defaults.scopes().isEmpty()) {
            var nativeOnly = defaults.new Plan(List.of());
            drafts.put("defaults.yaml", verify(connection, declarations.withDefaults(backend, database, nativeOnly, false).resources(),
                    "defaults", version, nativeOnly));
        }
        var proposed = defaults.new Plan(hints);
        var recommended = declarations.withDefaults(backend, database, proposed, true);
        drafts.put("recommended.yaml", verify(connection, recommended.resources(), "recommended", version, proposed));
        connection.rollback();
        var changes = Map.of("newDefaultPrivileges", hints, "sql", proposed.additions(),
                "wildcardsOnReconciliation", recommended.masks());
        Files.write(directory.resolve("review.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(
                Map.of("skippedGrantOptions", defaults.blocked(), "recommended", changes)), CREATE_NEW);
        for (var draft : drafts.entrySet()) Files.write(directory.resolve(draft.getKey()), draft.getValue(), CREATE_NEW);
        System.out.printf("No direct ACL changes. recommended.yaml: %d new default grants, %d wildcard rules. "
                + "Read review.json before choosing one draft.%n", proposed.additions().size(), recommended.masks().size());
    }

    private byte[] verify(Connection connection, List<Map<String, Object>> resources, String variant,
                          int version, DefaultPolicies.Plan defaults) throws Exception {
        var document = new LinkedHashMap<String, Object>();
        document.put("apiVersion", "dad.consultant.ru/v1");
        document.put("kind", "DataAccess");
        document.put("metadata", Map.of("namespace", namespace, "name", name));
        document.put("spec", Map.of("resources", resources));
        byte[] bytes = YAML.writeValueAsBytes(document);
        Map<String, Object> parsed = YAML.readValue(bytes, new TypeReference<>() {});
        if (!document.equals(parsed)) throw new Blocked("YAML round trip changed the declaration");
        var state = new DataAccessCompiler().compileUnits(Map.of("resources", resources), Set.of(backend), Set.of(backend));
        var databases = PostgreSqlPolicy.compileUnits(state, backend).databases();
        if (!databases.keySet().equals(Set.of(database))) throw new Blocked("Database scope mismatch");
        var rules = databases.get(database);
        var nativeAcl = JdbcPolicyCatalog.schemaDefaults(connection, database, rules, version);
        if (defaults != null) defaults.verify(nativeAcl);
        var diff = new JdbcAclDiff(rules, nativeAcl);
        var delta = diff.compare(connection, database, List.of());
        if (!delta.empty() || delta.uncertain()) {
            throw new Blocked("Snapshot only. " + variant + " grants=" + delta.grants().size()
                    + " revokes=" + delta.revokes().size() + " uncertain=" + delta.uncertain());
        }
        System.out.printf("%s: %d resources, %d expanded accesses, %d bytes%n",
                variant, resources.size(), state.accesses().size(), bytes.length);
        return bytes;
    }

    private static final class Blocked extends Exception {
        Blocked(String message) { super(message); }
    }
}
