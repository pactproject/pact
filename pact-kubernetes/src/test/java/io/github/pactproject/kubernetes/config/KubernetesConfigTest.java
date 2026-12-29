package io.github.pactproject.kubernetes.config;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class KubernetesConfigTest
{
    @Test
    void healthPortIsOptInAndValidated() {
        assertEquals(0, KubernetesConfig.from(Map.of()).healthPort());
        assertEquals(8081, KubernetesConfig.from(Map.of("health-port", "8081")).healthPort());
        for (String value : List.of("-1", "65536", "abc")) {
            assertThrows(IllegalArgumentException.class, () -> KubernetesConfig.from(Map.of("health-port", value)));
        }
    }

    @Test
    void parsesPeriodicBackendIdsAndDistinguishesOmittedFromEmpty()
    {
        assertEquals(Optional.empty(), KubernetesConfig.from(Map.of()).reconciliationBackends());
        assertEquals(Optional.of(Set.of()), KubernetesConfig.from(Map.of(
                "reconciliation-backends", "")).reconciliationBackends());
        assertEquals(Optional.of(Set.of("orders-primary", "auditDb")), KubernetesConfig.from(Map.of(
                "reconciliation-backends", "orders-primary, auditDb")).reconciliationBackends());
        for (String value : List.of("a,a", "a,", ",b", "a,,b")) {
            assertThrows(IllegalArgumentException.class, () -> KubernetesConfig.from(
                    Map.of("reconciliation-backends", value)));
        }
    }

    @Test
    void periodicReconciliationIsOptInAndRejectsInvalidIntervals()
    {
        assertEquals(0L, KubernetesConfig.from(Map.of()).reconciliationIntervalMillis());
        assertEquals(0L, KubernetesConfig.from(Map.of("reconciliation-interval-millis", "0")).reconciliationIntervalMillis());
        assertEquals(300_000L, KubernetesConfig.from(Map.of("reconciliation-interval-millis", "300000")).reconciliationIntervalMillis());
        for (String value : List.of("-1", "", "1.5", "300ms", "9223372036854775808")) {
            assertThrows(IllegalArgumentException.class, () -> KubernetesConfig.from(Map.of("reconciliation-interval-millis", value)));
        }
    }
    @Test
    void secretPollingHasItsOwnPositiveInterval() {
        assertEquals(30000L, KubernetesConfig.from(Map.of()).secretCheckIntervalMillis());
        assertEquals(250L, KubernetesConfig.from(Map.of("secret-check-interval-millis", "250")).secretCheckIntervalMillis());
        assertThrows(IllegalArgumentException.class, () -> KubernetesConfig.from(Map.of("secret-check-interval-millis", "0")));
    }

    @Test
    void rejectsRemovedFinalizerSetting()
    {
        for (String value : List.of("true", "false")) {
            assertThrows(IllegalArgumentException.class,
                    () -> KubernetesConfig.from(Map.of("finalizers-enabled", value)));
        }
    }

    @Test
    void readsConfiguredResourceCoordinates()
    {
        assertEquals(
                new KubernetesConfig(
                        "pact.example.org",
                        "v2",
                        "dataaccesses"
                ),
                KubernetesConfig.from(
                        Map.of(
                                "group", "pact.example.org",
                                "version", "v2",
                                "plural", "dataaccesses"
                        )
                )
        );
    }

    @Test
    void rejectsUnknownConfigurationKeys()
    {
        assertThrows(
                IllegalArgumentException.class,
                () -> KubernetesConfig.from(
                        Map.of("namespace", "default")
                )
        );
    }

    @Test
    void rejectsBlankCoordinates()
    {
        assertThrows(
                IllegalArgumentException.class,
                () -> new KubernetesConfig(
                        "com.example.ru",
                        " ",
                        "dataaccesses"
                )
        );
    }

    @Test
    void readsControllerTimingSettings()
    {
        assertEquals(
                new KubernetesConfig(
                        "com.example.ru",
                        "v1",
                        "dataaccesses",
                        1_000L,
                        45L,
                        List.of(50L, 100L)
                ),
                KubernetesConfig.from(Map.of(
                        "informer-resync-millis", "1000",
                        "informer-start-timeout-seconds", "45",
                        "status-retry-delays-millis", "50, 100"
                ))
        );
    }

    @Test
    void rejectsInvalidControllerTimingSettings()
    {
        assertThrows(
                IllegalArgumentException.class,
                () -> KubernetesConfig.from(
                        Map.of("informer-resync-millis", "0")
                )
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> KubernetesConfig.from(
                        Map.of("status-retry-delays-millis", "100,nope")
                )
        );
    }
}
