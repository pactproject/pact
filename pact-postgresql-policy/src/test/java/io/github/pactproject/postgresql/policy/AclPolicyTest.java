package io.github.pactproject.postgresql.policy;

import io.github.pactproject.postgresql.client.AclGrant;
import io.github.pactproject.postgresql.model.Grant;
import io.github.pactproject.postgresql.model.GrantTarget;
import io.github.pactproject.postgresql.model.Privilege;
import io.github.pactproject.postgresql.policy.AclPolicy.Revocation;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class AclPolicyTest {
    private static final GrantTarget TABLE = new GrantTarget("db", "sales", "orders", null);
    private static final GrantTarget COLUMN = new GrantTarget("db", "sales", "orders", "price");
    private static final Grant READ = new Grant(TABLE, "reader", Privilege.SELECT);

    @Test
    void emptyPolicyRevokesEveryGrantorAndPublicButKeepsTheOwner() {
        var owner = new AclGrant(new Grant(TABLE, "owner", Privilege.SELECT), "owner", true, true, true);
        var direct = new AclGrant(READ, "owner", false, true, false);
        var delegated = new AclGrant(READ, "delegate", true, false, false);
        var everyone = new AclGrant(new Grant(COLUMN, "PUBLIC", Privilege.SELECT), "owner", false, true, false);
        var actual = Set.of(owner, direct, delegated, everyone);

        assertEquals(List.of(new Revocation(everyone, false), new Revocation(delegated, false),
                new Revocation(direct, false)), AclPolicy.revocations(actual, Set.of()));
        assertEquals(new AclPolicy.Difference(Set.of(), Set.of(READ, everyone.grant()), 1),
                AclPolicy.compare(Set.of(), actual));
        assertTrue(AclPolicy.compare(Set.of(), Set.of(owner)).matches());
    }

    @Test
    void projectedOwnerCoversColumnsAndOnlyTheGrantOptionIsRemoved() {
        var owner = new AclGrant(new Grant(TABLE, "former", Privilege.SELECT), "former", false, true, true);
        var actual = Set.of(owner, new AclGrant(READ, "former", true, true, false));
        var column = new Grant(COLUMN, "next", Privilege.UPDATE);
        var missing = new Grant(TABLE, "former", Privilege.SELECT);
        var desired = Set.of(column, READ, missing);
        var plan = AclPolicy.project(desired, actual, Map.of(TABLE, "next"));

        assertNull(plan.incompleteReason());
        assertEquals(List.of(new Revocation(new AclGrant(READ, "next", true, true, false), true)),
                plan.revocations());
        assertEquals(Set.of(READ, column), plan.grantsAfterRevocations());
        assertEquals(Set.of(missing), AclPolicy.additions(desired, plan.grantsAfterRevocations()));
        assertThrows(UnsupportedOperationException.class, () -> plan.revocations().clear());
    }

    @Test
    void cascadeChecksUseRemainingColumnsOfTheSameTableOnly() {
        var table = new AclGrant(READ, "owner", false, true, false);
        var column = new AclGrant(new Grant(COLUMN, "reader", Privilege.SELECT), "owner", false, true, false);
        var other = new Grant(new GrantTarget("db", "other", "orders", "price"), "reader", Privilege.SELECT);
        var plan = AclPolicy.project(Set.of(other), Set.of(table, column,
                new AclGrant(other, "owner", false, true, false)), Map.of());
        assertNull(plan.incompleteReason());
        assertEquals(List.of(new Revocation(column, false), new Revocation(table, false)), plan.revocations());
        assertEquals(Set.of(other), plan.grantsAfterRevocations());
    }

    @Test
    void nativeCascadesAndOwnerCollisionsReturnNoPartialProjection() {
        var direct = new AclGrant(READ, "owner", true, true, false);
        var delegated = new AclGrant(new Grant(COLUMN, "child", Privilege.SELECT), "reader", false, false, false);
        var column = new AclGrant(new Grant(COLUMN, "reader", Privilege.SELECT), "owner", false, true, false);
        for (var plan : List.of(
                AclPolicy.project(Set.of(delegated.grant()), Set.of(direct, delegated), Map.of()),
                AclPolicy.project(Set.of(column.grant()), Set.of(direct, column), Map.of()),
                AclPolicy.project(Set.of(), Set.of(direct), Map.of(TABLE, "reader")))) {
            assertNotNull(plan.incompleteReason());
            assertTrue(plan.revocations().isEmpty());
            assertTrue(plan.aclAfterOwnership().isEmpty());
            assertTrue(plan.grantsAfterRevocations().isEmpty());
        }
    }
}
