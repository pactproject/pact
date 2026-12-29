package io.github.pactproject.postgresql.api;

import io.github.pactproject.api.Identity;
import io.github.pactproject.postgresql.client.PostgreSqlDatabasePlan;
import io.github.pactproject.postgresql.compile.PostgreSqlPolicy;
import io.github.pactproject.postgresql.model.DefaultBinding;

import java.util.List;
import java.util.Map;
import java.util.Set;

public interface PostgreSqlClient {
    @FunctionalInterface
    interface DatabaseStart<E extends Exception> {
        void begin(Set<DefaultBinding> recovery) throws E;
    }

    /** Validate and plan before begin, including on an empty plan. Return the confirmed active bindings. */
    default Set<DefaultBinding> applyDatabase(String database, List<PostgreSqlPolicy.Rule> rules, String scope,
            Set<DefaultBinding> previous, DatabaseStart<io.github.pactproject.spi.BackendException> start)
            throws PostgreSqlClientException, io.github.pactproject.spi.BackendException {
        throw new PostgreSqlClientException("PostgreSQL client does not support database units");
    }

    default PostgreSqlDatabasePlan previewDatabase(String database, List<PostgreSqlPolicy.Rule> rules,
            String scope, Set<String> ensured, Set<DefaultBinding> previous) throws PostgreSqlClientException {
        throw new PostgreSqlClientException("PostgreSQL client cannot preview database units");
    }

    default String clusterBinding() throws PostgreSqlClientException {
        throw new PostgreSqlClientException("PostgreSQL client cannot verify cluster identity");
    }

    default void applyCluster(String expectedCluster, Set<Identity> previous, Set<Identity> desired)
            throws PostgreSqlClientException {
        throw new PostgreSqlClientException("PostgreSQL client cannot apply cluster identities");
    }

    /** One read of cluster identity and database OIDs, without object or ACL catalogs. */
    default Map<String, String> databaseBindings(Set<String> names) throws PostgreSqlClientException {
        throw new PostgreSqlClientException("PostgreSQL client does not support database binding discovery");
    }

    default java.util.Map<String, io.github.pactproject.postgresql.client.PostgreSqlDatabasePlan> planPolicy(
            io.github.pactproject.postgresql.compile.PostgreSqlPolicy policy, Set<Identity> identities)
            throws PostgreSqlClientException {
        throw new PostgreSqlClientException("PostgreSQL client does not support policy planning");
    }

    record PolicyPreview(Map<String, PostgreSqlDatabasePlan> databases,
            Map<String, Boolean> roleLoginAttributes, List<String> incompleteReasons) {
        public PolicyPreview {
            databases = Map.copyOf(databases);
            roleLoginAttributes = Map.copyOf(roleLoginAttributes);
            incompleteReasons = List.copyOf(incompleteReasons);
        }
    }

    default PolicyPreview previewPolicy(PostgreSqlPolicy policy, Set<Identity> previous, Set<Identity> identities)
            throws PostgreSqlClientException {
        return new PolicyPreview(planPolicy(policy, identities), Map.of(), identities.isEmpty() ? List.of()
                : List.of("The PostgreSQL client did not verify identity or role membership effects"));
    }

}
