package io.github.pactproject.postgresql;

import io.github.pactproject.api.*;
import io.github.pactproject.api.exception.*;
import io.github.pactproject.api.value.Value;
import io.github.pactproject.postgresql.api.*;
import io.github.pactproject.postgresql.client.PostgreSqlDatabasePlan;
import io.github.pactproject.postgresql.compile.PostgreSqlPolicy;
import io.github.pactproject.postgresql.model.*;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

final class PostgreSqlFixture {
    private static final String ID = "postgres";

    static Access grant(String database, String role, String privilege) {
        return new Access(role, new Resource(ID, Map.of("database", database)),
                Map.of("permissions", Value.object(Map.of("database", Value.set(Set.of(Value.string(privilege)))))));
    }

    static final class FakeClient implements PostgreSqlClient {
        final List<String> writes = new ArrayList<>();
        final Map<String, Set<String>> acl = new HashMap<>();
        final Map<String, String> owners = new HashMap<>();
        final Map<String, PostgreSqlDatabasePlan> previewPlans = new HashMap<>();
        Set<String> plannedDatabases;
        int plans;
        boolean failPlan;
        boolean identitiesChanged = true;
        int identityReconciliations;
        String failAfterDatabase;
        String invalidDatabase;
        final List<String> validated = new ArrayList<>();

        String clusterId = "42";
        boolean failCluster;
        Set<Identity> previousIdentities;
        @Override public String clusterBinding() { return clusterId; }
        @Override public void applyCluster(String expected, Set<Identity> previous, Set<Identity> desired)
                throws PostgreSqlClientException {
            assertEquals(clusterId, expected);
            previousIdentities = previous;
            identityReconciliations++;
            if (identitiesChanged) writes.add("identities");
            if (failCluster) throw new PostgreSqlClientException("Lost response");
        }

        @Override public Set<DefaultBinding> applyDatabase(
                String database, List<PostgreSqlPolicy.Rule> rules, String scope,
                Set<DefaultBinding> previous,
                DatabaseStart<io.github.pactproject.spi.BackendException> start)
                throws PostgreSqlClientException, io.github.pactproject.spi.BackendException {
            validated.add(database);
            if (database.equals(invalidDatabase)) throw new PostgreSqlClientException.MissingRole("bob");
            start.begin(previous);
            writeDatabase(database, rules);
            return previous;
        }

        @Override public Map<String, String> databaseBindings(Set<String> names) {
            var bindings = new HashMap<String, String>();
            names.forEach(name -> bindings.put(name, previewPlans.get(name).physicalScope()));
            return bindings;
        }

        @Override public PostgreSqlDatabasePlan previewDatabase(String database, List<PostgreSqlPolicy.Rule> rules,
                String scope, Set<String> ensured, Set<io.github.pactproject.postgresql.model.DefaultBinding> previous)
                throws PostgreSqlClientException {
            return planPolicy(new PostgreSqlPolicy(Map.of(database, rules)), Set.of()).get(database);
        }

        @Override public Map<String, PostgreSqlDatabasePlan> planPolicy(PostgreSqlPolicy policy, Set<Identity> identities)
                throws PostgreSqlClientException {
            plans++;
            if (failPlan) throw new PostgreSqlClientException("catalog unavailable");
            plannedDatabases = Set.copyOf(policy.databases().keySet());
            Map<String, PostgreSqlDatabasePlan> planned = new HashMap<>();
            policy.databases().forEach((database, rules) ->
                    planned.put(database, previewPlans.getOrDefault(database,
                            new PostgreSqlDatabasePlan(database, Map.of(), Set.of(), Set.of(), Set.of()))));
            return planned;
        }

        private void writeDatabase(String database, List<PostgreSqlPolicy.Rule> rules) throws PostgreSqlClientException {
            writes.add(database);
            Set<String> privileges = new HashSet<>();
            for (var rule : rules) {
                for (var permission : rule.permissions().getOrDefault(GrantLevel.DATABASE, Set.of())) {
                    privileges.add(rule.principal() + ":" + permission.name());
                }
                if (!rule.ownership().isEmpty()) owners.put(database, rule.principal());
            }
            acl.put(database, Set.copyOf(privileges));
            if (database.equals(failAfterDatabase)) {
                failAfterDatabase = null;
                throw new PostgreSqlClientException("lost result");
            }
        }

    }
}
