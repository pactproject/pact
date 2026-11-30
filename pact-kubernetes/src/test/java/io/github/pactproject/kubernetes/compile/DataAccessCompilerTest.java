package io.github.pactproject.kubernetes.compile;

import io.github.pactproject.api.Access;
import io.github.pactproject.api.Identity;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.value.BooleanValue;
import io.github.pactproject.api.value.ObjectValue;
import io.github.pactproject.api.value.SetValue;
import io.github.pactproject.api.value.StringValue;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DataAccessCompilerTest
{
    private final DataAccessCompiler compiler =
            new DataAccessCompiler();

    @Test
    void preservesElasticsearchClusterRolesIndicesAndIdentityWithoutPassword() {
        var state = compiler.compile(List.of(Map.of(
                "identities", List.of(Map.of("backend", "search", "name", "alice", "ensure", true)),
                "resources", List.of(
                        Map.of("search", Map.of("cluster", "*"), "access", List.of(Map.of("users", List.of("alice"),
                                "permissions", Map.of("cluster", List.of("monitor")), "roles", List.of("monitoring_user")))),
                        Map.of("search", Map.of("index", "logs-*"), "access", List.of(Map.of("users", List.of("alice"),
                                "permissions", Map.of("indices", List.of("read")))))))));
        assertEquals(2, state.accesses().size());
        var cluster = state.accesses().stream().filter(a -> a.resource().target().containsKey("cluster")).findFirst().orElseThrow();
        assertEquals(Map.of("cluster", "*"), cluster.resource().target());
        assertEquals(new SetValue(Set.of(new StringValue("monitoring_user"))), cluster.attributes().get("roles"));
        assertEquals(Set.of(new Identity("search", "alice", true, null, null, null)), state.identities());
    }

    @Test
    void compilesResourceAndUsers()
    {
        PactState state = compiler.compile(
                List.of(
                        Map.of(
                                "resources",
                                List.of(
                                        Map.of(
                                                "ozone",
                                                Map.of(
                                                        "volume", "data",
                                                        "bucket", "analytics",
                                                        "isKeyRecursive", true
                                                ),
                                                "access",
                                                List.of(
                                                        Map.of(
                                                                "users",
                                                                List.of(
                                                                        "alice",
                                                                        "bob"
                                                                ),
                                                                "permissions",
                                                                Map.of(
                                                                        "read",
                                                                        true
                                                                )
                                                        )
                                                )
                                        )
                                )
                        )
                )
        );

        assertEquals(2, state.accesses().size());

        Access alice = state.accesses().stream()
                .filter(
                        access -> access.principal().equals("alice")
                )
                .findFirst()
                .orElseThrow();

        assertEquals(
                "ozone",
                alice.resource().backendId()
        );

        assertEquals(
                Map.of(
                        "volume", "data",
                        "bucket", "analytics",
                        "isKeyRecursive", "true"
                ),
                alice.resource().target()
        );

        assertEquals(
                new ObjectValue(
                        Map.of(
                                "read",
                                new BooleanValue(true)
                        )
                ),
                alice.attributes().get("permissions")
        );
    }

    @Test
    void compilesRangerServiceTypesWithoutAServiceAllowList()
    {
        PactState state = compiler.compile(
                List.of(
                        Map.of(
                                "resources",
                                List.of(
                                        Map.of(
                                                "kafka",
                                                Map.of(
                                                        "cluster", "events",
                                                        "topic", "audit"
                                                ),
                                                "access",
                                                List.of(
                                                        Map.of(
                                                                "users",
                                                                List.of("alice"),
                                                                "permissions",
                                                                Map.of(
                                                                        "topic",
                                                                        List.of("consume")
                                                                )
                                                        )
                                                )
                                        )
                                )
                        )
                )
        );

        Access access = state.accesses().iterator().next();
        assertEquals("kafka", access.resource().backendId());
        assertEquals(
                Map.of("cluster", "events", "topic", "audit"),
                access.resource().target()
        );
        assertEquals(
                new ObjectValue(Map.of(
                        "topic",
                        new SetValue(Set.of(new StringValue("consume")))
                )),
                access.attributes().get("permissions")
        );
    }

    @Test
    void compilesMultipleDataAccesses()
    {
        PactState state = compiler.compile(
                List.of(
                        Map.of(
                                "resources",
                                List.of(
                                        Map.of(
                                                "ozone",
                                                Map.of(
                                                        "volume", "data"
                                                ),
                                                "access",
                                                List.of(
                                                        Map.of(
                                                                "users",
                                                                List.of("alice"),
                                                                "permissions",
                                                                Map.of(
                                                                        "read",
                                                                        true
                                                                )
                                                        )
                                                )
                                        )
                                )
                        ),
                        Map.of(
                                "resources",
                                List.of(
                                        Map.of(
                                                "registry",
                                                Map.of(
                                                        "name", "repository-a"
                                                ),
                                                "access",
                                                List.of(
                                                        Map.of(
                                                                "users",
                                                                List.of("bob"),
                                                                "permissions",
                                                                List.of(
                                                                        "read",
                                                                        "write"
                                                                )
                                                        )
                                                )
                                        )
                                )
                        )
                )
        );

        assertEquals(2, state.accesses().size());

        assertTrue(
                state.accesses().stream()
                        .anyMatch(
                                access ->
                                        access.principal().equals("alice")
                                                && access.resource()
                                                .backendId()
                                                .equals("ozone")
                        )
        );

        assertTrue(
                state.accesses().stream()
                        .anyMatch(
                                access ->
                                        access.principal().equals("bob")
                                                && access.resource()
                                                .backendId()
                                                .equals("registry")
                        )
        );
    }

    @Test
    void compilesRegistryPermissionsToArtifactKeeperActions()
    {
        PactState state = compiler.compile(
                List.of(
                        Map.of(
                                "resources",
                                List.of(
                                        Map.of(
                                                "registry",
                                                Map.of("name", "repository-a"),
                                                "access",
                                                List.of(
                                                        Map.of(
                                                                "users",
                                                                List.of("alice"),
                                                                "permissions",
                                                                List.of("read", "write", "read")
                                                        )
                                                )
                                        )
                                )
                        )
                )
        );

        Access access = state.accesses().iterator().next();
        assertEquals(
                Map.of("repository", "repository-a"),
                access.resource().target()
        );
        assertEquals(
                new SetValue(
                        Set.of(
                                new StringValue("read"),
                                new StringValue("write")
                        )
                ),
                access.attributes().get("actions")
        );
    }

    @Test
    void rejectsUnsupportedRegistryFields()
    {
        assertThrows(
                IllegalArgumentException.class,
                () -> compiler.compile(
                        List.of(
                                Map.of(
                                        "resources",
                                        List.of(
                                                Map.of(
                                                        "registry",
                                                        Map.of("name", "repository-a"),
                                                        "access",
                                                        List.of(
                                                                Map.of(
                                                                        "users",
                                                                        List.of("alice"),
                                                                        "denyPermissions",
                                                                        Map.of("delete", true)
                                                                )
                                                        )
                                                )
                                        )
                                )
                        )
                )
        );
    }

    @Test
    void parsesNestedAttributes()
    {
        PactState state = compiler.compile(
                List.of(
                        Map.of(
                                "resources",
                                List.of(
                                        Map.of(
                                                "trino",
                                                Map.of(
                                                        "catalog", "iceberg",
                                                        "schema", "analytics"
                                                ),
                                                "access",
                                                List.of(
                                                        Map.of(
                                                                "users",
                                                                List.of("alice"),
                                                                "conditions",
                                                                List.of(
                                                                        "tenant = 42"
                                                                ),
                                                                "override",
                                                                false,
                                                                "dataMask",
                                                                Map.of(
                                                                        "type",
                                                                        "custom",
                                                                        "expression",
                                                                        "sha256(value)"
                                                                )
                                                        )
                                                )
                                        )
                                )
                        )
                )
        );

        Access access =
                state.accesses().iterator().next();

        assertEquals(
                new SetValue(
                        Set.of(
                                new StringValue("tenant = 42")
                        )
                ),
                access.attributes().get("conditions")
        );

        assertEquals(
                new BooleanValue(false),
                access.attributes().get("override")
        );

        assertEquals(
                new ObjectValue(
                        Map.of(
                                "type",
                                new StringValue("custom"),
                                "expression",
                                new StringValue("sha256(value)")
                        )
                ),
                access.attributes().get("dataMask")
        );
    }

    @Test
    void ignoresAccessWithoutUsers()
    {
        PactState state = compiler.compile(
                List.of(
                        Map.of(
                                "resources",
                                List.of(
                                        Map.of(
                                                "registry",
                                                Map.of(
                                                        "name", "repository-a"
                                                ),
                                                "access",
                                                List.of(
                                                        Map.of(
                                                                "permissions",
                                                                List.of("read")
                                                        )
                                                )
                                        )
                                )
                        )
                )
        );

        assertTrue(
                state.accesses().isEmpty()
        );
    }

    @Test
    void ignoresRegistryAccessWithoutPermissions()
    {
        PactState state = compiler.compile(
                List.of(
                        Map.of(
                                "resources",
                                List.of(
                                        Map.of(
                                                "registry",
                                                Map.of(
                                                        "name", "repository-a"
                                                ),
                                                "access",
                                                List.of(
                                                        Map.of(
                                                                "users",
                                                                List.of("alice")
                                                        )
                                                )
                                        )
                                )
                        )
                )
        );

        assertTrue(state.accesses().isEmpty());
    }

    @Test
    void deduplicatesUsersAndAccesses()
    {
        PactState state = compiler.compile(
                List.of(
                        Map.of(
                                "resources",
                                List.of(
                                        Map.of(
                                                "registry",
                                                Map.of(
                                                        "name", "repository-a"
                                                ),
                                                "access",
                                                List.of(
                                                        Map.of(
                                                                "users",
                                                                List.of(
                                                                        "alice",
                                                                        "alice"
                                                                ),
                                                                "permissions",
                                                                List.of("read")
                                                        ),
                                                        Map.of(
                                                                "users",
                                                                List.of("alice"),
                                                                "permissions",
                                                                List.of("read")
                                                        )
                                                )
                                        )
                                )
                        )
                )
        );

        assertEquals(
                1,
                state.accesses().size()
        );
    }

    @Test
    void rejectsMultipleServiceFields()
    {
        assertThrows(
                IllegalArgumentException.class,
                () -> compiler.compile(
                        List.of(
                                Map.of(
                                        "resources",
                                        List.of(
                                                Map.of(
                                                        "ozone",
                                                        Map.of(
                                                                "volume",
                                                                "data"
                                                        ),
                                                        "registry",
                                                        Map.of(
                                                                "name",
                                                                "repository-a"
                                                        ),
                                                        "access",
                                                        List.of()
                                                )
                                        )
                                )
                        )
                )
        );
    }

    @Test
    void expandsTargetListsAsCartesianProduct()
    {
        PactState state = compiler.compile(
                List.of(Map.of(
                        "resources",
                        List.of(Map.of(
                                "postgres",
                                Map.of(
                                        "database", List.of("sales", "archive"),
                                        "schema", List.of("public", "audit"),
                                        "table", "orders",
                                        "column", List.of("id", "email")
                                ),
                                "access",
                                List.of(Map.of(
                                        "users", List.of("alice", "bob"),
                                        "permissions", Map.of(
                                                "column", List.of("SELECT")
                                        )
                                ))
                        ))
                ))
        );

        Set<Map<String, String>> expectedTargets = new HashSet<>();
        for (String database : List.of("sales", "archive")) {
            for (String schema : List.of("public", "audit")) {
                for (String column : List.of("id", "email")) {
                    expectedTargets.add(Map.of(
                            "database", database,
                            "schema", schema,
                            "table", "orders",
                            "column", column
                    ));
                }
            }
        }
        assertEquals(16, state.accesses().size());
        assertEquals(
                expectedTargets,
                state.accesses().stream()
                        .map(access -> access.resource().target())
                        .collect(java.util.stream.Collectors.toSet())
        );
        assertEquals(
                Set.of("alice", "bob"),
                state.accesses().stream()
                        .map(Access::principal)
                        .collect(java.util.stream.Collectors.toSet())
        );
    }

    @Test
    void expandsRegistryNameList()
    {
        PactState state = compiler.compile(
                List.of(Map.of(
                        "resources",
                        List.of(Map.of(
                                "registry",
                                Map.of("name", List.of("repo-a", "repo-b")),
                                "access",
                                List.of(Map.of(
                                        "users", List.of("alice"),
                                        "permissions", List.of("read")
                                ))
                        ))
                ))
        );

        assertEquals(
                Set.of(
                        Map.of("repository", "repo-a"),
                        Map.of("repository", "repo-b")
                ),
                state.accesses().stream()
                        .map(access -> access.resource().target())
                        .collect(java.util.stream.Collectors.toSet())
        );
    }

    @Test
    void compilesTopLevelIdentityDeclarations() {
        PactState state = compiler.compile(List.of(Map.of(
                "resources", List.of(),
                "identities", List.of(
                        Map.of(
                                "backend", "analytics-db",
                                "name", "app",
                                "ensure", true,
                                "passwordSecretRef", Map.of(
                                        "name", "app-credentials",
                                        "key", "password"
                                )
                        ),
                        Map.of(
                                "backend", "analytics-db",
                                "name", "reporter"
                        )
                )
        )));

        assertEquals(
                Set.of(
                        new Identity(
                                "analytics-db",
                                "app",
                                true,
                                "app-credentials/password",
                                null,
                                null
                        ),
                        new Identity(
                                "analytics-db",
                                "reporter",
                                true,
                                null,
                                null,
                                null
                        )
                ),
                state.identities()
        );
        assertTrue(state.accesses().isEmpty());
    }

    @Test
    void expandsIdentityBackendsAndPreservesExplicitEnsureFalse() {
        var state = compiler.compile(List.of(Map.of("resources", List.of(), "identities", List.of(
                Map.of("backends", List.of("analytics", "search", "analytics"), "name", "app",
                        "passwordSecretRef", Map.of("name", "credentials", "key", "password")),
                Map.of("backend", "analytics", "name", "existing", "ensure", false)
        ))));
        assertEquals(Set.of(
                new Identity("analytics", "app", true, "credentials/password", null, null),
                new Identity("search", "app", true, "credentials/password", null, null),
                new Identity("analytics", "existing", false, null, null, null)
        ), state.identities());
    }

    @Test
    void compilesRoleMembershipsWithPresenceAndPreservesThemWhenRemovingCredentials() {
        Map<String, Object> identity = new java.util.HashMap<>(Map.of("backend", "analytics-db", "name", "app",
                "passwordSecretRef", Map.of("name", "credentials", "key", "password")));
        var spec = Map.of("resources", List.of(), "identities", List.of(identity));
        var absent = compiler.compile(List.of(spec)).identities().iterator().next();
        assertTrue(absent.roleMemberships().isEmpty());
        identity.put("roleMemberships", List.of());
        var empty = compiler.compile(List.of(spec)).identities().iterator().next();
        assertEquals(Set.of(), empty.roleMemberships().orElseThrow());
        assertFalse(absent.equals(empty));
        identity.put("roleMemberships", List.of(Map.of("role", "analysts"),
                Map.of("role", "auditors", "inherit", false, "set", true)));
        var explicit = compiler.compile(List.of(spec)).identities().iterator().next();
        assertEquals(Set.of(new io.github.pactproject.api.RoleMembership("analysts", true, false),
                new io.github.pactproject.api.RoleMembership("auditors", false, true)), explicit.roleMemberships().orElseThrow());
        assertEquals(explicit.roleMemberships(), explicit.withPassword("default/credentials/password", "7",
                new io.github.pactproject.api.SecretValue("fake-password")).withoutPassword().roleMemberships());

        for (var unsupported : List.of(List.of(Map.of("role", "analysts", "admin", true)),
                List.of(Map.of("role", "analysts", "set", "true")),
                List.of(Map.of("role", "analysts"), Map.of("role", "analysts", "set", true)),
                "analysts")) {
            identity.put("roleMemberships", unsupported);
            assertThrows(IllegalArgumentException.class, () -> compiler.compile(List.of(spec)));
        }
        identity.put("roleMemberships", null);
        assertThrows(IllegalArgumentException.class, () -> compiler.compile(List.of(spec)));
    }

    @Test
    void validatesTheOptionalPasswordSecretNamespaceAndReferencePath() {
        var spec = Map.of("resources", List.of(), "identities", List.of(Map.of(
                "backend", "analytics", "name", "app", "passwordSecretRef",
                Map.of("name", "credentials", "key", "password", "namespace", "secrets"))));
        assertEquals("secrets/credentials/password", compiler.compile(List.of(spec))
                .identities().iterator().next().passwordSource());
        for (var reference : List.of(
                Map.of("namespace", "../secrets", "name", "credentials", "key", "password"),
                Map.of("namespace", "", "name", "credentials", "key", "password"),
                Map.of("name", "../credentials", "key", "password"),
                Map.of("name", "credentials", "key", "secret/password"))) {
            var invalidSpec = Map.of("resources", List.of(), "identities", List.of(Map.of(
                    "backend", "analytics", "name", "app", "passwordSecretRef", reference)));
            assertThrows(IllegalArgumentException.class, () -> compiler.compile(List.of(invalidSpec)));
        }
    }

    @Test
    void rejectsInvalidIdentityBackendsAndConflictingExpandedDeclarations() {
        for (var declaration : List.of(
                Map.of("name", "app"),
                Map.of("backend", "analytics", "backends", List.of("search"), "name", "app"),
                Map.of("backends", List.of(), "name", "app"),
                Map.of("backends", "analytics", "name", "app"),
                Map.of("backends", List.of("analytics", " "), "name", "app"),
                Map.of("backends", List.of(7), "name", "app")
        )) {
            assertThrows(IllegalArgumentException.class, () -> compiler.compile(List.of(
                    Map.of("resources", List.of(), "identities", List.of(declaration)))));
        }
        assertThrows(IllegalArgumentException.class, () -> compiler.compile(List.of(Map.of(
                "resources", List.of(), "identities", List.of(
                        Map.of("backends", List.of("analytics", "search"), "name", "app"),
                        Map.of("backend", "search", "name", "app", "ensure", false)
                )))));
    }

    @Test
    void compilesTypedRegistryTargetAndGroupPrincipalWithConditions() {
        String id = "11111111-1111-1111-1111-111111111111";
        String group = "22222222-2222-2222-2222-222222222222";
        PactState state = compiler.compile(List.of(Map.of("resources", List.of(Map.of(
                "registry", Map.of("type", "project", "id", id),
                "access", List.of(Map.of(
                        "principals", List.of(group), "principal-type", "group",
                        "permissions", List.of("read"),
                        "allowed_cidrs", List.of("10.0.0.0/8")
                ))
        )))));
        Access access = state.accesses().iterator().next();
        assertEquals(group, access.principal());
        assertEquals(Map.of("type", "project", "id", id), access.resource().target());
        assertEquals(new StringValue("group"), access.attributes().get("principal-type"));
        assertEquals(new SetValue(Set.of(new StringValue("10.0.0.0/8"))), access.attributes().get("allowed_cidrs"));
    }

    @Test
    void preservesCustomBackendNameAndMixedUsersWithoutExplicitPrincipalTypes() {
        var state = compiler.compile(List.of(Map.of("resources", List.of(Map.of(
                "company-registry", Map.of("name", "repository-a"),
                "access", List.of(Map.of("users", List.of("alice", "svc-build"),
                        "permissions", List.of("read")))
        )))));
        assertEquals(Set.of("alice", "svc-build"), state.accesses().stream()
                .map(Access::principal).collect(java.util.stream.Collectors.toSet()));
        assertTrue(state.accesses().stream().allMatch(access ->
                access.resource().backendId().equals("company-registry")
                        && access.resource().target().equals(Map.of("name", "repository-a"))
                        && access.attributes().equals(Map.of("permissions",
                        new SetValue(Set.of(new StringValue("read")))))));
    }

    @Test
    void compilesNamedProjectAndQualifiedArtifactTargets() {
        var spec = Map.of("resources", List.of(
                Map.of("registry", Map.of("type", "project", "name", "payments"),
                        "access", List.of(Map.of("users", List.of("alice"), "permissions", List.of("read")))),
                Map.of("registry", Map.of("type", "artifact", "repository", "releases",
                                "path", "org/app.jar", "version", "stable"),
                        "access", List.of(Map.of("principals", List.of("readers"), "principal-type", "group",
                                "permissions", List.of("read"))))));
        var accesses = compiler.compile(List.of(spec)).accesses();
        assertEquals(2, accesses.size());
        assertTrue(accesses.stream().anyMatch(a -> a.resource().target().equals(Map.of("type", "project", "name", "payments"))));
        assertTrue(accesses.stream().anyMatch(a -> a.principal().equals("readers") && a.resource().target().equals(Map.of(
                "type", "artifact", "repository", "releases", "path", "org/app.jar", "version", "stable"))));
    }

    @Test
    void rejectsNestedRegistryConditions() {
        assertThrows(IllegalArgumentException.class, () -> compiler.compile(List.of(Map.of("resources", List.of(Map.of(
                "registry", Map.of("name", "repo-a"), "access", List.of(Map.of("users", List.of("alice"),
                        "permissions", List.of("read"), "conditions", Map.of("allowed_cidrs", List.of("10.0.0.0/8"))))))))));
    }

    @Test
    void rejectsAmbiguousRegistryTargetAndPrincipalFields() {
        assertThrows(IllegalArgumentException.class, () -> compiler.compile(List.of(Map.of(
                "resources", List.of(Map.of("registry", Map.of("name", "repo", "type", "artifact"),
                        "access", List.of()))))));
        assertThrows(IllegalArgumentException.class, () -> compiler.compile(List.of(Map.of(
                "resources", List.of(Map.of("registry", Map.of("name", "repo"), "access", List.of(Map.of(
                        "users", List.of("alice"), "principals", List.of("alice"),
                        "permissions", List.of("read")))))))));
    }

    @Test
    void rejectsEmptyAndNestedTargetLists()
    {
        assertThrows(
                IllegalArgumentException.class,
                () -> compiler.compile(
                        List.of(Map.of(
                                "resources",
                                List.of(Map.of(
                                        "postgres",
                                        Map.of("database", List.of()),
                                        "access",
                                        List.of()
                                ))
                        ))
                )
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> compiler.compile(
                        List.of(Map.of(
                                "resources",
                                List.of(Map.of(
                                        "postgres",
                                        Map.of("database", List.of(
                                                List.of("sales")
                                        )),
                                        "access",
                                        List.of()
                                ))
                        ))
                )
        );
    }
}
