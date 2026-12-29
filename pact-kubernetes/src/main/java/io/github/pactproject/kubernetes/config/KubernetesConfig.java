package io.github.pactproject.kubernetes.config;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

public record KubernetesConfig(
        String group,
        String version,
        String plural,
        long informerResyncMillis,
        long informerStartTimeoutSeconds,
        List<Long> statusRetryDelaysMillis,
        long reconciliationIntervalMillis,
        Optional<Set<String>> reconciliationBackends,
        long secretCheckIntervalMillis,
        int healthPort)
{
    private static final long DEFAULT_SECRET_CHECK_MILLIS = 30_000L;
    public static final String RECONCILIATION_BACKENDS = "reconciliation-backends";
    private static final long DEFAULT_INFORMER_RESYNC_MILLIS = 5_000L;
    private static final long DEFAULT_INFORMER_START_TIMEOUT_SECONDS = 30L;
    private static final List<Long> DEFAULT_STATUS_RETRY_DELAYS_MILLIS =
            List.of(100L, 200L, 400L);
    private static final Set<String> SUPPORTED_KEYS =
            Set.of(
                    "group",
                    "version",
                    "plural",
                    "informer-resync-millis",
                    "health-port",
                    "secret-check-interval-millis",
                    "informer-start-timeout-seconds",
                    "status-retry-delays-millis",
                    "reconciliation-interval-millis",
                    RECONCILIATION_BACKENDS
            );

    public KubernetesConfig
    {
        requireValue(group, "group");
        requireValue(version, "version");
        requireValue(plural, "plural");
        if (healthPort < 0 || healthPort > 65535) {
            throw new IllegalArgumentException("Kubernetes health-port must be between 0 and 65535");
        }
        requirePositive(secretCheckIntervalMillis, "secret-check-interval-millis");
        requirePositive(informerResyncMillis, "informer-resync-millis");
        if (reconciliationIntervalMillis < 0) {
            throw new IllegalArgumentException("Kubernetes config 'reconciliation-interval-millis' must be zero or positive");
        }
        reconciliationBackends = reconciliationBackends.map(Set::copyOf);
        requirePositive(
                informerStartTimeoutSeconds,
                "informer-start-timeout-seconds"
        );
        statusRetryDelaysMillis = List.copyOf(statusRetryDelaysMillis);
        if (statusRetryDelaysMillis.stream().anyMatch(delay -> delay <= 0)) {
            throw new IllegalArgumentException(
                    "Kubernetes config 'status-retry-delays-millis' "
                            + "must contain only positive integers"
            );
        }
    }

    public KubernetesConfig(String group, String version, String plural, long informerResyncMillis,
                            long informerStartTimeoutSeconds, List<Long> statusRetryDelaysMillis,
                            long reconciliationIntervalMillis, Optional<Set<String>> reconciliationBackends) {
        this(group, version, plural, informerResyncMillis, informerStartTimeoutSeconds, statusRetryDelaysMillis,
                reconciliationIntervalMillis, reconciliationBackends, DEFAULT_SECRET_CHECK_MILLIS, 0);
    }

    public KubernetesConfig(
            String group,
            String version,
            String plural,
            long informerResyncMillis,
            long informerStartTimeoutSeconds,
            List<Long> statusRetryDelaysMillis,
            long reconciliationIntervalMillis)
    {
        this(group, version, plural, informerResyncMillis,
                informerStartTimeoutSeconds, statusRetryDelaysMillis, reconciliationIntervalMillis, Optional.empty());
    }

    public KubernetesConfig(
            String group,
            String version,
            String plural,
            long informerResyncMillis,
            long informerStartTimeoutSeconds,
            List<Long> statusRetryDelaysMillis)
    {
        this(group, version, plural, informerResyncMillis,
                informerStartTimeoutSeconds, statusRetryDelaysMillis, 0L);
    }

    public KubernetesConfig(
            String group,
            String version,
            String plural)
    {
        this(
                group,
                version,
                plural,
                DEFAULT_INFORMER_RESYNC_MILLIS,
                DEFAULT_INFORMER_START_TIMEOUT_SECONDS,
                DEFAULT_STATUS_RETRY_DELAYS_MILLIS
        );
    }

    public static KubernetesConfig from(
            Map<String, String> config)
    {
        if (!SUPPORTED_KEYS.containsAll(config.keySet())) {
            Set<String> unsupported = new java.util.HashSet<>(
                    config.keySet()
            );
            unsupported.removeAll(SUPPORTED_KEYS);
            throw new IllegalArgumentException(
                    "Unsupported Kubernetes config key(s): "
                            + unsupported
            );
        }

        return new KubernetesConfig(
                configuredValue(
                        config,
                        "group",
                        "DATA_ACCESS_GROUP",
                        "com.example.ru"
                ),
                configuredValue(
                        config,
                        "version",
                        "DATA_ACCESS_VERSION",
                        "v1"
                ),
                configuredValue(
                        config,
                        "plural",
                        "DATA_ACCESS_PLURAL",
                        "dataaccesses"
                ),
                configuredLong(
                        config,
                        "informer-resync-millis",
                        DEFAULT_INFORMER_RESYNC_MILLIS
                ),
                configuredLong(
                        config,
                        "informer-start-timeout-seconds",
                        DEFAULT_INFORMER_START_TIMEOUT_SECONDS
                ),
                configuredLongList(
                        config,
                        "status-retry-delays-millis",
                        DEFAULT_STATUS_RETRY_DELAYS_MILLIS
                ),
                configuredLong(config, "reconciliation-interval-millis", 0L),
                Optional.ofNullable(config.get(RECONCILIATION_BACKENDS)).map(KubernetesConfig::parseBackendIds),
                configuredLong(config, "secret-check-interval-millis", DEFAULT_SECRET_CHECK_MILLIS),
                Integer.parseInt(config.getOrDefault("health-port", "0"))
        );
    }

    private static Set<String> parseBackendIds(String value)
    {
        if (value.isBlank()) return Set.of();
        var ids = new TreeSet<String>();
        for (String token : value.split(",", -1)) {
            String id = token.strip();
            if (id.isEmpty() || !ids.add(id)) {
                throw new IllegalArgumentException("Kubernetes config '" + RECONCILIATION_BACKENDS
                        + "' must contain distinct, non-blank backend IDs");
            }
        }
        return ids;
    }

    private static String configuredValue(
            Map<String, String> config,
            String key,
            String environmentVariable,
            String defaultValue)
    {
        String configured = config.get(key);
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        String environmentValue = System.getenv(environmentVariable);
        return environmentValue == null || environmentValue.isBlank()
                ? defaultValue
                : environmentValue;
    }

    private static void requireValue(String value, String key)
    {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(
                    "Kubernetes config '" + key + "' must not be blank"
            );
        }
    }

    private static long configuredLong(
            Map<String, String> config,
            String key,
            long defaultValue)
    {
        String value = config.get(key);
        if (value == null) {
            return defaultValue;
        }
        try {
            return Long.parseLong(value);
        }
        catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Kubernetes config '" + key + "' must be an integer",
                    e
            );
        }
    }

    private static List<Long> configuredLongList(
            Map<String, String> config,
            String key,
            List<Long> defaultValue)
    {
        String value = config.get(key);
        if (value == null) {
            return defaultValue;
        }
        try {
            return java.util.Arrays.stream(value.split(",", -1))
                    .map(String::trim)
                    .map(Long::parseLong)
                    .toList();
        }
        catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "Kubernetes config '" + key
                            + "' must be a comma-separated list of integers",
                    e
            );
        }
    }

    private static void requirePositive(long value, String key)
    {
        if (value <= 0) {
            throw new IllegalArgumentException(
                    "Kubernetes config '" + key
                            + "' must be a positive integer"
            );
        }
    }
}
