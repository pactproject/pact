package io.github.pactproject.postgresql.compile;

import io.github.pactproject.api.Access;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.Resource;
import io.github.pactproject.api.value.Value;
import io.github.pactproject.postgresql.model.GrantLevel;
import io.github.pactproject.postgresql.model.Privilege;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostgreSqlPolicyTest {
    @Test
    void compilesExplicitOwnershipLevelsIndependentlyOfPermissions() {
        var access = new Access("owner", new Resource("postgres", Map.of(
                "database", "app", "schema", "sales", "table", "orders", "sequence", "free_seq")),
                Map.of("ownership", Value.set(Set.of(Value.string("schema"), Value.string("table"),
                        Value.string("sequence")))));
        var rules = PostgreSqlPolicy.compileUnits(state(access), "postgres").databases().get("app");
        assertEquals(2, rules.size());
        for (var rule : rules) {
            assertEquals(Set.of(GrantLevel.SCHEMA, rule.leaf()), rule.ownership());
            assertTrue(rule.permissions().isEmpty());
        }
    }

    @Test
    void wildcardSiblingKeepsExactEmptyTableOverride() {
        var access = access("reader", Map.of("database", "app", "schema", "sales",
                "table", "orders", "sequence", "*"), Map.of("table", Set.of(), "sequence", Set.of("USAGE")));
        var rules = PostgreSqlPolicy.compileUnits(state(access), "postgres").databases().get("app");
        assertEquals(2, rules.size());
        for (var rule : rules) {
            assertEquals(rule.leaf() == GrantLevel.TABLE, rule.exact());
            assertEquals(Set.of(GrantLevel.SCHEMA, rule.leaf()), rule.selectors().keySet());
            assertEquals(Set.of(rule.leaf()), rule.permissions().keySet());
        }
    }

    @Test
    void privilegesAreNormalizedAndRoutinesRetainSignatures() {
        var access = access("reader", Map.of("database", "app", "schema", "sales",
                "function", "run(integer)", "procedure", "run()"),
                Map.of("function", Set.of("execute"), "procedure", Set.of("EXECUTE")));
        var rules = PostgreSqlPolicy.compileUnits(state(access), "postgres").databases().get("app");
        assertEquals(Set.of(GrantLevel.FUNCTION, GrantLevel.PROCEDURE),
                rules.stream().map(PostgreSqlPolicy.Rule::leaf).collect(Collectors.toSet()));
        for (var rule : rules) {
            assertEquals(Map.of(rule.leaf(), Set.of(Privilege.EXECUTE)), rule.permissions());
            assertTrue(rule.exact());
            if (rule.leaf() == GrantLevel.FUNCTION) {
                assertTrue(rule.selectors().get(rule.leaf()).arguments().contains("integer"));
            }
        }
    }

    @Test
    void foreignServerAndWrapperAreDistinctAndNeverCreateMappings() {
        for (String key : List.of("foreignServer", "foreignDataWrapper")) {
            var target = Map.of("database", "app", key, "link");
            var usage = access("reader", target, Map.of(key, Set.of("USAGE")));
            var rule = PostgreSqlPolicy.compileUnits(state(usage), "postgres").databases().get("app").getFirst();
            assertEquals(key, rule.leaf().key());
            assertEquals(Set.of(Privilege.USAGE), rule.permissions().get(rule.leaf()));
            assertInvalid(access("reader", target, Map.of(key, Set.of("CREATE"))));
            assertInvalid(new Access("reader", usage.resource(), Map.of("userMapping", Value.string("external"))));
        }
    }

    @Test
    void rejectsPrivilegesOnTheWrongLevel() {
        assertInvalid(access(
                "alice",
                Map.of("database", "analytics"),
                Map.of("database", Set.of("SELECT"))
        ));
        assertInvalid(access(
                "alice",
                Map.of("database", "a", "schema", "s", "table", "t"),
                Map.of("table", Set.of("USAGE"))
        ));
        assertInvalid(access(
                "alice",
                Map.of("database", "a", "schema", "s", "table", "t", "column", "c"),
                Map.of("column", Set.of("DELETE"))
        ));
    }

    @Test
    void rejectsPermissionLevelsDeeperThanTarget() {
        assertInvalid(access(
                "alice",
                Map.of("database", "analytics"),
                Map.of("table", Set.of("SELECT"))
        ));
        assertInvalid(access(
                "alice",
                Map.of("database", "analytics"),
                Map.of("unknown", Set.of("SELECT"))
        ));
    }

    @Test
    void rejectsMalformedTargets() {
        Map<String, Set<String>> none = Map.of();
        assertInvalid(access("alice", Map.of("schema", "s"), none));
        assertInvalid(access(
                "alice", Map.of("database", "a", "table", "t"), none));
        assertInvalid(access(
                "alice", Map.of("database", "a", "schema", "s", "column", "c"), none));
        assertInvalid(access(
                "alice", Map.of("database", "a", "sequence", "seq"), none));
        assertInvalid(access(
                "alice",
                Map.of("database", "a", "schema", "s", "function", "add"),
                none
        ));
        assertInvalid(access(
                "alice", Map.of("database", "a", "bucket", "b"), none));
    }

    @Test
    void usesExactDatabaseNamesAndAcceptsSchemaAndTablePatterns() {
        var access = access("alice", Map.of("database", "*", "schema", "app_*", "table", "orders_?"),
                Map.of("table", Set.of("SELECT")));
        var policy = PostgreSqlPolicy.compileUnits(new PactState(Set.of(access)), access.resource().backendId());
        assertEquals(Set.of("*"), policy.databases().keySet());
        var rule = policy.databases().get("*").getFirst();
        assertTrue(rule.selectors().get(io.github.pactproject.postgresql.model.GrantLevel.SCHEMA)
                .name().matches("app_reporting"));
        assertTrue(rule.selectors().get(io.github.pactproject.postgresql.model.GrantLevel.TABLE)
                .name().matches("orders_1"));
    }

    @Test
    void validatesDenyPermissionsLikePermissions() {
        var target = new Resource("postgres", Map.of("database", "analytics", "schema", "app", "table", "orders"));
        var deny = new Access("alice", target, Map.of("denyPermissions", permissions(Map.of("table", Set.of("SELECT")))));
        var rule = PostgreSqlPolicy.compileUnits(new PactState(Set.of(deny)), "postgres")
                .databases().get("analytics").getFirst();
        assertTrue(rule.permissions().isEmpty());
        assertEquals(Map.of(GrantLevel.TABLE, Set.of(Privilege.SELECT)), rule.denyPermissions());
        for (Value invalid : List.of(
                Value.string("SELECT"),
                Value.object(Map.of("table", Value.string("SELECT"))),
                permissions(Map.of("table", Set.of("CONNECT"))),
                permissions(Map.of("column", Set.of("SELECT"))))) {
            var invalidDeny = new Access("alice", target, Map.of("denyPermissions", invalid));
            assertThrows(IllegalArgumentException.class,
                    () -> PostgreSqlPolicy.compileUnits(new PactState(Set.of(invalidDeny)), "postgres"));
        }
    }

    @Test
    void rejectsUnsupportedAttributesAndBackendIds() {
        assertThrows(
                IllegalArgumentException.class,
                () -> PostgreSqlPolicy.compileUnits(
                        new PactState(Set.of(new Access(
                                "alice",
                                new Resource("postgres", Map.of("database", "analytics")),
                                Map.of("rowPolicy", Value.string("true"))
                        ))),
                        "postgres"
                )
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> PostgreSqlPolicy.compileUnits(
                        state(access(
                                "alice",
                                Map.of("database", "analytics"),
                                Map.of("database", Set.of("CONNECT"))
                        )),
                        "another-backend"
                )
        );
    }

    private static void assertInvalid(Access access) {
        assertThrows(
                IllegalArgumentException.class,
                () -> PostgreSqlPolicy.compileUnits(state(access), "postgres")
        );
    }

    private static Access access(
            String role,
            Map<String, String> target,
            Map<String, Set<String>> permissions
    ) {
        return new Access(
                role,
                new Resource("postgres", target),
                Map.of("permissions", permissions(permissions))
        );
    }

    private static Value permissions(Map<String, Set<String>> values) {
        return Value.object(values.entrySet().stream()
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        entry -> Value.set(entry.getValue().stream()
                                .map(Value::string)
                                .collect(Collectors.toSet()))
                )));
    }

    private static PactState state(Access... accesses) {
        return new PactState(Set.of(accesses));
    }
}
