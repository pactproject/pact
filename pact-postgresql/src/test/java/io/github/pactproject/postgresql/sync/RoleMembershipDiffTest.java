package io.github.pactproject.postgresql.sync;

import io.github.pactproject.api.RoleMembership;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RoleMembershipDiffTest {
    @Test
    void emptyListRevokesEveryGrantorOnlyForAnOptedInMemberAndAllowedRole() {
        var boot = row("readers", "app", "bootstrap", false, true, true);
        var delegate = row("readers", "app", "delegate", false, false, false);
        var unrelated = row("readers", "other", "bootstrap", false, true, true);
        var outside = row("writers", "app", "bootstrap", false, true, true);
        var actual = Set.of(boot, delegate, unrelated, outside);

        assertTrue(RoleMembershipDiff.plan(actual, Map.of(), Optional.empty()).isEmpty());
        assertEquals(List.of(boot, delegate), RoleMembershipDiff.plan(actual, Map.of("app", Set.of()),
                Optional.of(Set.of("readers"))).revokes());
        assertEquals(List.of(boot, delegate, outside), RoleMembershipDiff.plan(actual, Map.of("app", Set.of()),
                Optional.empty()).revokes());
        assertThrows(IllegalArgumentException.class, () -> RoleMembershipDiff.plan(actual,
                Map.of("app", Set.of(new RoleMembership("writers", true, false))), Optional.of(Set.of("readers"))));
    }

    @Test
    void comparesEffectiveOptionsAndReplacesMismatchedOrAdministrativeRows() {
        var inherit = row("readers", "app", "bootstrap", false, true, false);
        var set = row("readers", "app", "delegator", false, false, true);
        var desired = Map.of("app", Set.of(new RoleMembership("readers", true, true)));
        assertTrue(RoleMembershipDiff.plan(Set.of(inherit, set), desired, Optional.empty()).isEmpty());
        var admin = row("readers", "app", "bootstrap", true, true, false);
        var plan = RoleMembershipDiff.plan(Set.of(admin, set), desired, Optional.empty());
        assertEquals(List.of(admin, set), plan.revokes());
        assertEquals(List.of(new RoleMembershipDiff.Grant("app", new RoleMembership("readers", true, true))), plan.grants());
    }

    @Test
    void rejectsCyclesAcrossRetainedAndNewEdgesButAllowsReplacingAnEdge() {
        var existing = Set.of(row("parent", "child", "bootstrap", false, true, false));
        var reverse = new RoleMembership("child", true, false);
        assertThrows(IllegalArgumentException.class, () -> RoleMembershipDiff.plan(existing,
                Map.of("parent", Set.of(reverse)), Optional.empty()));
        assertEquals(1, RoleMembershipDiff.plan(existing,
                Map.of("parent", Set.of(reverse), "child", Set.of()), Optional.empty()).grants().size());
        assertThrows(IllegalArgumentException.class, () -> RoleMembershipDiff.plan(Set.of(), Map.of(
                "a", Set.of(new RoleMembership("b", true, false)), "b", Set.of(new RoleMembership("a", true, false))), Optional.empty()));
    }

    @Test
    void protectsDependentMembershipsAndRevokesInScopeDependentsFirst() {
        var delegator = row("readers", "a-delegator", "bootstrap", true, true, false);
        var delegated = row("readers", "z-consumer", "a-delegator", false, true, false);
        var actual = Set.of(delegator, delegated);
        assertThrows(IllegalArgumentException.class, () -> RoleMembershipDiff.plan(actual,
                Map.of("a-delegator", Set.of()), Optional.empty()));
        assertEquals(List.of(delegated, delegator), RoleMembershipDiff.plan(actual,
                Map.of("a-delegator", Set.of(), "z-consumer", Set.of()), Optional.empty()).revokes());
    }

    private static RoleMembershipDiff.Existing row(String role, String member, String grantor,
            boolean admin, boolean inherit, boolean set) {
        return new RoleMembershipDiff.Existing(role, member, grantor, admin, inherit, set);
    }
}
