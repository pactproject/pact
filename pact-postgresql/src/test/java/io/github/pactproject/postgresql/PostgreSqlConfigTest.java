package io.github.pactproject.postgresql;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PostgreSqlConfigTest {
    @org.junit.jupiter.api.Test
    void retainsConnectionDetailsButMasksPasswordsInDiagnosticConfiguration() {
        var config = new PostgreSqlConfig("jdbc:postgresql://host/analytics?password=uri-secret", "sync", "hidden-password");
        var text = config.toString();
        org.junit.jupiter.api.Assertions.assertFalse(text.contains("hidden-password") || text.contains("uri-secret"));
        org.junit.jupiter.api.Assertions.assertTrue(text.contains("analytics") && text.contains("sync"));
    }

    @org.junit.jupiter.api.Test
    void discoversRegisteredBackendFactory() {
        var factory = java.util.ServiceLoader.load(io.github.pactproject.api.BackendFactory.class)
                .stream().filter(provider -> provider.type().equals(PostgreSqlBackendFactory.class))
                .findFirst().orElseThrow().get();
        org.junit.jupiter.api.Assertions.assertEquals("postgresql", factory.type());
    }

    @Test
    void readsRequiredConnectionSettings() {
        PostgreSqlConfig config = PostgreSqlConfig.from(Map.of(
                "jdbc-url", "jdbc:postgresql://localhost:5432/postgres",
                "username", "pact_grant_manager",
                "password", "secret"
        ));
        assertEquals("pact_grant_manager", config.username());
        assertEquals(
                PostgreSqlReconciliationMode.AUTHORITATIVE,
                config.reconciliationMode()
        );
        assertEquals(PostgreSqlReconciliationMode.AUTHORITATIVE,
                new PostgreSqlConfig("jdbc:postgresql://localhost/postgres", "pact", "secret").reconciliationMode());
    }

    @Test
    void rejectsRemovedReconciliationModeForEveryValue() {
        for (String mode : Set.of("grantor", "authoritative", "")) {
            var failure = assertThrows(IllegalArgumentException.class, () -> PostgreSqlConfig.from(Map.of(
                    "jdbc-url", "jdbc:postgresql://localhost/postgres", "username", "pact",
                    "password", "secret", "reconciliation-mode", mode)));
            org.junit.jupiter.api.Assertions.assertTrue(failure.getMessage().contains("reconciliation-mode"));
        }
    }

    @Test
    void distinguishesAnOmittedMembershipAllowlistFromAnEmptyOneAndUsesExactNames() {
        var settings = new java.util.HashMap<>(Map.of("jdbc-url", "jdbc:postgresql://localhost/postgres",
                "username", "pact", "password", "secret"));
        assertEquals(Optional.empty(), PostgreSqlConfig.from(settings).roleMembershipAllowlist());
        settings.put("role-membership-allowlist", "");
        assertEquals(Optional.of(Set.of()), PostgreSqlConfig.from(settings).roleMembershipAllowlist());
        settings.put("role-membership-allowlist", "readers\nAnalytics, west\n");
        assertEquals(Optional.of(Set.of("readers", "Analytics, west")), PostgreSqlConfig.from(settings).roleMembershipAllowlist());
        settings.put("reconciliation-mode", "grantor");
        assertThrows(IllegalArgumentException.class, () -> PostgreSqlConfig.from(settings));
    }

    @Test
    void rejectsMissingOrUnsupportedSettings() {
        assertThrows(
                IllegalArgumentException.class,
                () -> PostgreSqlConfig.from(Map.of(
                        "jdbc-url", "jdbc:postgresql://localhost/postgres",
                        "username", "pact"
                ))
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> PostgreSqlConfig.from(Map.of(
                        "jdbc-url", "jdbc:postgresql://localhost/postgres",
                        "username", "pact",
                        "password", "secret",
                        "ssl-mode", "require"
                ))
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> PostgreSqlConfig.from(Map.of(
                        "jdbc-url", "jdbc:postgresql://localhost/postgres",
                        "username", "pact",
                        "password", "secret",
                        "reconciliation-mode", "unknown"
                ))
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> PostgreSqlConfig.from(Map.of(
                        "jdbc-url", "jdbc:postgresql://localhost/postgres",
                        "username", "pact",
                        "password", "secret",
                        "preserve-default-public-privileges", "true"
                ))
        );
    }
}
