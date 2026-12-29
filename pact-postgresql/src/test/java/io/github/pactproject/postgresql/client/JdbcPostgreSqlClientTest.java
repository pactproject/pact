package io.github.pactproject.postgresql.client;

import io.github.pactproject.api.Identity;
import io.github.pactproject.postgresql.policy.AclPolicy;
import io.github.pactproject.postgresql.model.Grant;
import io.github.pactproject.postgresql.model.GrantTarget;
import io.github.pactproject.postgresql.model.Ownership;
import io.github.pactproject.postgresql.model.RoutineSignature;
import io.github.pactproject.postgresql.model.Privilege;
import io.github.pactproject.postgresql.model.DefaultPrivilegeGrant;
import io.github.pactproject.postgresql.model.DefaultPrivilegeScope;
import io.github.pactproject.postgresql.model.DefaultPrivilegeType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JdbcPostgreSqlClientTest {
    @Test
    void schemaUsageLookupIsSharedOnlyWithinOneRevokePlan() throws Exception {
        var actions = new java.util.ArrayList<AclPolicy.Revocation>();
        for (String schema : List.of("one", "two")) {
            for (String grantor : List.of("alice", "bob")) {
                for (String table : List.of("x", "y")) {
                    var grant = new Grant(new GrantTarget("db", schema, table, null), "reader", Privilege.SELECT);
                    actions.add(new AclPolicy.Revocation(new AclGrant(grant, grantor, false, true, false), false));
                }
            }
        }
        var lookups = new java.util.ArrayList<Grant>();
        var sql = JdbcPostgreSqlClient.revokeCommands(actions, usage -> {
            lookups.add(usage);
            return usage.role().equals("alice");
        });
        assertEquals(4, lookups.size());
        assertEquals(4, Set.copyOf(lookups).size());
        assertEquals(4, sql.stream().filter(s -> s.startsWith("GRANT USAGE")).count());
        assertEquals(4, sql.stream().filter(s -> s.startsWith("REVOKE USAGE")).count());
        assertThrows(java.sql.SQLException.class, () -> JdbcPostgreSqlClient.revokeCommands(actions, usage -> {
            throw new java.sql.SQLException("catalog unavailable");
        }));
    }

    @Test
    void policyPreviewCanRuleOutPasswordRotationOnlyWithAKnownMatchingAppliedVersion() {
        var unresolved = new Identity("db", "member", true, "source", null, null);
        var applied = unresolved.withPasswordVersion("namespace/source#password", "1");
        assertFalse(JdbcPostgreSqlClient.maySetPassword(applied, applied));
        assertFalse(JdbcPostgreSqlClient.maySetPassword(applied, new Identity("db", "member", true, null, null, null)));
        assertTrue(JdbcPostgreSqlClient.maySetPassword(null, applied));
        assertTrue(JdbcPostgreSqlClient.maySetPassword(unresolved, unresolved));
        assertTrue(JdbcPostgreSqlClient.maySetPassword(applied, applied.withPasswordVersion("namespace/other#password", "1")));
        assertTrue(JdbcPostgreSqlClient.maySetPassword(applied, applied.withPasswordVersion("namespace/source#password", "2")));
    }

    @Test
    void policySqlChangesOwnershipBeforeRevokingAndAddingAcl() throws Exception {
        GrantTarget database = new GrantTarget("analytics", null, null, null);
        Grant obsolete = new Grant(database, "PUBLIC", Privilege.CONNECT);
        Grant retained = new Grant(database, "reader", Privilege.CONNECT);
        Grant missing = new Grant(database, "writer", Privilege.CREATE);
        String ownerSql = JdbcOwnership.statement(new Ownership(database, "new_owner"));
        var plan = JdbcPolicySql.planAcl(null, Set.of(retained, missing),
                Set.of(new AclGrant(obsolete, "old_owner", false, true, false),
                        new AclGrant(retained, "old_owner", true, true, false)),
                Map.of(database, "new_owner"), List.of(ownerSql));

        assertEquals(List.of("SET LOCAL search_path TO pg_catalog",
                "ALTER DATABASE \"analytics\" OWNER TO \"new_owner\"",
                "SET LOCAL ROLE \"new_owner\"",
                "REVOKE CONNECT ON DATABASE \"analytics\" FROM PUBLIC CASCADE",
                "SET LOCAL ROLE NONE",
                "SET LOCAL ROLE \"new_owner\"",
                "REVOKE GRANT OPTION FOR CONNECT ON DATABASE \"analytics\" FROM \"reader\" CASCADE",
                "SET LOCAL ROLE NONE",
                "GRANT CREATE ON DATABASE \"analytics\" TO \"writer\""), plan.statements());
        assertEquals(Set.of(retained), plan.grantsAfterRevocations());
        assertEquals(List.of(), JdbcPolicySql.planAcl(null, Set.of(retained),
                Set.of(new AclGrant(retained, "new_owner", false, true, false)),
                Map.of(), List.of()).statements());
    }

    @Test
    void emptyCompletePolicyPlanIsTheNoOpProofAndGrantOptionDriftIsNotEmpty() throws Exception {
        GrantTarget database = new GrantTarget("analytics", null, null, null);
        Grant desired = new Grant(database, "reader", Privilege.CONNECT);
        var exact = JdbcPolicySql.planAcl(null, Set.of(desired),
                Set.of(new AclGrant(desired, "owner", false, true, false)), Map.of(), List.of());

        assertEquals(List.of(), exact.statements());
        assertEquals(null, exact.incompleteReason());
        assertTrue(AclPolicy.compare(Set.of(desired),
                Set.of(new AclGrant(desired, "owner", false, true, false))).matches());
        assertFalse(AclPolicy.compare(Set.of(desired), Set.of()).matches());

        var extraGrantOption = JdbcPolicySql.planAcl(null, Set.of(desired),
                Set.of(new AclGrant(desired, "owner", true, true, false)), Map.of(), List.of());
        assertFalse(extraGrantOption.statements().isEmpty());
        assertFalse(AclPolicy.compare(Set.of(desired),
                Set.of(new AclGrant(desired, "owner", true, true, false))).matches());
        assertEquals(List.of("SET LOCAL search_path TO pg_catalog",
                "SET LOCAL ROLE \"owner\"",
                "REVOKE GRANT OPTION FOR CONNECT ON DATABASE \"analytics\" FROM \"reader\" CASCADE",
                "SET LOCAL ROLE NONE"), extraGrantOption.statements());
    }

    @Test
    void implicitOwnerAclLookupCoversTableAndColumnGrantsAcrossGrantors() {
        GrantTarget table = new GrantTarget("analytics", "sales", "orders", null);
        GrantTarget column = new GrantTarget("analytics", "sales", "orders", "email");
        GrantTarget anotherTable = new GrantTarget("analytics", "sales", "invoices", null);
        Grant tableSelect = new Grant(table, "table_owner", Privilege.SELECT);
        Grant columnUpdate = new Grant(column, "table_owner", Privilege.UPDATE);
        Grant otherOwner = new Grant(anotherTable, "other_owner", Privilege.SELECT);
        Set<AclGrant> actual = Set.of(
                new AclGrant(new Grant(table, "table_owner", Privilege.SELECT), "table_owner", false, true, true),
                new AclGrant(new Grant(table, "table_owner", Privilege.UPDATE), "delegate_a", false, false, true),
                new AclGrant(new Grant(table, "table_owner", Privilege.DELETE), "delegate_b", false, false, true),
                new AclGrant(new Grant(anotherTable, "other_owner", Privilege.SELECT), "other_owner", false, true, true));

        assertEquals(Set.of(tableSelect, columnUpdate, otherOwner),
                AclPolicy.authoritativeGrants(actual, Set.of(tableSelect, columnUpdate, otherOwner)));
    }

    @Test
    void policySqlDoesNotReportAPartialPlanForDelegatedRevocation() throws Exception {
        GrantTarget database = new GrantTarget("analytics", null, null, null);
        Grant parent = new Grant(database, "reader", Privilege.CONNECT);
        Grant downstream = new Grant(database, "reader2", Privilege.CONNECT);
        var plan = JdbcPolicySql.planAcl(null, Set.of(downstream),
                Set.of(new AclGrant(parent, "owner", true, true, false),
                        new AclGrant(downstream, "reader", false, false, false)), Map.of(), List.of());

        assertNotNull(plan.incompleteReason());
        assertEquals(List.of(), plan.statements());
        assertFalse(AclPolicy.compare(Set.of(parent),
                Set.of(new AclGrant(parent, "owner", false, true, false),
                        new AclGrant(downstream, "reader", false, false, false))).matches());
        assertFalse(AclPolicy.compare(Set.of(downstream),
                Set.of(new AclGrant(parent, "owner", true, true, false),
                        new AclGrant(downstream, "reader", false, false, false))).matches());
    }

    @Test
    void replacesDatabaseInJdbcUrl() {
        assertEquals(
                "jdbc:postgresql://h:5432/analytics?ssl=true",
                JdbcPostgreSqlClient.jdbcUrlFor(
                        "jdbc:postgresql://h:5432/postgres?ssl=true",
                        "analytics"
                )
        );
        assertEquals(
                "jdbc:postgresql://h1:5432,h2:5432/my%20db",
                JdbcPostgreSqlClient.jdbcUrlFor(
                        "jdbc:postgresql://h1:5432,h2:5432",
                        "my db"
                )
        );
        assertEquals(
                "jdbc:postgresql:analytics",
                JdbcPostgreSqlClient.jdbcUrlFor(
                        "jdbc:postgresql:postgres",
                        "analytics"
                )
        );
    }

    @Test
    void buildsQuotedStatementsForEveryLevel() {
        assertEquals(
                "GRANT CONNECT ON DATABASE \"a\"\"b\" TO \"alice\"",
                JdbcPostgreSqlClient.statement("GRANT", grant(
                        new GrantTarget("a\"b", null, null, null),
                        Privilege.CONNECT
                ))
        );
        assertEquals(
                "GRANT CONNECT ON DATABASE \"analytics\" TO PUBLIC",
                JdbcPostgreSqlClient.statement("GRANT", new Grant(
                        new GrantTarget("analytics", null, null, null),
                        "PUBLIC",
                        Privilege.CONNECT
                ))
        );
        assertEquals(
                "REVOKE USAGE ON SCHEMA \"sales\" FROM \"alice\"",
                JdbcPostgreSqlClient.statement("REVOKE", grant(
                        new GrantTarget("a", "sales", null, null),
                        Privilege.USAGE
                ))
        );
        assertEquals(
                "GRANT SELECT ON TABLE \"sales\".\"orders\" TO \"alice\"",
                JdbcPostgreSqlClient.statement("GRANT", grant(
                        new GrantTarget("a", "sales", "orders", null),
                        Privilege.SELECT
                ))
        );
        assertEquals(
                "GRANT UPDATE (\"email\") ON TABLE \"sales\".\"orders\" TO \"alice\"",
                JdbcPostgreSqlClient.statement("GRANT", grant(
                        new GrantTarget("a", "sales", "orders", "email"),
                        Privilege.UPDATE
                ))
        );
        assertEquals(
                "GRANT USAGE ON SEQUENCE \"sales\".\"orders_id_seq\" TO \"alice\"",
                JdbcPostgreSqlClient.statement("GRANT", grant(
                        new GrantTarget(
                                "a", "sales", null, null, "orders_id_seq"),
                        Privilege.USAGE
                ))
        );
        assertEquals(
                "GRANT EXECUTE ON FUNCTION \"sales\".\"add\"(integer, integer) TO \"alice\"",
                JdbcPostgreSqlClient.statement("GRANT", grant(
                        new GrantTarget(
                                "a", "sales", null, null, null,
                                new RoutineSignature(
                                        "add", "integer, integer"
                                )
                        ),
                        Privilege.EXECUTE
                ))
        );
        assertEquals(
                "GRANT EXECUTE ON PROCEDURE \"sales\".\"refresh_orders\"(date) TO \"alice\"",
                JdbcPostgreSqlClient.statement("GRANT", grant(
                        new GrantTarget(
                                "a", "sales", null, null, null, null,
                                new RoutineSignature("refresh_orders", "date")
                        ),
                        Privilege.EXECUTE
                ))
        );
    }

    @Test
    void quotesPasswordAsPostgreSqlEscapeString() throws Exception {
        assertEquals(
                "E'pa''ss\\\\word'",
                JdbcPostgreSqlClient.quotePassword("pa'ss\\word")
        );
        assertThrows(
                java.sql.SQLException.class,
                () -> JdbcPostgreSqlClient.quotePassword("nul\0byte")
        );
    }

    @Test
    void buildsSchemaScopedDefaultPrivilegeStatements() {
        DefaultPrivilegeGrant grant = new DefaultPrivilegeGrant(
                new DefaultPrivilegeScope(
                        "analytics", "sales", "sales_migrator",
                        DefaultPrivilegeType.TABLES
                ),
                "PUBLIC",
                Privilege.SELECT
        );
        assertEquals(
                "ALTER DEFAULT PRIVILEGES FOR ROLE \"sales_migrator\" "
                        + "IN SCHEMA \"sales\" GRANT SELECT ON TABLES TO PUBLIC",
                JdbcPostgreSqlClient.defaultPrivilegeStatement(
                        "GRANT", grant, false
                )
        );
        assertEquals(
                "ALTER DEFAULT PRIVILEGES FOR ROLE \"sales_migrator\" "
                        + "IN SCHEMA \"sales\" REVOKE GRANT OPTION FOR SELECT "
                        + "ON TABLES FROM PUBLIC",
                JdbcPostgreSqlClient.defaultPrivilegeStatement(
                        "REVOKE", grant, true
                )
        );
    }

    private static Grant grant(GrantTarget target, Privilege privilege) {
        return new Grant(target, "alice", privilege);
    }
}
