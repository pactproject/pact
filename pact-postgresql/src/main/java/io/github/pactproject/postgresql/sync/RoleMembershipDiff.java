package io.github.pactproject.postgresql.sync;

import io.github.pactproject.api.RoleMembership;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Plans direct cluster-wide memberships across grantors. */
public final class RoleMembershipDiff {
    private RoleMembershipDiff() { }

    public record Existing(String role, String member, String grantor, boolean admin, boolean inherit, boolean set) { }
    public record Grant(String member, RoleMembership membership) { }
    public record Plan(List<Existing> revokes, List<Grant> grants) {
        public Plan {
            revokes = List.copyOf(revokes);
            grants = List.copyOf(grants);
        }

        public boolean isEmpty() { return revokes.isEmpty() && grants.isEmpty(); }
    }

    private record Membership(String role, String member) { }

    public static Plan plan(Set<Existing> actual, Map<String, Set<RoleMembership>> desired, Optional<Set<String>> allowlist) {
        var current = new HashMap<Membership, List<Existing>>();
        var graph = new HashMap<String, Set<String>>();
        for (var row : actual) {
            if (desired.containsKey(row.member()) && inScope(row.role(), allowlist)) {
                current.computeIfAbsent(new Membership(row.role(), row.member()), ignored -> new ArrayList<>()).add(row);
            } else {
                graph.computeIfAbsent(row.member(), ignored -> new HashSet<>()).add(row.role());
            }
        }

        var grants = new ArrayList<Grant>();
        for (String member : desired.keySet().stream().sorted().toList()) {
            for (var membership : desired.get(member).stream().sorted(Comparator.comparing(RoleMembership::role)).toList()) {
                String role = membership.role();
                if (!inScope(role, allowlist)) {
                    throw new IllegalArgumentException("PostgreSQL role '" + role + "' is outside role-membership-allowlist");
                }
                graph.computeIfAbsent(member, ignored -> new HashSet<>()).add(role);
                var key = new Membership(role, member);
                var rows = current.getOrDefault(key, List.of());
                if (matches(rows, membership)) {
                    current.remove(key);
                } else {
                    grants.add(new Grant(member, membership));
                }
            }
        }
        for (var grant : grants) {
            if (hasPath(graph, grant.membership().role(), grant.member())) {
                throw new IllegalArgumentException("PostgreSQL membership of '" + grant.member() + "' in '"
                        + grant.membership().role() + "' would create a role cycle");
            }
        }

        var revokes = current.values().stream().flatMap(List::stream)
                .sorted(Comparator.comparing(Existing::role).thenComparing(Existing::member).thenComparing(Existing::grantor))
                .toList();
        return new Plan(orderRevokes(actual, revokes), grants);
    }

    private static boolean inScope(String role, Optional<Set<String>> allowlist) {
        return allowlist.isEmpty() || allowlist.get().contains(role);
    }

    private static boolean matches(List<Existing> rows, RoleMembership membership) {
        return !rows.isEmpty() && rows.stream().noneMatch(Existing::admin)
                && rows.stream().anyMatch(Existing::inherit) == membership.inherit()
                && rows.stream().anyMatch(Existing::set) == membership.set();
    }

    private static boolean hasPath(Map<String, Set<String>> graph, String start, String target) {
        var pending = new ArrayDeque<String>();
        var visited = new HashSet<String>();
        pending.add(start);
        while (!pending.isEmpty()) {
            String role = pending.removeFirst();
            if (role.equals(target)) return true;
            if (visited.add(role)) pending.addAll(graph.getOrDefault(role, Set.of()));
        }
        return false;
    }

    private static List<Existing> orderRevokes(Set<Existing> actual, List<Existing> revokes) {
        if (revokes.isEmpty()) return List.of();
        var adminCounts = new HashMap<Membership, Integer>();
        var issuedCounts = new HashMap<Membership, Integer>();
        for (var row : actual) {
            issuedCounts.merge(new Membership(row.role(), row.grantor()), 1, Integer::sum);
            if (row.admin()) adminCounts.merge(new Membership(row.role(), row.member()), 1, Integer::sum);
        }
        var pending = new ArrayList<>(revokes);
        var ordered = new ArrayList<Existing>();
        while (!pending.isEmpty()) {
            int before = pending.size();
            for (var iterator = pending.iterator(); iterator.hasNext(); ) {
                var row = iterator.next();
                var member = new Membership(row.role(), row.member());
                // Removing the final ADMIN grant requires removing its dependent grants first.
                int dependentGrants = issuedCounts.getOrDefault(member, 0) - (row.member().equals(row.grantor()) ? 1 : 0);
                if (row.admin() && adminCounts.get(member) == 1 && dependentGrants > 0) continue;
                ordered.add(row);
                iterator.remove();
                issuedCounts.merge(new Membership(row.role(), row.grantor()), -1, Integer::sum);
                if (row.admin()) adminCounts.merge(member, -1, Integer::sum);
            }
            if (pending.size() == before) {
                var blocked = pending.getFirst();
                throw new IllegalArgumentException("Cannot reconcile PostgreSQL membership of '" + blocked.member()
                        + "' in '" + blocked.role() + "' while dependent grants remain");
            }
        }
        return List.copyOf(ordered);
    }
}
