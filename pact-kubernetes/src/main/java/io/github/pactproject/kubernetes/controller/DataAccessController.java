package io.github.pactproject.kubernetes.controller;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.informers.ResourceEventHandler;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import io.github.pactproject.api.Access;
import io.github.pactproject.api.Identity;
import io.github.pactproject.api.ManagedStateProvider;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.SecretValue;
import io.github.pactproject.api.StateReconciler;
import io.github.pactproject.api.exception.InvalidAccessException;
import io.github.pactproject.api.exception.StateProviderException;
import io.github.pactproject.api.exception.StateReconciliationException;
import io.github.pactproject.kubernetes.compile.DataAccessCompiler;
import io.github.pactproject.kubernetes.config.KubernetesConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class DataAccessController
        implements ManagedStateProvider
{
    private static final Logger log =
            LoggerFactory.getLogger(DataAccessController.class);

    private static final String FINALIZER_NAME = "data-access";
    private final KubernetesClient client;
    private final KubernetesConfig config;
    private final ResourceDefinitionContext resourceContext;
    private final DataAccessCompiler compiler;
    private final String finalizer;
    private final ScheduledExecutorService eventQueue =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "pact-dataaccess-events");
                thread.setDaemon(false);
                return thread;
            });
    private final Map<ResourceKey, AppliedResource> appliedResources =
            new HashMap<>();

    private StateReconciler reconciler;
    private SharedIndexInformer<GenericKubernetesResource> informer;
    private ScheduledFuture<?> periodicReconciliation;
    private boolean started;
    private boolean acceptingEvents = true;

    private DataAccessController(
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
        this.finalizer = config.group() + "/" + FINALIZER_NAME;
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

    @Override
    public synchronized void start(StateReconciler reconciler)
            throws StateProviderException
    {
        if (started) {
            throw new StateProviderException(
                    "DataAccess controller has already been started"
            );
        }
        this.reconciler = reconciler;

        try {
            List<GenericKubernetesResource> resources = listResources();
            if (!config.finalizersEnabled()) {
                // Opting out must also unblock existing deletions when backend
                // cleanup or startup validation cannot succeed.
                for (GenericKubernetesResource resource : resources) {
                    removeFinalizer(resourceKey(resource));
                }
            }
            restoreAppliedResources(resources);
            reconciler.restoreAppliedState(aggregateAppliedState());
            reconcileSource(resources, false);

            informer = client.genericKubernetesResources(resourceContext)
                    .inAnyNamespace()
                    .inform(
                            new DataAccessEventHandler(),
                            config.informerResyncMillis()
                    );
            long syncStartNanos = System.nanoTime();
            awaitInformerSync();
            started = true;
            if (config.reconciliationIntervalMillis() > 0) {
                periodicReconciliation = eventQueue.scheduleWithFixedDelay(
                        this::reconcilePeriodic, config.reconciliationIntervalMillis(),
                        config.reconciliationIntervalMillis(), TimeUnit.MILLISECONDS);
                log.info("Periodic DataAccess reconciliation enabled interval_ms={}",
                        config.reconciliationIntervalMillis());
            }
            log.info(
                    "Started DataAccess informer for {}/{}; restored applied state "
                            + "for {}/{} resource(s), informer sync took {} ms",
                    config.group(),
                    config.plural(),
                    appliedResources.size(),
                    resources.size(),
                    TimeUnit.NANOSECONDS.toMillis(
                            System.nanoTime() - syncStartNanos
                    )
            );
        }
        catch (Exception e) {
            if (informer != null) {
                informer.stop();
            }
            eventQueue.shutdownNow();
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new StateProviderException(
                    "Failed to start DataAccess controller",
                    e
            );
        }
    }

    private void restoreAppliedResources(
            List<GenericKubernetesResource> resources)
    {
        Map<ResourceKey, AppliedResource> restored = new HashMap<>();
        for (GenericKubernetesResource resource : resources) {
            ResourceKey key = resourceKey(resource);
            Map<String, ?> status = optionalObject(
                    resource.getAdditionalProperties().get("status"),
                    "status"
            );
            Object lastAppliedSpec = status.get("lastAppliedSpec");
            if (lastAppliedSpec == null) {
                continue;
            }
            Map<String, ?> spec = requiredObject(
                    lastAppliedSpec,
                    "status.lastAppliedSpec"
            );
            restored.put(
                    key,
                    new AppliedResource(
                            spec,
                            restoreIdentityVersions(
                                    compiler.compile(List.of(spec)),
                                    status.get("lastAppliedIdentityVersions"),
                                    key.namespace()
                            )
                    )
            );
        }
        appliedResources.clear();
        appliedResources.putAll(restored);
    }

    private void reconcilePeriodic()
    {
        long startedNanos = System.nanoTime();
        log.info("trigger=periodic phase=source_reconcile result=started");
        try {
            var resources = listResources();
            reconcileSource(resources, true);
            log.info("trigger=periodic phase=source_reconcile result=completed duration_ms={} resources={}",
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos), resources.size());
        } catch (Exception failure) {
            log.error("trigger=periodic phase=source_reconcile result=failed duration_ms={}",
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos), failure);
        }
    }

    private List<GenericKubernetesResource> listResources()
    {
        var listed = client.genericKubernetesResources(resourceContext).inAnyNamespace().list();
        if (listed == null || listed.getItems() == null
                || (listed.getMetadata() != null && !isBlank(listed.getMetadata().getContinue()))) {
            throw new IllegalArgumentException("Incomplete DataAccess catalog; refusing reconciliation");
        }
        return listed.getItems();
    }

    private void reconcileSource(List<GenericKubernetesResource> resources, boolean force)
            throws StateReconciliationException
    {
        Map<ResourceKey, GenericKubernetesResource> listed = new LinkedHashMap<>();
        for (var resource : resources) {
            generation(resource);
            if (listed.putIfAbsent(resourceKey(resource), resource) != null) {
                throw new IllegalArgumentException("Duplicate DataAccess in catalog: " + resourceKey(resource));
            }
        }
        Map<ResourceKey, AppliedResource> candidates = new HashMap<>();
        Map<ResourceKey, String> errors = new HashMap<>();
        listed.forEach((key, resource) -> {
            if (isDeleting(resource) || ensureFinalizer(key) == FinalizerResult.DELETING) {
                return;
            }
            try {
                candidates.put(key, compileResource(resource, key));
            } catch (IllegalArgumentException failure) {
                errors.put(key, failureDetails(failure));
            }
        });
        if (!force && candidates.isEmpty() && errors.isEmpty() && appliedResources.isEmpty()) {
            return;
        }
        Set<String> unavailableBackends = new HashSet<>();
        while (true) {
            var desired = new HashMap<>(candidates);
            errors.keySet().forEach(key -> restoreResource(desired, key));
            if (rejectIdentityConflicts(desired, candidates, errors)) {
                continue;
            }
            var transition = prepareTransition(desired, unavailableBackends);
            if (rejectIdentityConflicts(transition.resources(), candidates, errors)) {
                continue;
            }
            try {
                reconciler.reconcile(aggregate(transition.resources()), transition.deferredBackends(), force);
            } catch (StateReconciliationException failure) {
                if (isolateInvalidAccesses(failure, candidates, errors, unavailableBackends, transition)) {
                    continue;
                }
                reportBatchFailure(listed, candidates, errors, failure);
                throw failure;
            }
            rememberApplied(transition.resources());
            listed.forEach((key, resource) -> {
                String error = errors.get(key);
                if (error != null) {
                    patchStatus(key, status("Error", error, generation(resource), null, false), resource);
                } else if (transition.blocked().contains(key)) {
                    patchPending(key, resource);
                } else if (isDeleting(resource) && !appliedResources.containsKey(key)) {
                    removeFinalizer(key, resource.getMetadata().getUid());
                } else if (candidates.containsKey(key)) {
                    patchReady(key, resource, candidates.get(key));
                }
            });
            log.debug("DataAccess source reconciled: accepted={} errors={} deferred_backends={}",
                    candidates.size() - candidates.keySet().stream().filter(transition.blocked()::contains).count(),
                    errors.size(), transition.deferredBackends());
            return;
        }
    }

    private void reportBatchFailure(Map<ResourceKey, GenericKubernetesResource> listed,
            Map<ResourceKey, AppliedResource> candidates, Map<ResourceKey, String> errors,
            StateReconciliationException failure)
    {
        var changed = listed.entrySet().stream().filter(entry -> {
            var previous = appliedResources.get(entry.getKey());
            var candidate = candidates.get(entry.getKey());
            return isDeleting(entry.getValue()) ? previous != null : candidate != null && !candidate.equals(previous);
        }).map(Map.Entry::getKey).toList();
        if (changed.size() == 1) {
            errors.putIfAbsent(changed.getFirst(), failureDetails(failure));
        }
        errors.forEach((key, error) -> {
            var resource = listed.get(key);
            patchStatus(key, status("Error", error, generation(resource), null, false), resource);
        });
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

    private AppliedResource compileResource(GenericKubernetesResource resource, ResourceKey key)
    {
        var spec = requiredObject(resource.getAdditionalProperties().get("spec"), "spec");
        return new AppliedResource(spec, resolveCredentials(compiler.compile(List.of(spec)), key.namespace()));
    }

    private void restoreResource(Map<ResourceKey, AppliedResource> resources, ResourceKey key)
    {
        var applied = appliedResources.get(key);
        if (applied == null) {
            resources.remove(key);
        } else {
            resources.put(key, applied);
        }
    }

    private boolean rejectIdentityConflicts(Map<ResourceKey, AppliedResource> resources,
            Map<ResourceKey, AppliedResource> candidates, Map<ResourceKey, String> errors)
    {
        Map<IdentityKey, Set<ResourceKey>> declarations = new HashMap<>();
        Map<IdentityKey, ResourceKey> previousOwners = new HashMap<>();
        resources.forEach((key, resource) -> resource.state().identities().forEach(identity ->
                declarations.computeIfAbsent(IdentityKey.of(identity), ignored -> new HashSet<>()).add(key)));
        appliedResources.forEach((key, resource) -> resource.state().identities().forEach(identity ->
                previousOwners.put(IdentityKey.of(identity), key)));
        int candidatesBefore = candidates.size();
        declarations.forEach((identity, owners) -> {
            if (owners.size() > 1) {
                for (var owner : owners) {
                    if (!owner.equals(previousOwners.get(identity))) {
                        candidates.remove(owner);
                        errors.putIfAbsent(owner, identity.conflictMessage());
                    }
                }
            }
        });
        return candidates.size() != candidatesBefore;
    }

    private boolean isolateInvalidAccesses(StateReconciliationException failure,
            Map<ResourceKey, AppliedResource> candidates, Map<ResourceKey, String> errors,
            Set<String> unavailableBackends, Transition transition)
    {
        var invalid = invalidAccesses(failure);
        if (invalid.isEmpty()) {
            return false;
        }
        boolean isolated = false;
        for (var entry : transition.resources().entrySet()) {
            var key = entry.getKey();
            var badAccesses = entry.getValue().state().accesses().stream()
                    .filter(invalid::containsKey).toList();
            if (badAccesses.isEmpty()) {
                continue;
            }
            if (candidates.containsKey(key) && !transition.blocked().contains(key)) {
                errors.put(key, accessErrors(badAccesses, invalid));
                candidates.remove(key);
                isolated = true;
            } else {
                // A missing reference in an agreed snapshot cannot be removed
                // by an unrelated transition through an authoritative backend.
                for (var access : badAccesses) {
                    isolated |= unavailableBackends.add(access.resource().backendId());
                }
            }
        }
        return isolated;
    }

    private Map<Access, String> invalidAccesses(StateReconciliationException failure)
    {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof InvalidAccessException invalid) {
                return invalid.errors();
            }
        }
        return Map.of();
    }

    private String accessErrors(List<Access> accesses, Map<Access, String> errors)
    {
        return accesses.stream().map(errors::get).distinct().sorted()
                .collect(java.util.stream.Collectors.joining(" | "));
    }

    private Transition prepareTransition(Map<ResourceKey, AppliedResource> desired, Set<String> unavailableBackends)
    {
        var resources = new HashMap<>(desired);
        var deferred = new HashSet<>(unavailableBackends);
        var blocked = new HashSet<ResourceKey>();
        var checked = new HashSet<ResourceKey>();
        // Restoring one resource can bring back an identity on another backend.
        // Repeat until every retained snapshot can be used or its backend is deferred.
        boolean changed;
        do {
            changed = false;
            for (var entry : resources.entrySet()) {
                var key = entry.getKey();
                var resource = entry.getValue();
                if (resource == appliedResources.get(key) && checked.add(key)) {
                    entry.setValue(reuseAppliedCredentials(key, resource, deferred));
                }
            }
            var keys = new HashSet<>(resources.keySet());
            keys.addAll(appliedResources.keySet());
            for (var key : keys) {
                if ((usesBackend(resources.get(key), deferred) || usesBackend(appliedResources.get(key), deferred))
                        && blocked.add(key)) {
                    restoreResource(resources, key);
                    checked.remove(key);
                    changed = true;
                }
            }
        } while (changed);
        return new Transition(resources, deferred, blocked);
    }

    private boolean usesBackend(AppliedResource resource, Set<String> backendIds)
    {
        return resource != null && (resource.state().identities().stream().anyMatch(i -> backendIds.contains(i.backendId()))
                || resource.state().accesses().stream().anyMatch(a -> backendIds.contains(a.resource().backendId())));
    }

    private AppliedResource reuseAppliedCredentials(ResourceKey key, AppliedResource resource, Set<String> deferred)
    {
        Set<Identity> identities = new HashSet<>();
        Map<String, Secret> secrets = new HashMap<>();
        for (var identity : resource.state().identities()) {
            if (identity.passwordSource() != null && !deferred.contains(identity.backendId())) {
                try {
                    var fresh = resolveCredential(identity, key.namespace(), secrets);
                    if (identity.equals(fresh)) {
                        identities.add(fresh);
                        continue;
                    }
                } catch (IllegalArgumentException unavailable) {
                    log.debug("Cannot reuse applied credential for DataAccess {}/{}: {}",
                            key.namespace(), key.name(), unavailable.getMessage());
                }
                deferred.add(identity.backendId());
            }
            identities.add(identity);
        }
        return new AppliedResource(resource.spec(), new PactState(resource.state().accesses(), identities));
    }

    private void rememberApplied(Map<ResourceKey, AppliedResource> resources)
    {
        appliedResources.clear();
        appliedResources.putAll(withoutSecrets(resources));
    }

    private void patchReady(ResourceKey key, GenericKubernetesResource resource, AppliedResource applied)
    {
        patchStatus(key, status("Ready", null, generation(resource), applied.spec(), true,
                secretVersions(applied.state())), resource);
    }

    private void patchPending(ResourceKey key, GenericKubernetesResource resource)
    {
        if (isDeleting(resource) || !isReady(resource)) {
            patchStatus(key, status("Pending", null, generation(resource), null, false), resource);
        }
    }

    private boolean isReady(GenericKubernetesResource resource)
    {
        var status = optionalObject(resource.getAdditionalProperties().get("status"), "status");
        return "Ready".equals(status.get("phase")) && java.util.Objects.equals(observedGeneration(resource), generation(resource));
    }

    private void awaitInformerSync()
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

    private void handleAdd(GenericKubernetesResource resource)
    {
        try {
            ResourceKey key = resourceKey(resource);
            long generation = generation(resource);
            Long observed = observedGeneration(resource);
            if (isDeleting(resource)) {
                enqueue(new DataAccessEvent(EventType.DELETE, resource, key));
                return;
            }
            FinalizerResult finalizerResult = ensureFinalizer(key);
            if (finalizerResult == FinalizerResult.DELETING) {
                enqueue(new DataAccessEvent(EventType.DELETE, resource, key));
                return;
            }
            var status = optionalObject(resource.getAdditionalProperties().get("status"), "status");
            if (finalizerResult == FinalizerResult.PRESENT && java.util.Objects.equals(observed, generation)
                    && "Error".equals(status.get("phase"))) {
                // Startup already evaluated this version as part of the full
                // source. Replaying each rejected object alone could let one
                // of two conflicting new identity owners win by watch order.
                return;
            }
            enqueue(new DataAccessEvent(EventType.APPLY, resource, key));
        }
        catch (RuntimeException e) {
            log.error("Ignoring invalid DataAccess add event: {}", e.getMessage(), e);
        }
    }

    private void handleUpdate(
            GenericKubernetesResource oldResource,
            GenericKubernetesResource resource)
    {
        try {
            ResourceKey key = resourceKey(resource);
            if (isDeleting(resource)) {
                if (isStatusOnlyDeletionUpdate(oldResource, resource)) {
                    return;
                }
                enqueue(new DataAccessEvent(EventType.DELETE, resource, key));
                return;
            }

            long generation = generation(resource);
            Long observedGeneration = observedGeneration(resource);
            FinalizerResult finalizerResult = ensureFinalizer(key);
            if (finalizerResult == FinalizerResult.DELETING) {
                enqueue(new DataAccessEvent(EventType.DELETE, resource, key));
                return;
            }
            if (finalizerResult == FinalizerResult.ADDED) {
                enqueue(new DataAccessEvent(EventType.APPLY, resource, key));
                return;
            }
            if (generation == generation(oldResource)) {
                if (isInformerResync(oldResource, resource)
                        && ("Pending".equals(optionalObject(resource.getAdditionalProperties().get("status"), "status").get("phase"))
                        || hasPasswordSecretVersionChanged(resource, key))) {
                    enqueue(new DataAccessEvent(EventType.APPLY, resource, key));
                }
                else {
                    log.debug(
                            "Ignoring DataAccess update for {}/{} without a spec change",
                            key.namespace(),
                            key.name()
                    );
                }
                return;
            }
            if (observedGeneration != null
                    && generation == observedGeneration) {
                log.debug(
                        "Ignoring DataAccess update for {}/{} at observed generation {}",
                        key.namespace(),
                        key.name(),
                        generation
                );
                return;
            }
            enqueue(new DataAccessEvent(EventType.APPLY, resource, key));
        }
        catch (RuntimeException e) {
            log.error("Ignoring invalid DataAccess update event: {}", e.getMessage(), e);
        }
    }

    private boolean isInformerResync(
            GenericKubernetesResource oldResource,
            GenericKubernetesResource newResource)
    {
        String oldVersion = oldResource.getMetadata() == null
                ? null
                : oldResource.getMetadata().getResourceVersion();
        return oldVersion != null
                && java.util.Objects.equals(
                oldVersion,
                newResource.getMetadata().getResourceVersion()
        );
    }

    private void handleDelete(GenericKubernetesResource resource)
    {
        try {
            enqueue(
                    new DataAccessEvent(
                            EventType.DELETE,
                            resource,
                            resourceKey(resource)
                    )
            );
        }
        catch (RuntimeException e) {
            log.error("Ignoring invalid DataAccess delete event: {}", e.getMessage(), e);
        }
    }

    private boolean hasPasswordSecretVersionChanged(
            GenericKubernetesResource resource,
            ResourceKey key)
    {
        Map<String, ?> spec = requiredObject(
                resource.getAdditionalProperties().get("spec"),
                "spec"
        );
        PactState declared;
        try {
            declared = compiler.compile(List.of(spec));
        }
        catch (IllegalArgumentException invalidSpec) {
            return false;
        }
        if (declared.identities().stream().noneMatch(
                identity -> identity.passwordSource() != null
        )) {
            return false;
        }

        Map<String, ?> currentStatus = optionalObject(
                resource.getAdditionalProperties().get("status"),
                "status"
        );
        PactState lastApplied = restoreIdentityVersions(
                declared,
                currentStatus.get("lastAppliedIdentityVersions"),
                key.namespace()
        );
        try {
            PactState current = resolveCredentials(declared, key.namespace());
            return !lastApplied.identities().equals(current.identities());
        }
        catch (IllegalArgumentException unresolvedSecret) {
            return true;
        }
    }

    private synchronized void enqueue(DataAccessEvent event)
    {
        if (!acceptingEvents) {
            return;
        }
        eventQueue.execute(() -> process(event));
    }

    private void process(DataAccessEvent event)
    {
        log.debug(
                "Processing DataAccess {} event for {}/{}",
                event.type(),
                event.key().namespace(),
                event.key().name()
        );
        try {
            if (config.reconciliationIntervalMillis() > 0) {
                // A timer pass may have observed newer source than a queued
                // informer event, including a new UID at the same name.
                var current = resource(event.key()).get();
                if (current != null) {
                    event = new DataAccessEvent(isDeleting(current) ? EventType.DELETE : EventType.APPLY,
                            current, event.key());
                } else if (event.type() != EventType.DELETE) {
                    return;
                }
            }
            if (event.type() == EventType.DELETE) {
                reconcileDelete(event);
            }
            else {
                reconcileApply(event);
            }
        }
        catch (Exception e) {
            log.error(
                    "Failed to process DataAccess event for {}/{}: {}",
                    event.key().namespace(),
                    event.key().name(),
                    e.getMessage(),
                    e
            );
        }
    }

    private void reconcileApply(DataAccessEvent event)
    {
        long generation = generation(event.resource());
        AppliedResource candidate;
        try {
            candidate = compileResource(event.resource(), event.key());
        }
        catch (RuntimeException e) {
            log.warn(
                    "Invalid DataAccess {}/{}: {}",
                    event.key().namespace(),
                    event.key().name(),
                    e.getMessage()
            );
            patchStatus(
                    event.key(),
                    status("Error", e.getMessage(), generation, null, false),
                    event.resource()
            );
            return;
        }

        Map<ResourceKey, AppliedResource> next =
                new HashMap<>(appliedResources);
        next.put(event.key(), candidate);
        try {
            if (!applyEventTransition(event, next)) {
                return;
            }
            patchReady(event.key(), event.resource(), candidate);
            log.info(
                    "Reconciled DataAccess {}/{} generation {} with {} access(es) "
                            + "and {} identity/identities",
                    event.key().namespace(),
                    event.key().name(),
                    generation,
                    candidate.state().accesses().size(),
                    candidate.state().identities().size()
            );
        }
        catch (IllegalArgumentException e) {
            patchStatus(
                    event.key(),
                    status(
                            "Error",
                            failureDetails(e),
                            generation,
                            null,
                            false
                    ),
                    event.resource()
            );
        }
        catch (StateReconciliationException e) {
            log.error(
                    "Backend reconciliation failed for DataAccess {}/{}",
                    event.key().namespace(),
                    event.key().name(),
                    e
            );
            patchStatus(
                    event.key(),
                    status(
                            "Error",
                            failureDetails(e),
                            generation,
                            null,
                            false
                    ),
                    event.resource()
            );
        }
    }

    private boolean applyEventTransition(DataAccessEvent event, Map<ResourceKey, AppliedResource> next)
            throws StateReconciliationException
    {
        // Check ownership against the agreed aggregate before any deferral.
        aggregate(next);
        Set<String> unavailableBackends = new HashSet<>();
        while (true) {
            var transition = prepareTransition(next, unavailableBackends);
            if (transition.blocked().contains(event.key())) {
                patchPending(event.key(), event.resource());
                return false;
            }
            if (event.type() == EventType.APPLY && !isReady(event.resource())) {
                patchStatus(event.key(), status("Applying", null, generation(event.resource()), null, false), event.resource());
            }
            try {
                reconciler.reconcile(aggregate(transition.resources()), transition.deferredBackends(), false);
                rememberApplied(transition.resources());
                return true;
            } catch (StateReconciliationException failure) {
                var invalid = invalidAccesses(failure);
                var candidate = next.get(event.key());
                if (invalid.isEmpty()) {
                    throw failure;
                }
                if (candidate != null) {
                    var badAccesses = candidate.state().accesses().stream().filter(invalid::containsKey).toList();
                    if (!badAccesses.isEmpty()) {
                        throw new StateReconciliationException(accessErrors(badAccesses, invalid), null);
                    }
                }
                boolean deferred = false;
                for (var access : invalid.keySet()) {
                    deferred |= unavailableBackends.add(access.resource().backendId());
                }
                if (!deferred) {
                    throw failure;
                }
            }
        }
    }

    private String failureDetails(Throwable failure)
    {
        StringJoiner details = new StringJoiner(" | ");
        Set<Throwable> visited = Collections.newSetFromMap(
                new IdentityHashMap<>()
        );
        ArrayDeque<Throwable> pending = new ArrayDeque<>();
        pending.add(failure);
        while (!pending.isEmpty()) {
            Throwable current = pending.removeFirst();
            if (!visited.add(current)) {
                continue;
            }
            String message = current.getMessage();
            details.add(current.getClass().getSimpleName()
                    + (message == null || message.isBlank()
                    ? ""
                    : ": " + message));
            if (current.getCause() != null) {
                pending.addLast(current.getCause());
            }
            for (Throwable suppressed : current.getSuppressed()) {
                pending.addLast(suppressed);
            }
        }
        return details.toString();
    }

    private void reconcileDelete(DataAccessEvent event)
    {
        if (!config.finalizersEnabled()) {
            removeFinalizer(event.key());
        }
        if (!appliedResources.containsKey(event.key())) {
            log.debug(
                    "Skipping DataAccess delete for {}/{} because its "
                            + "applied state is already absent",
                    event.key().namespace(),
                    event.key().name()
            );
            removeFinalizer(event.key());
            return;
        }

        long generation = generation(event.resource());
        patchStatus(
                event.key(),
                status("Applying", null, generation, null, false)
        );
        Map<ResourceKey, AppliedResource> next =
                new HashMap<>(appliedResources);
        next.remove(event.key());

        try {
            if (!applyEventTransition(event, next)) {
                return;
            }
        }
        catch (StateReconciliationException e) {
            log.error(
                    "Cleanup failed for DataAccess {}/{}",
                    event.key().namespace(),
                    event.key().name(),
                    e
            );
            patchStatus(
                    event.key(),
                    status(
                            "Error",
                            failureDetails(e),
                            generation,
                            null,
                            false
                    )
            );
            return;
        }

        try {
            removeFinalizer(event.key());
            log.info(
                    "Deleted DataAccess {}/{} after backend cleanup",
                    event.key().namespace(),
                    event.key().name()
            );
        }
        catch (RuntimeException e) {
            log.error(
                    "Failed to remove DataAccess finalizer for {}/{}",
                    event.key().namespace(),
                    event.key().name(),
                    e
            );
            patchStatus(
                    event.key(),
                    status(
                            "Error",
                            failureDetails(e),
                            generation,
                            null,
                            false
                    )
            );
        }
    }

    private PactState aggregateAppliedState()
    {
        return aggregate(appliedResources);
    }

    private PactState aggregate(
            Map<ResourceKey, AppliedResource> resources)
    {
        Set<Access> accesses = new HashSet<>();
        Set<Identity> identities = new HashSet<>();
        Map<IdentityKey, ResourceKey> identityOwners = new HashMap<>();

        resources.forEach((key, applied) -> {
            PactState state = applied.state();

            accesses.addAll(state.accesses());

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

        return new PactState(accesses, identities);
    }

    private PactState resolveCredentials(PactState state, String namespace)
    {
        Set<Identity> identities = new HashSet<>();
        Map<String, Secret> secrets = new HashMap<>();
        for (Identity identity : state.identities()) {
            identities.add(identity.passwordSource() == null ? identity : resolveCredential(identity, namespace, secrets));
        }
        return new PactState(state.accesses(), identities);
    }

    private Identity resolveCredential(Identity identity, String namespace, Map<String, Secret> secrets)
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

    private PactState restoreIdentityVersions(
            PactState state,
            Object versionValue,
            String namespace)
    {
        if (versionValue == null) {
            return state;
        }
        if (!(versionValue instanceof Iterable<?> entries)) {
            throw new IllegalArgumentException(
                    "DataAccess status.lastAppliedIdentityVersions must be an array"
            );
        }
        Map<IdentityVersionKey, String> versions = new HashMap<>();
        for (Object entryValue : entries) {
            if (!(entryValue instanceof Map<?, ?> entry)) {
                throw new IllegalArgumentException(
                        "DataAccess status identity version entry must be an object"
                );
            }
            String backend = statusString(entry, "backend");
            String principal = statusString(entry, "principal");
            String source = statusString(entry, "source");
            String version = statusString(entry, "resourceVersion");
            versions.put(
                    new IdentityVersionKey(backend, principal, source),
                    version
            );
        }
        Set<Identity> identities = new HashSet<>();
        for (Identity identity : state.identities()) {
            String version = versions.get(new IdentityVersionKey(
                    identity.backendId(),
                    identity.principal(),
                    qualifiedSecretSource(
                            namespace,
                            identity.passwordSource()
                    )
            ));
            identities.add(
                    identity.passwordSource() != null && version != null
                            ? identity.withPasswordVersion(
                            qualifiedSecretSource(
                                    namespace,
                                    identity.passwordSource()
                            ),
                            version
                    )
                            : identity
            );
        }
        return new PactState(state.accesses(), identities);
    }

    private String qualifiedSecretSource(String namespace, String source)
    {
        if (source == null) {
            return null;
        }
        int first = source.indexOf('/');
        return first == source.lastIndexOf('/') ? namespace + "/" + source : source;
    }

    private String statusString(Map<?, ?> values, String field)
    {
        Object value = values.get(field);
        if (!(value instanceof String string) || string.isBlank()) {
            throw new IllegalArgumentException(
                    "DataAccess status identity version field '"
                            + field + "' must be a non-empty string"
            );
        }
        return string;
    }

    private List<Map<String, String>> secretVersions(PactState state)
    {
        List<Identity> identities = state.identities().stream()
                .filter(identity ->
                        identity.passwordSource() != null
                                && identity.passwordVersion() != null)
                .sorted(java.util.Comparator
                        .comparing(Identity::backendId)
                        .thenComparing(Identity::principal))
                .toList();
        List<Map<String, String>> result = new ArrayList<>();
        for (Identity identity : identities) {
            result.add(Map.of(
                    "backend", identity.backendId(),
                    "principal", identity.principal(),
                    "source", identity.passwordSource(),
                    "resourceVersion", identity.passwordVersion()
            ));
        }
        return List.copyOf(result);
    }

    private Map<ResourceKey, AppliedResource> withoutSecrets(
            Map<ResourceKey, AppliedResource> resources)
    {
        Map<ResourceKey, AppliedResource> result = new HashMap<>();
        resources.forEach((key, resource) ->
                result.put(
                        key,
                        new AppliedResource(
                                resource.spec(),
                                resource.state().withoutSecrets()
                        )
                )
        );
        return result;
    }

    private Map<String, Object> status(
            String phase,
            String error,
            long generation,
            Map<String, ?> spec,
            boolean updateLastAppliedSpec)
    {
        return status(
                phase,
                error,
                generation,
                spec,
                updateLastAppliedSpec,
                null
        );
    }

    private Map<String, Object> status(
            String phase,
            String error,
            long generation,
            Map<String, ?> spec,
            boolean updateLastAppliedSpec,
            List<Map<String, String>> identityVersions)
    {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("phase", phase);
        result.put("lastError", error);
        result.put("observedGeneration", generation);
        if (updateLastAppliedSpec) {
            result.put("lastAppliedSpec", spec);
            result.put(
                    "lastAppliedIdentityVersions",
                    identityVersions == null ? List.of() : identityVersions
            );
        }
        return result;
    }

    private void patchStatus(
            ResourceKey key,
            Map<String, Object> desiredStatus)
    {
        patchStatus(key, desiredStatus, null);
    }

    private void patchStatus(
            ResourceKey key,
            Map<String, Object> desiredStatus,
            GenericKubernetesResource expected)
    {
        List<Long> retryDelays = config.statusRetryDelaysMillis();
        for (int attempt = 0; attempt <= retryDelays.size(); attempt++) {
            try {
                GenericKubernetesResource current = resource(key).get();
                if (current == null) {
                    return;
                }
                if (expected != null && (!java.util.Objects.equals(current.getMetadata().getUid(), expected.getMetadata().getUid())
                        || generation(current) != generation(expected))) {
                    return;
                }
                Map<String, ?> currentStatus = optionalObject(
                        current.getAdditionalProperties().get("status"),
                        "status"
                );
                if (desiredStatus.entrySet().stream().allMatch(
                        entry -> java.util.Objects.equals(
                                currentStatus.get(entry.getKey()),
                                entry.getValue()
                        )
                )) {
                    return;
                }

                Map<String, Object> nextStatus = new LinkedHashMap<>(currentStatus);
                desiredStatus.forEach((field, value) -> {
                    // Preserve JSON merge's existing null-as-removal contract.
                    if (value == null) nextStatus.remove(field);
                    else nextStatus.put(field, value);
                });
                // Replace snapshot arrays exactly, preserve unknown status
                // fields, and reject a concurrent source/status replacement.
                String patch = io.fabric8.kubernetes.client.utils.Serialization.asJson(List.of(
                        Map.of("op", "replace", "path", "/metadata/resourceVersion",
                                "value", current.getMetadata().getResourceVersion()),
                        Map.of("op", "add", "path", "/status", "value", nextStatus)));
                resource(key).subresource("status").patch(PatchContext.of(PatchType.JSON), patch);
                return;
            }
            catch (RuntimeException e) {
                if (attempt == retryDelays.size()) {
                    log.error(
                            "Failed to patch DataAccess status for {}/{} after retries",
                            key.namespace(),
                            key.name(),
                            e
                    );
                    return;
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
                    return;
                }
            }
        }
    }

    private FinalizerResult ensureFinalizer(ResourceKey key)
    {
        GenericKubernetesResource current = resource(key).get();
        if (current == null || isDeleting(current)) {
            return FinalizerResult.DELETING;
        }
        if (!config.finalizersEnabled()) {
            removeFinalizer(key);
            return FinalizerResult.PRESENT;
        }
        List<String> finalizers = finalizers(current);
        if (finalizers.contains(finalizer)) {
            return FinalizerResult.PRESENT;
        }
        finalizers.add(finalizer);

        GenericKubernetesResource patch =
                patchResource(key, current.getMetadata().getResourceVersion());
        patch.getMetadata().setFinalizers(finalizers);
        client.genericKubernetesResources(resourceContext)
                .inNamespace(key.namespace())
                .withName(key.name())
                .patch(
                        PatchContext.of(PatchType.JSON_MERGE),
                        patch
                );
        log.debug(
                "Added DataAccess finalizer to {}/{}",
                key.namespace(),
                key.name()
        );
        return FinalizerResult.ADDED;
    }

    private void removeFinalizer(ResourceKey key)
    {
        removeFinalizer(key, null);
    }

    private void removeFinalizer(ResourceKey key, String expectedUid)
    {
        GenericKubernetesResource current = resource(key).get();
        if (current == null) {
            return;
        }
        if (expectedUid != null && !expectedUid.equals(current.getMetadata().getUid())) {
            return;
        }
        List<String> finalizers = finalizers(current);
        if (!finalizers.remove(finalizer)) {
            return;
        }
        current.getMetadata().setFinalizers(finalizers);
        client.genericKubernetesResources(resourceContext)
                .inNamespace(key.namespace())
                .withName(key.name())
                .patch(current);
        log.debug(
                "Removed DataAccess finalizer from {}/{}",
                key.namespace(),
                key.name()
        );
    }

    private io.fabric8.kubernetes.client.dsl.Resource<GenericKubernetesResource> resource(
            ResourceKey key)
    {
        return client.genericKubernetesResources(resourceContext)
                .inNamespace(key.namespace())
                .withName(key.name());
    }

    private GenericKubernetesResource patchResource(
            ResourceKey key,
            String resourceVersion)
    {
        GenericKubernetesResource patch = new GenericKubernetesResource();
        patch.setApiVersion(
                resourceContext.getGroup()
                        + "/"
                        + resourceContext.getVersion()
        );
        patch.setKind(resourceContext.getKind());
        patch.setMetadata(
                new ObjectMetaBuilder()
                        .withName(key.name())
                        .withNamespace(key.namespace())
                        .withResourceVersion(resourceVersion)
                        .build()
        );
        return patch;
    }

    private ResourceKey resourceKey(GenericKubernetesResource resource)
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

    private long generation(GenericKubernetesResource resource)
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

    private Long observedGeneration(GenericKubernetesResource resource)
    {
        Map<String, ?> status = optionalObject(
                resource.getAdditionalProperties().get("status"),
                "status"
        );
        Object value = status.get("observedGeneration");
        if (value == null) {
            return null;
        }
        if (!(value instanceof Number number)) {
            throw new IllegalArgumentException(
                    "DataAccess status.observedGeneration must be a number"
            );
        }
        return number.longValue();
    }

    private boolean isDeleting(GenericKubernetesResource resource)
    {
        return resource.getMetadata() != null
                && resource.getMetadata().getDeletionTimestamp() != null;
    }

    private boolean isStatusOnlyDeletionUpdate(
            GenericKubernetesResource oldResource,
            GenericKubernetesResource newResource)
    {
        // Status writes during cleanup must not enqueue another cleanup pass.
        if (!isDeleting(oldResource)
                || java.util.Objects.equals(
                oldResource.getAdditionalProperties().get("status"),
                newResource.getAdditionalProperties().get("status")
        )
                || !java.util.Objects.equals(
                oldResource.getMetadata().getDeletionTimestamp(),
                newResource.getMetadata().getDeletionTimestamp()
        )
                || !java.util.Objects.equals(
                oldResource.getMetadata().getGeneration(),
                newResource.getMetadata().getGeneration()
        )
                || !finalizers(oldResource).equals(finalizers(newResource))) {
            return false;
        }
        return java.util.Objects.equals(
                oldResource.getAdditionalProperties().get("spec"),
                newResource.getAdditionalProperties().get("spec")
        )
                && java.util.Objects.equals(
                oldResource.getMetadata().getLabels(),
                newResource.getMetadata().getLabels()
        )
                && java.util.Objects.equals(
                oldResource.getMetadata().getAnnotations(),
                newResource.getMetadata().getAnnotations()
        );
    }

    private List<String> finalizers(GenericKubernetesResource resource)
    {
        List<String> result = new ArrayList<>();
        if (resource.getMetadata() != null
                && resource.getMetadata().getFinalizers() != null) {
            result.addAll(resource.getMetadata().getFinalizers());
        }
        return result;
    }

    private Map<String, ?> requiredObject(Object value, String field)
    {
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(
                    "DataAccess " + field + " must be an object"
            );
        }
        return stringKeyedMap(map, field);
    }

    private Map<String, ?> optionalObject(Object value, String field)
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

    private boolean isBlank(String value)
    {
        return value == null || value.isBlank();
    }

    private final class DataAccessEventHandler
            implements ResourceEventHandler<GenericKubernetesResource>
    {
        @Override
        public void onAdd(GenericKubernetesResource resource)
        {
            handleAdd(resource);
        }

        @Override
        public void onUpdate(
                GenericKubernetesResource oldResource,
                GenericKubernetesResource newResource)
        {
            handleUpdate(oldResource, newResource);
        }

        @Override
        public void onDelete(
                GenericKubernetesResource resource,
                boolean deletedFinalStateUnknown)
        {
            handleDelete(resource);
        }
    }

    private enum EventType
    {
        APPLY,
        DELETE
    }

    private enum FinalizerResult
    {
        PRESENT,
        ADDED,
        DELETING
    }

    private record DataAccessEvent(
            EventType type,
            GenericKubernetesResource resource,
            ResourceKey key)
    {
    }

    private record ResourceKey(String namespace, String name)
    {
    }

    private record AppliedResource(
            Map<String, ?> spec,
            PactState state)
    {
    }

    private record Transition(Map<ResourceKey, AppliedResource> resources,
                              Set<String> deferredBackends, Set<ResourceKey> blocked)
    {
    }

    private record IdentityKey(String backend, String principal)
    {
        static IdentityKey of(Identity identity) {
            return new IdentityKey(identity.backendId(), identity.principal());
        }

        String conflictMessage() {
            return "Identity '" + principal + "' for backend '" + backend + "' must be declared by only one DataAccess";
        }
    }

    private record IdentityVersionKey(
            String backend,
            String principal,
            String source)
    {
    }
}
