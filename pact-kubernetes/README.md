# Kubernetes provider

[Documentation](../docs/README.md) · [Configuration for the current application](#configuration-for-the-current-application) · [Reconciliation and status](#reconciliation-and-status) · [Identity syntax](#identity-syntax) · [Controller health](#controller-health)

`pact-kubernetes` supplies the managed Kubernetes state provider for PACT. It
observes namespace-scoped `DataAccess` custom resources cluster-wide, compiles
their desired permissions, and invokes the PACT reconciler serially. Unlike
snapshot providers such as the filesystem provider, this provider keeps the
application running until shutdown.

Start with [a DataAccess example](../docs/user-guide/declarations.md)
or the [Helm chart](../charts/pact/README.md). The chart defaults to
`pactproject.github.io`. Set `group` explicitly for standalone deployments
using the same CRD.

## Configuration for the current application

Select `kubernetes` as the state provider type. The optional provider
configuration keys are `group`, `version`, and `plural`; their defaults are
`com.example.ru`, `v1`, and `dataaccesses`. They can also be set with
`DATA_ACCESS_GROUP`, `DATA_ACCESS_VERSION`, and `DATA_ACCESS_PLURAL`
environment variables. Explicit provider configuration takes precedence over
the environment.

Controller timing can be tuned with `informer-resync-millis` (default 5000),
`informer-start-timeout-seconds` (default 30), and
`status-retry-delays-millis` (default `100,200,400`). The retry setting is a
comma-separated sequence of positive millisecond delays; it controls retries
after the initial status patch attempt. These settings are configured in the
state provider's `config` map.

Set `reconciliation-interval-millis: "300000"` for periodic reconciliation every
five minutes. The default `"0"` disables it. This is independent of informer
resync. After successful startup, each tick reads the current complete DataAccess
list and referenced Secrets, excludes deleting resources, and forces application
even when declarations are equal. It reconciles participating backend scopes,
including previous/recovery scope, without sending empty state to unused backend
instances. The snapshot/filesystem provider remains one-shot.

Events and timer ticks use the same reconciliation path. Remove any legacy
reconciliation-backends setting before deployment. Removing a DataAccess
triggers reconciliation of the remaining declarations. Checkpoints retain
cleanup scope independently of the deleted object. Kubernetes deletion does
not wait for backend cleanup.

`KubernetesConfig` owns resource coordinate parsing and defaults. The
`controller` package contains informer, queue, status, and finalizer behavior;
the `compile` package translates DataAccess specs into PACT state.

The Fabric8 client uses its normal Kubernetes configuration, including the
in-cluster service account when running in Kubernetes. The configured resource
is expected to be namespace-scoped and to expose the `status` subresource.

## Reconciliation and status

Startup, declaration changes, Secret rotation, retries and the optional timer
all trigger the same full pass. The serial queue coalesces notifications.
An informer resync alone does not start a pass. With a positive
`reconciliation-interval-millis` use all instances in v14. Remove the v13
`reconciliation-backends` subset before enabling the timer.
An incomplete LIST or an unroutable declaration cannot authorize cleanup.
A spec that cannot be compiled or routed blocks the snapshot for all backends.
The affected CR receives a status error explaining the scope and how to resume.
The controller logs `phase=unit_source result=blocked scope=all_backends` with
the namespace/name. Correct the declaration to trigger a new pass. Duplicate identity ownership and
unavailable Secrets block only the affected backend. Each pass starts from a full LIST and resolves named
Secrets. Informer events for source changes invalidate the snapshot through
a local counter. Status updates and resyncs do not invalidate it. Core checks
the counter at unit boundaries and inside begin, without network requests.
Once begin returns, that unit finishes against its snapshot. A superseded
pass stops publishing statuses and queues a fresh reconciliation. Watch lag
can delay cancellation. Every `secret-check-interval-millis` (default 30000) the provider
compares resource versions via one named GET per distinct Secret until a
change or read failure triggers a fresh pass. No Secret watch is needed.
Only names and versions are retained between passes.

The engine checks scope conflicts across active and previously managed IDs
before any backend executes. Each configured backend receives its declarations tagged
with namespace/name, including an empty input after final deletion. The
engine reads the installation's checkpoints. Failed reconciliation is retried
at informer resync cadence even if no CR remains. An initially empty store
cannot identify databases removed before the first successful import.

PACT 14 only publishes `status.errors`, grouped by backend and guarded by UID
and generation. Each entry has a message, the observed generation and an
optional backend ID. No errors means the field is absent. It does not certify
that permissions have been applied. Infrastructure failures trigger retries
without copying the error to every resource. Unverified backend diagnostics
retain their original generation until a successful check or removal of the
reference. Legacy phase, lastError and top-level observedGeneration are cleared.
The unit path neither restores nor updates lastAppliedSpec. Existing snapshot
fields are left in place and may be stale. Overlay preview uses the same compiler as the controller.

## Read-only preview inputs

[Preview edits](../docs/user-guide/preview.md#propose-kubernetes-edits)
are applied before compilation and Secret resolution. This lets a proposed
edit repair an invalid spec or remove a missing Secret reference. The
provider uses the usual compiler and identity ownership checks, retains
original resource metadata and omits Secret bytes from the result.
Preview reads checkpoints without starting a controller or patching objects.

## Backend-specific inputs

Use the configured Artifact Keeper backend ID as the key in
`DataAccess.spec.resources`. A location with `name` identifies a repository;
`access.users` can mix human usernames and `svc-*` service accounts, with no
explicit principal type required. The backend accepts the generic compiler's
`name` / `permissions` representation as well as `registry`'s normalized
`repository` / `actions` form.
Use `{type: project, name: payments}` for a named target, or
`{type: artifact, repository: releases, path: org/app.jar}` for a qualified
artifact. `{type: <type>, id: <UUID>}` remains available for explicit IDs.
Registry access also accepts `principals` instead of `users`, an explicit
`principal-type` (`user`, `service_account`, `group`, or `anonymous`), and
`allowed_cidrs: [...]` directly in the access entry with the current API profile. Group
principals accept exact group names or UUIDs. See the [Artifact Keeper model and examples](../pact-artifact-keeper/README.md).
For a custom backend ID, use `users` for principal names/IDs; the `principals`
alias is supplied by the specialized `registry` compiler.

## Identity syntax

See [accounts and passwords](../docs/user-guide/identities.md) for examples
and the [field reference](../docs/reference/data-access.md#identity-entry)
for `backend`, `backends` and `ensure`. Secret references default to the
DataAccess namespace.

Set `passwordSecretRef.namespace` to reference a Secret in another namespace.
On the target Secret, set `<group>/password-secret-from` to the comma-separated
namespaces allowed to reference it. With the default Helm group,
`pactproject.github.io/password-secret-from: "payments, reporting"` allows
references from `payments` and `reporting`. The controller also needs named
`get` access to that Secret in the target namespace. The annotation is checked
on each read and applies to all keys in the Secret. Use a dedicated Secret if
only certain keys should be shared.

One read supplies all references to the same Secret during resolution.
Each backend/principal pair tracks its own password version. Removing an
instance from `backends` leaves its account intact. See the [membership
contract](../pact-postgresql/README.md#role-memberships) before removing a
PostgreSQL membership rule.

## Target lists

A target field can be a scalar or a non-empty list of scalar values. When
multiple fields are lists, the compiler expands them into the Cartesian
product of concrete targets before creating PACT resources. For example,
two schemas and three columns produce six target combinations for each user.
The same behavior applies to the Registry `name` field. Empty lists and
nested/non-scalar list items are rejected.

```yaml
resources:
  - postgresql:
      database: analytics
      schema: [sales, audit]
      table: orders
      column: [id, email]
    access:
      - users: [app]
        permissions:
          column: [SELECT]
```

## Artifact Keeper end-to-end verification

The live suite exercises mixed principals, CIDR restrictions, repository
replacement, project selectors, overlapping declarations and final removal.
A second JVM verifies that startup reconciles the current source without
rewriting matching permissions. See [integration tests](../docs/development/integration-tests.md).

## Controller health

Set `stateProvider.config.health-port` to a TCP port to enable HTTP probes
on all interfaces. The default outside Helm is 0 (disabled). Only the running
controller binds this port. Preview does not start a listener for probes.

GET /startup and /live return 200 after initial informer sync while the
informer runs and the event executor is open. GET /ready also requires the
initial pass to return and the informer to be watching. A long first pass
can delay readiness without failing liveness. Responses have no body.
These checks do not detect a hung individual backend call or confirm policy
convergence. Use the controller logs and DataAccess errors for those checks.

## Embedding the provider

With [stateStore](../docs/operations/installation.md) the application calls
`KubernetesStateProvider.startUnits` and discovers scope tracking through
backend factories.
Use a single writer. When embedding directly in Java, supply the configured PostgreSQL instance IDs in the fourth argument
to preserve explicit empty target scopes. The caller owns backend and
store lifetimes. Close the provider before closing either.

```java
var engine = new UnitEngine(installationId, unitStore, backends, Set.of("warehouse-east"));
provider.startUnits(engine);
```
