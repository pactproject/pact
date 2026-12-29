package io.github.pactproject.kubernetes.controller;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.informers.ResourceEventHandler;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import io.github.pactproject.api.Access;
import io.github.pactproject.api.Identity;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.Resource;
import io.github.pactproject.api.SecretValue;
import io.github.pactproject.api.UnitStateProvider;
import io.github.pactproject.api.UnitStateProvider.PreviewStates;
import io.github.pactproject.api.UnitStateProvider.SourceResource;
import io.github.pactproject.api.exception.StateProviderException;
import io.github.pactproject.kubernetes.compile.DataAccessCompiler;
import io.github.pactproject.kubernetes.config.KubernetesConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class DataAccessController
        implements io.github.pactproject.api.StateProvider, AutoCloseable
{
    static final Logger log =
            LoggerFactory.getLogger(DataAccessController.class);

    private static final String LEGACY_FINALIZER_NAME = "data-access";
    final KubernetesClient client;
    final KubernetesConfig config;
    final ResourceDefinitionContext resourceContext;
    final DataAccessCompiler compiler;
    final String legacyFinalizer;
    final ScheduledExecutorService eventQueue =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "pact-dataaccess-events");
                thread.setDaemon(false);
                return thread;
            });
    SharedIndexInformer<GenericKubernetesResource> informer;
    ScheduledFuture<?> periodicReconciliation;
    private com.sun.net.httpserver.HttpServer health;
    private volatile boolean started;
    volatile boolean acceptingEvents = true;

    DataAccessController(
            KubernetesClient client,
            KubernetesConfig config,
            DataAccessCompiler compiler)
    {
        this.client = client;
        this.config = config;
        this.resourceContext = new ResourceDefinitionContext.Builder()
                .withGroup(config.group())
                .withVersion(config.version())
                .withPlural(config.plural())
                .withKind("DataAccess")
                .withNamespaced(true)
                .build();
        this.compiler = compiler;
        this.legacyFinalizer = config.group() + "/" + LEGACY_FINALIZER_NAME;
    }

    public static DataAccessController create(
            KubernetesClient client,
            KubernetesConfig config,
            DataAccessCompiler compiler)
    {
        return new DataAccessController(client, config, compiler);
    }

    @Override
    public PactState load()
            throws StateProviderException
    {
        try {
            return compileResources(
                    client.genericKubernetesResources(resourceContext)
                            .inAnyNamespace()
                            .list()
                            .getItems()
            );
        }
        catch (RuntimeException e) {
            throw new StateProviderException(
                    "Failed to load DataAccess resources from Kubernetes",
                    e
            );
        }
    }

    /**
     * Compiles a proposed DataAccess source without changing cluster state.
     * Upserts replace resources with the same namespace/name; deletes must be
     * explicit namespace/name pairs. Returned identity declarations are
     * secret-free, although referenced Secrets are read to validate them.
     */
    public PreviewStates preview(List<Path> upserts, List<String> deletes, Set<String> backendIds, Set<String> scopes)
            throws StateProviderException
    {
        try {
            var resources = indexResources(listResources());
            resources.values().removeIf(this::isDeleting);
            var proposed = new LinkedHashMap<ResourceKey, Object>();
            resources.forEach((key, resource) -> proposed.put(key, resource.getAdditionalProperties().get("spec")));
            Set<ResourceKey> edited = new HashSet<>();
            for (String deletion : deletes) {
                ResourceKey key = parseResourceKey(deletion);
                if (!edited.add(key)) {
                    throw new IllegalArgumentException("Duplicate DataAccess preview edit: " + key);
                }
                proposed.remove(key);
            }
            for (Path path : upserts) {
                Map<?, ?> manifest;
                try (var input = Files.newInputStream(path)) {
                    Object parsed;
                    try {
                        parsed = Serialization.unmarshal(input, Map.class);
                    }
                    catch (RuntimeException malformed) {
                        // YAML parser diagnostics may include source excerpts. Do
                        // not propagate them because manifests can contain sensitive data.
                        throw new IllegalArgumentException("Cannot parse preview DataAccess YAML: " + path);
                    }
                    if (!(parsed instanceof Map<?, ?> map)) {
                        throw new IllegalArgumentException("Preview input must be a DataAccess YAML object: " + path);
                    }
                    manifest = map;
                }
                validatePreviewManifest(manifest, path);
                Object metadataValue = manifest.get("metadata");
                if (!(metadataValue instanceof Map<?, ?> metadata)) {
                    throw new IllegalArgumentException("Preview DataAccess requires metadata.namespace and metadata.name: " + path);
                }
                String namespace = requiredText(metadata.get("namespace"), "metadata.namespace", path);
                String name = requiredText(metadata.get("name"), "metadata.name", path);
                ResourceKey key = new ResourceKey(namespace, name);
                if (!edited.add(key)) {
                    throw new IllegalArgumentException("Conflicting DataAccess preview edits for " + key);
                }
                proposed.put(key, manifest.get("spec"));
            }
            var compiled = new LinkedHashMap<ResourceKey, AppliedResource>();
            var secrets = new HashMap<String, Secret>();
            proposed.forEach((key, rawSpec) -> {
                var spec = requiredObject(rawSpec, "spec");
                var state = compiler.compileUnits(spec, backendIds, scopes);
                var resolved = resolveCredentials(state, key.namespace(), secrets);
                compiled.put(key, new AppliedResource(spec, resolved.withoutSecrets()));
            });
            List<SourceResource> sources = resources.entrySet().stream()
                    .map(entry -> new SourceResource(entry.getKey().namespace(), entry.getKey().name(),
                            entry.getValue().getMetadata().getResourceVersion()))
                    .toList();
            return new PreviewStates(aggregate(compiled), sources);
        }
        catch (Exception failure) {
            if (failure instanceof StateProviderException providerFailure) {
                throw providerFailure;
            }
            throw new StateProviderException("Failed to compile Kubernetes DataAccess preview", failure);
        }
    }

    ResourceKey parseResourceKey(String value)
    {
        if (value == null) throw new IllegalArgumentException("Preview delete must be namespace/name");
        int separator = value.indexOf('/');
        if (separator <= 0 || separator == value.length() - 1 || value.indexOf('/', separator + 1) >= 0) {
            throw new IllegalArgumentException("Preview delete must be namespace/name: " + value);
        }
        return new ResourceKey(value.substring(0, separator), value.substring(separator + 1));
    }

    String requiredText(Object value, String field, Path path)
    {
        if (!(value instanceof String text) || text.isBlank()) {
            throw new IllegalArgumentException("Preview DataAccess " + field + " must be non-empty: " + path);
        }
        return text;
    }

    void validatePreviewManifest(Map<?, ?> manifest, Path path)
    {
        if (!manifest.keySet().equals(Set.of("apiVersion", "kind", "metadata", "spec"))) {
            throw new IllegalArgumentException("Preview input must contain only apiVersion, kind, metadata, and spec: " + path);
        }
        String apiVersion = config.group() + "/" + config.version();
        if (!apiVersion.equals(manifest.get("apiVersion")) || !"DataAccess".equals(manifest.get("kind"))) {
            throw new IllegalArgumentException("Preview input must be a " + apiVersion + " DataAccess resource: " + path);
        }
    }

    public synchronized void startUnits(UnitStateProvider.Reconciler target) throws StateProviderException {
        if (started || !acceptingEvents) throw new StateProviderException("DataAccess controller is not available");
        var periodic = config.reconciliationBackends().orElse(target.backendIds());
        if (!target.backendIds().containsAll(periodic)
                || !target.backendIds().containsAll(target.resourceScopeBackends())) {
            throw new StateProviderException("Unknown backend in Kubernetes reconciliation configuration");
        }
        if (config.reconciliationIntervalMillis() > 0 && !periodic.equals(target.backendIds())) {
            throw new StateProviderException("PACT 14 reconciles all backends. Remove reconciliation-backends or disable the timer");
        }
        var events = new UnitEvents(target);
        try {
            informer = client.genericKubernetesResources(resourceContext).inAnyNamespace()
                    .inform(events, config.informerResyncMillis());
            awaitInformerSync();
            if (config.healthPort() != 0) startHealthServer();
            // Watch first, then LIST. Initial ADDs need no replay, even when the list is empty.
            eventQueue.submit(() -> {
                events.listening = true;
                events.reconcile();
            }).get();
            // After a final DELETE no remaining object can deliver a resync notification.
            eventQueue.scheduleWithFixedDelay(() -> {
                if (events.retry) events.run();
            }, config.informerResyncMillis(), config.informerResyncMillis(), TimeUnit.MILLISECONDS);
            eventQueue.scheduleWithFixedDelay(events::checkSecrets, config.secretCheckIntervalMillis(),
                    config.secretCheckIntervalMillis(), TimeUnit.MILLISECONDS);
            if (config.reconciliationIntervalMillis() > 0) {
                periodicReconciliation = eventQueue.scheduleWithFixedDelay(events::run,
                        config.reconciliationIntervalMillis(), config.reconciliationIntervalMillis(), TimeUnit.MILLISECONDS);
            }
            started = true;
        } catch (Exception failure) {
            stopHealthServer();
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            if (informer != null) informer.stop();
            eventQueue.shutdownNow();
            throw new StateProviderException("Failed to start DataAccess unit reconciliation", failure);
        }
    }

    // Serve probes independently of the serial queue, including during a long first pass.
    private void startHealthServer() throws java.io.IOException {
        health = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(config.healthPort()), 0);
        health.createContext("/", exchange -> {
            try (exchange) {
                boolean live = acceptingEvents && !eventQueue.isShutdown() && informer.isRunning();
                int status = switch (exchange.getRequestURI().getRawPath()) {
                    case "/startup", "/live" -> live ? 200 : 503;
                    case "/ready" -> live && started && informer.isWatching() ? 200 : 503;
                    default -> 404;
                };
                exchange.sendResponseHeaders("GET".equals(exchange.getRequestMethod()) ? status : 405, -1);
            }
        });
        health.start();
    }

    private void stopHealthServer() {
        if (health != null) {
            health.stop(0);
            health = null;
        }
    }

    private final class UnitEvents implements ResourceEventHandler<GenericKubernetesResource> {
        private final UnitStateProvider.Reconciler target;
        private final java.util.concurrent.atomic.AtomicBoolean queued = new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicLong revision = new java.util.concurrent.atomic.AtomicLong();
        private Map<ResourceKey, String> secretVersions = Map.of();
        private volatile boolean listening;
        private boolean retry;

        UnitEvents(UnitStateProvider.Reconciler target) { this.target = target; }

        private void signal() {
            if (!listening || !acceptingEvents || !queued.compareAndSet(false, true)) return;
            try {
                eventQueue.execute(() -> {
                    queued.set(false);
                    run();
                });
            } catch (java.util.concurrent.RejectedExecutionException stopped) {
                if (acceptingEvents) throw stopped;
            }
        }

        private void changed() {
            revision.incrementAndGet();
            signal();
        }

        // Named reads only. Never keep a Secret or its bytes between passes.
        private void checkSecrets() {
            if (retry || queued.get() || !acceptingEvents) return;
            try {
                for (var entry : secretVersions.entrySet()) {
                    var key = entry.getKey();
                    var secret = client.secrets().inNamespace(key.namespace()).withName(key.name()).get();
                    if (secret == null || !entry.getValue().equals(secret.getMetadata().getResourceVersion())) {
                        signal();
                        return;
                    }
                }
            } catch (RuntimeException failure) {
                log.warn("phase=secret_check result=failed exception={}", failure.getClass().getName());
                signal();
            }
        }

        private void reconcile() {
            long snapshot = revision.get();
            try {
                var pass = new UnitPass(DataAccessController.this, target,
                        () -> acceptingEvents && revision.get() == snapshot);
                retry = pass.run();
                secretVersions = pass.secretVersions();
            } catch (UnitStateProvider.Superseded cancelled) {
                log.debug("phase=unit_source result=superseded");
                signal();
            }
        }

        private void run() {
            if (!acceptingEvents || queued.get()) return;
            try {
                reconcile();
            } catch (RuntimeException failure) {
                retry = true;
                log.error("phase=unit_source result=failed exception={}", failure.getClass().getName());
            }
        }

        @Override public void onAdd(GenericKubernetesResource resource) { changed(); }
        @Override public void onDelete(GenericKubernetesResource resource, boolean unknown) { changed(); }
        @Override public void onUpdate(GenericKubernetesResource old, GenericKubernetesResource current) {
            if (isDeleting(old) != isDeleting(current)
                    || !java.util.Objects.equals(old.getMetadata().getUid(), current.getMetadata().getUid())
                    || !java.util.Objects.equals(old.getMetadata().getGeneration(), current.getMetadata().getGeneration())
                    || !java.util.Objects.equals(old.getAdditionalProperties().get("spec"), current.getAdditionalProperties().get("spec"))
                    || !finalizers(old).equals(finalizers(current))) changed();
        }
    }

    Map<ResourceKey, GenericKubernetesResource> unitResources() {
        var listed = indexResources(removeLegacyFinalizers(listResources()));
        for (var resource : listed.values()) {
            if (isBlank(resource.getMetadata().getUid())) throw new IllegalArgumentException("DataAccess has no UID");
        }
        return listed;
    }

    PactState compileUnitResource(GenericKubernetesResource resource, UnitStateProvider.Reconciler target) {
        return compiler.compileUnits(requiredObject(resource.getAdditionalProperties().get("spec"), "spec"),
                target.backendIds(), target.resourceScopeBackends());
    }

    boolean publishUnitStatus(ResourceKey key, GenericKubernetesResource expected,
                           Map<String, Set<String>> errors, Set<String> unchecked, boolean invalidSnapshot) {
        var previous = optionalObject(expected.getAdditionalProperties().get("status"), "status");
        var byBackend = new java.util.TreeMap<String, Map<?, ?>>();
        if (previous.get("errors") instanceof List<?> prior) {
            for (var item : prior) {
                if (item instanceof Map<?, ?> error && error.get("backend") instanceof String id
                        && (invalidSnapshot || unchecked.contains(id))) byBackend.put(id, error);
            }
        }
        errors.forEach((backend, messages) -> {
            var error = new LinkedHashMap<String, Object>();
            if (!backend.isEmpty()) error.put("backend", backend);
            error.put("message", String.join(" | ", messages));
            error.put("observedGeneration", generation(expected));
            byBackend.put(backend, error);
        });
        var desired = new LinkedHashMap<String, Object>();
        desired.put("errors", byBackend.isEmpty() ? null : List.copyOf(byBackend.values()));
        // Remove old phase indicators without destroying historical snapshots or foreign status fields.
        desired.put("phase", null);
        desired.put("lastError", null);
        desired.put("observedGeneration", null);
        return matchesStatus(previous, desired) || patchStatus(key, desired, expected);
    }

    List<GenericKubernetesResource> listResources()
    {
        var listed = client.genericKubernetesResources(resourceContext).inAnyNamespace().list();
        if (listed == null || listed.getItems() == null || listed.getMetadata() == null
                || !isBlank(listed.getMetadata().getContinue())
                || (listed.getMetadata().getRemainingItemCount() != null && listed.getMetadata().getRemainingItemCount() != 0)) {
            throw new IllegalArgumentException("Incomplete DataAccess catalog; refusing reconciliation");
        }
        return listed.getItems();
    }

    Map<ResourceKey, GenericKubernetesResource> indexResources(List<GenericKubernetesResource> resources)
    {
        Map<ResourceKey, GenericKubernetesResource> indexed = new LinkedHashMap<>();
        for (var resource : resources) {
            generation(resource);
            ResourceKey key = resourceKey(resource);
            if (indexed.putIfAbsent(key, resource) != null) {
                throw new IllegalArgumentException("Duplicate DataAccess in catalog: " + key);
            }
        }
        return indexed;
    }

    private PactState compileResources(
            List<GenericKubernetesResource> resources)
    {
        Map<ResourceKey, AppliedResource> compiledResources =
                new HashMap<>();
        for (GenericKubernetesResource resource : resources) {
            ResourceKey key = resourceKey(resource);
            compiledResources.put(key, compileResource(resource, key));
        }
        return aggregate(compiledResources);
    }

    AppliedResource compileResource(GenericKubernetesResource resource, ResourceKey key)
    {
        var spec = requiredObject(resource.getAdditionalProperties().get("spec"), "spec");
        return new AppliedResource(spec, resolveCredentials(compiler.compile(List.of(spec), Set.of()), key.namespace()));
    }

    void awaitInformerSync()
            throws InterruptedException
    {
        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(
                config.informerStartTimeoutSeconds()
        );
        while (!informer.hasSynced()) {
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException(
                        "Timed out waiting for DataAccess informer cache sync"
                );
            }
            Thread.sleep(10L);
        }
    }

    @Override
    public synchronized void close()
    {
        if (!acceptingEvents) {
            return;
        }
        acceptingEvents = false;
        stopHealthServer();
        if (periodicReconciliation != null) {
            periodicReconciliation.cancel(false);
        }
        eventQueue.shutdown();
        awaitQueueTermination();
        if (informer != null) {
            informer.stop();
        }
        client.close();
        log.info("Stopped DataAccess controller");
    }

    private void awaitQueueTermination()
    {
        boolean interrupted = false;
        while (!eventQueue.isTerminated()) {
            try {
                eventQueue.awaitTermination(1L, TimeUnit.DAYS);
            }
            catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    PactState aggregate(
            Map<ResourceKey, AppliedResource> resources)
    {
        Set<Access> accesses = new HashSet<>();
        Set<Identity> identities = new HashSet<>();
        Set<Resource> scopes = new HashSet<>();
        Map<IdentityKey, ResourceKey> identityOwners = new HashMap<>();

        resources.forEach((key, applied) -> {
            PactState state = applied.state();

            accesses.addAll(state.accesses());
            scopes.addAll(state.resourceScopes());

            for (Identity identity : state.identities()) {
                var identityKey = IdentityKey.of(identity);
                ResourceKey previousOwner = identityOwners.putIfAbsent(
                        identityKey,
                        key
                );
                if (previousOwner != null && !previousOwner.equals(key)) {
                    throw new IllegalArgumentException(
                            identityKey.conflictMessage()
                    );
                }
                identities.add(identity);
            }
        });

        return new PactState(accesses, identities, scopes);
    }

    PactState resolveCredentials(PactState state, String namespace) {
        return resolveCredentials(state, namespace, new HashMap<>());
    }

    PactState resolveCredentials(PactState state, String namespace, Map<String, Secret> secrets)
    {
        if (state.identities().isEmpty()) return state;
        Set<Identity> identities = new HashSet<>();
        for (Identity identity : state.identities()) {
            identities.add(identity.passwordSource() == null ? identity : resolveCredential(identity, namespace, secrets));
        }
        return new PactState(state.accesses(), identities, state.resourceScopes());
    }

    Identity resolveCredential(Identity identity, String namespace, Map<String, Secret> secrets)
    {
        String source = qualifiedSecretSource(namespace, identity.passwordSource());
        String[] parts = source.split("/", -1);
        String secretNamespace = parts[0];
        String secretName = parts[1];
        String secretKey = parts[2];
        Secret secret;
        try {
            secret = secrets.computeIfAbsent(secretNamespace + "/" + secretName, ignored -> client.secrets()
                    .inNamespace(secretNamespace).withName(secretName).get());
        } catch (KubernetesClientException failure) {
            throw new IllegalArgumentException("Cannot read password Secret '" + secretName
                    + "' in namespace '" + secretNamespace + "' (status " + failure.getCode() + ")");
        }
        if (secret == null) {
            throw new IllegalArgumentException("Password Secret '" + secretName
                    + "' does not exist in namespace '" + secretNamespace + "'");
        }
        var metadata = secret.getMetadata();
        if (!namespace.equals(secretNamespace)) {
            String annotation = config.group() + "/password-secret-from";
            var annotations = metadata == null ? null : metadata.getAnnotations();
            var allowed = annotations == null ? null : annotations.get(annotation);
            if (allowed == null || Arrays.stream(allowed.split(",")).map(String::strip).noneMatch(namespace::equals)) {
                throw new IllegalArgumentException("Password Secret '" + secretName + "' in namespace '"
                        + secretNamespace + "' does not allow DataAccess references from namespace '" + namespace + "'");
            }
        }
        String encoded = secret.getData() == null ? null : secret.getData().get(secretKey);
        if (encoded == null) {
            throw new IllegalArgumentException("Password Secret '" + secretName + "' has no key '" + secretKey + "'");
        }
        String version = metadata == null ? null : metadata.getResourceVersion();
        if (isBlank(version)) {
            throw new IllegalArgumentException("Password Secret '" + secretName + "' has no resourceVersion");
        }
        return identity.withPassword(source, version, new SecretValue(decodeSecret(encoded, secretName, secretKey)));
    }

    private String decodeSecret(
            String encoded,
            String secretName,
            String secretKey)
    {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encoded);
        }
        catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Password Secret '" + secretName
                            + "' key '" + secretKey + "' is not valid base64"
            );
        }
        try {
            String value = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            if (value.isEmpty()) {
                throw new IllegalArgumentException(
                        "Password Secret '" + secretName
                                + "' key '" + secretKey + "' must not be empty"
                );
            }
            return value;
        }
        catch (CharacterCodingException e) {
            throw new IllegalArgumentException(
                    "Password Secret '" + secretName
                            + "' key '" + secretKey
                            + "' must contain UTF-8 text"
            );
        }
        finally {
            java.util.Arrays.fill(bytes, (byte) 0);
        }
    }

    String qualifiedSecretSource(String namespace, String source)
    {
        if (source == null) {
            return null;
        }
        int first = source.indexOf('/');
        return first == source.lastIndexOf('/') ? namespace + "/" + source : source;
    }

    boolean patchStatus(
            ResourceKey key,
            Map<String, Object> desiredStatus,
            GenericKubernetesResource expected)
    {
        List<Long> retryDelays = config.statusRetryDelaysMillis();
        for (int attempt = 0; attempt <= retryDelays.size(); attempt++) {
            try {
                GenericKubernetesResource current = resource(key).get();
                if (current == null) {
                    return true;
                }
                if (expected != null && (!java.util.Objects.equals(current.getMetadata().getUid(), expected.getMetadata().getUid())
                        || generation(current) != generation(expected))) {
                    return true;
                }
                Map<String, ?> currentStatus = optionalObject(
                        current.getAdditionalProperties().get("status"),
                        "status"
                );
                if (matchesStatus(currentStatus, desiredStatus)) {
                    return true;
                }

                Map<String, Object> nextStatus = new LinkedHashMap<>(currentStatus);
                desiredStatus.forEach((field, value) -> {
                    // Preserve JSON merge's existing null-as-removal contract.
                    if (value == null) nextStatus.remove(field);
                    else nextStatus.put(field, value);
                });
                // Replace error arrays exactly, preserve unknown status
                // fields, and reject a concurrent source/status replacement.
                String patch = io.fabric8.kubernetes.client.utils.Serialization.asJson(List.of(
                        Map.of("op", "replace", "path", "/metadata/resourceVersion",
                                "value", current.getMetadata().getResourceVersion()),
                        Map.of("op", "add", "path", "/status", "value", nextStatus)));
                resource(key).subresource("status").patch(PatchContext.of(PatchType.JSON), patch);
                return true;
            }
            catch (RuntimeException e) {
                if (attempt == retryDelays.size()) {
                    log.error(
                            "Failed to patch DataAccess status for {}/{} after retries",
                            key.namespace(),
                            key.name(),
                            e
                    );
                    return false;
                }
                try {
                    Thread.sleep(retryDelays.get(attempt));
                }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    log.error(
                            "Interrupted while retrying DataAccess status patch for {}/{}",
                            key.namespace(),
                            key.name(),
                            interrupted
                    );
                    return false;
                }
            }
        }
        return false;
    }

    boolean matchesStatus(Map<?, ?> current, Map<String, Object> desired)
    {
        return desired.entrySet().stream().allMatch(entry -> sameJsonValue(current.get(entry.getKey()), entry.getValue()));
    }

    private static boolean sameJsonValue(Object left, Object right)
    {
        if (java.util.Objects.equals(left, right)) {
            return true;
        }
        // Untyped API responses can deserialize a generation as Integer, while metadata uses Long.
        if (left instanceof Number a && right instanceof Number b) {
            return new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString())) == 0;
        }
        if (left instanceof Map<?, ?> a && right instanceof Map<?, ?> b) {
            return a.keySet().equals(b.keySet())
                    && a.entrySet().stream().allMatch(entry -> sameJsonValue(entry.getValue(), b.get(entry.getKey())));
        }
        if (left instanceof List<?> a && right instanceof List<?> b && a.size() == b.size()) {
            for (int i = 0; i < a.size(); i++) {
                if (!sameJsonValue(a.get(i), b.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    List<GenericKubernetesResource> removeLegacyFinalizers(List<GenericKubernetesResource> resources)
    {
        boolean relist = false;
        for (var resource : resources) {
            if (removeLegacyFinalizer(resourceKey(resource), resource)) {
                relist = true;
            }
        }
        return relist ? listResources() : resources;
    }

    boolean removeLegacyFinalizer(ResourceKey key, GenericKubernetesResource observed)
    {
        if (!finalizers(observed).contains(legacyFinalizer)) {
            return false;
        }
        String uid = observed.getMetadata().getUid();
        var target = resource(key);
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                var current = target.get();
                if (current == null || uid == null || !uid.equals(current.getMetadata().getUid())) {
                    return true;
                }
                List<String> remaining = finalizers(current);
                if (!remaining.removeIf(legacyFinalizer::equals)) {
                    return true;
                }
                String version = current.getMetadata().getResourceVersion();
                if (version == null || version.isBlank()) {
                    log.warn("Cannot remove legacy DataAccess finalizer from {}/{} without a resource version",
                            key.namespace(), key.name());
                    return false;
                }
                // Reject concurrent changes to the finalizer list or object UID.
                String patch = io.fabric8.kubernetes.client.utils.Serialization.asJson(List.of(
                        Map.of("op", "test", "path", "/metadata/uid", "value", uid),
                        Map.of("op", "replace", "path", "/metadata/resourceVersion", "value", version),
                        Map.of("op", "replace", "path", "/metadata/finalizers", "value", remaining)));
                target.patch(PatchContext.of(PatchType.JSON), patch);
                log.debug("Removed legacy DataAccess finalizer from {}/{}", key.namespace(), key.name());
                return true;
            } catch (KubernetesClientException failure) {
                if (failure.getCode() == 404) {
                    return true;
                }
                if (failure.getCode() != 409 || attempt == 2) {
                    log.warn("Failed to remove legacy DataAccess finalizer from {}/{}",
                            key.namespace(), key.name(), failure);
                    return false;
                }
            }
        }
        return false;
    }

    io.fabric8.kubernetes.client.dsl.Resource<GenericKubernetesResource> resource(
            ResourceKey key)
    {
        return client.genericKubernetesResources(resourceContext)
                .inNamespace(key.namespace())
                .withName(key.name());
    }

    ResourceKey resourceKey(GenericKubernetesResource resource)
    {
        if (resource.getMetadata() == null
                || isBlank(resource.getMetadata().getName())
                || isBlank(resource.getMetadata().getNamespace())) {
            throw new IllegalArgumentException(
                    "DataAccess metadata.name and metadata.namespace are required"
            );
        }
        return new ResourceKey(
                resource.getMetadata().getNamespace(),
                resource.getMetadata().getName()
        );
    }

    long generation(GenericKubernetesResource resource)
    {
        Long generation = resource.getMetadata() == null
                ? null
                : resource.getMetadata().getGeneration();
        if (generation == null || generation < 1L) {
            throw new IllegalArgumentException(
                    "DataAccess metadata.generation must be a positive integer"
            );
        }
        return generation;
    }

    boolean isDeleting(GenericKubernetesResource resource)
    {
        return resource.getMetadata() != null
                && resource.getMetadata().getDeletionTimestamp() != null;
    }

    List<String> finalizers(GenericKubernetesResource resource)
    {
        List<String> result = new ArrayList<>();
        if (resource.getMetadata() != null
                && resource.getMetadata().getFinalizers() != null) {
            result.addAll(resource.getMetadata().getFinalizers());
        }
        return result;
    }

    Map<String, ?> requiredObject(Object value, String field)
    {
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(
                    "DataAccess " + field + " must be an object"
            );
        }
        return stringKeyedMap(map, field);
    }

    Map<String, ?> optionalObject(Object value, String field)
    {
        if (value == null) {
            return Map.of();
        }
        return requiredObject(value, field);
    }

    private Map<String, ?> stringKeyedMap(
            Map<?, ?> map,
            String field)
    {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException(
                        "DataAccess " + field + " keys must be strings"
                );
            }
            result.put(key, entry.getValue());
        }
        return java.util.Collections.unmodifiableMap(result);
    }

    boolean isBlank(String value)
    {
        return value == null || value.isBlank();
    }

    record ResourceKey(String namespace, String name)
    {
    }

    record AppliedResource(
            Map<String, ?> spec,
            PactState state)
    {
    }

    record IdentityKey(String backend, String principal)
    {
        static IdentityKey of(Identity identity) {
            return new IdentityKey(identity.backendId(), identity.principal());
        }

        String conflictMessage() {
            return "Identity '" + principal + "' for backend '" + backend + "' must be declared by only one DataAccess";
        }
    }

}
