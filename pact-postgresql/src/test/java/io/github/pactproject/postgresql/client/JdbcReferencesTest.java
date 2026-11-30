package io.github.pactproject.postgresql.client;

import io.github.pactproject.api.Identity;
import io.github.pactproject.api.SecretValue;
import io.github.pactproject.postgresql.PostgreSqlConfig;
import io.github.pactproject.postgresql.model.*;
import org.junit.jupiter.api.Test;
import java.sql.SQLException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class JdbcReferencesTest {
    @Test void rejectsMalformedRoleAndMembershipCatalogsBeforeWrites() {
        var config = new PostgreSqlConfig("jdbc:postgresql://localhost/postgres", "pact", "secret");
        var identity = new Identity("db", "member", false, null, null, null, Optional.of(Set.of()));
        List<List<Object>> roles = List.of(List.of(10L, "owner"), List.of(11L, "member"), List.of(12L, "readers"));
        List<Object> grant = List.of(12L, 11L, 10L, false, true, true);
        List<Object> unknownGrantor = List.of(12L, 11L, 999L, false, false, false);
        var writes = new ArrayList<String>();
        for (var malformedRoles : List.<List<List<Object>>>of(List.of(),
                List.of(roles.getFirst(), roles.getFirst()), List.of(List.of(10L, "")))) {
            var connection = JdbcOwnershipTest.connection((sql, values) -> malformedRoles, writes);
            assertThrows(SQLException.class, () -> JdbcRoleMemberships.plan(connection, config, Set.of(identity), true));
        }
        for (var malformedGrants : List.of(List.of(grant, grant), List.of(grant, unknownGrantor))) {
            var connection = JdbcOwnershipTest.connection((sql, values) -> sql.contains("pg_auth_members")
                    ? malformedGrants : roles, writes);
            assertThrows(SQLException.class, () -> JdbcRoleMemberships.plan(connection, config, Set.of(identity), true));
        }
        assertTrue(writes.isEmpty());
    }

    @Test void verifiesMembershipRevocationAndQuotesAllIdentities() throws Exception {
        var config = new PostgreSqlConfig("jdbc:postgresql://localhost/postgres", "pact", "secret");
        var identity = new Identity("db", "app\"team", false, null, null, null, Optional.of(Set.of()));
        List<List<Object>> roles = List.of(List.of(10L, "own\"er"), List.of(11L, "app\"team"), List.of(12L, "read\"ers"));
        var writes = new ArrayList<String>();
        var connection = JdbcOwnershipTest.connection((sql, values) -> sql.contains("pg_auth_members")
                ? List.of(List.of(12L, 11L, 10L, false, true, false)) : roles, writes);
        var plan = JdbcRoleMemberships.plan(connection, config, Set.of(identity), true);
        assertTrue(writes.isEmpty());
        var failure = assertThrows(SQLException.class, () -> JdbcRoleMemberships.apply(connection, config, Set.of(identity), plan));
        assertTrue(failure.getMessage().contains("unapplied changes"));
        assertEquals(List.of("REVOKE \"read\"\"ers\" FROM \"app\"\"team\" GRANTED BY \"own\"\"er\" RESTRICT"), writes);
    }

    @Test void missingDuplicateAndMalformedNativeCatalogRowsFailWithoutWrites() {
        var desired = Set.of(new Grant(new GrantTarget("db", "s", "t", null), "reader", Privilege.SELECT));
        for (var rows : List.<List<List<Object>>>of(List.of(), List.of(List.of(0L)),
                List.of(List.of(11L), List.of(12L)))) {
            var writes = new ArrayList<String>();
            var connection = JdbcOwnershipTest.connection((sql, values) -> rows, writes);
            assertThrows(SQLException.class, () -> JdbcReferences.grants(connection, "db", desired, Set.of(), Set.of("reader")));
            assertTrue(writes.isEmpty());
        }
    }

    @Test void suppliedNamesAreBoundAndRoutineIdentifiersRemainQuotedInsideTheBoundReference() throws Exception {
        String schema = "schema\";--", table = "table\";--";
        var calls = new ArrayList<Map<Integer, Object>>();
        var writes = new ArrayList<String>();
        var connection = JdbcOwnershipTest.connection((sql, values) -> {
            assertFalse(sql.contains(schema));
            assertFalse(sql.contains(table));
            calls.add(Map.copyOf(values));
            return List.of(List.of(11L));
        }, writes);
        var routine = new GrantTarget("db", schema, null, null, null, new RoutineSignature("echo\";--", "integer"));
        JdbcReferences.grants(connection, "db", Set.of(
                new Grant(new GrantTarget("db", schema, table, null), "reader", Privilege.SELECT),
                new Grant(routine, "reader", Privilege.EXECUTE)), Set.of(), Set.of("reader"));
        assertTrue(calls.contains(Map.of(1, schema, 2, table)));
        assertTrue(calls.contains(Map.of(1, "\"schema\"\";--\".\"echo\"\";--\"(integer)")));
        assertTrue(writes.isEmpty());
    }

    @Test void missingAndNoLoginIdentityChecksNeverWriteOrExposePasswords() {
        var writes = new ArrayList<String>();
        var absent = JdbcOwnershipTest.connection((sql, values) -> List.of(), writes);
        var existing = JdbcOwnershipTest.connection((sql, values) -> List.of(List.of(11L, false)), writes);
        var require = new Identity("db", "role", false, null, null, null);
        assertThrows(SQLException.class, () -> JdbcReferences.identities(absent, Set.of(require)));
        var secret = new Identity("db", "role", true, "secret#password", "1", new SecretValue("do-not-print-this-password"));
        var failure = assertThrows(SQLException.class, () -> JdbcReferences.identities(existing, Set.of(secret)));
        assertTrue(failure.getMessage().contains("LOGIN"));
        assertFalse(failure.toString().contains("do-not-print-this-password"));
        assertTrue(writes.isEmpty());
    }
}
