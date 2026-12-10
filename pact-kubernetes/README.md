# pact-kubernetes

`pact-kubernetes` supplies the managed Kubernetes state provider for PACT. It
observes namespace-scoped `DataAccess` custom resources cluster-wide, compiles
their desired permissions, and invokes the PACT reconciler serially. Unlike
snapshot providers such as the filesystem provider, this provider keeps the
application running until shutdown.

## Configuration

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

Set `reconciliation-backends: "analytics-db,artifact-registry"` to force
only those configured backend instance IDs when their declarations are
unchanged. Omit the key to force every participating instance. An explicit
empty string keeps the periodic source and Secret reads and forces no equal
state. Unknown IDs fail provider startup, even when the timer is disabled.
Startup, changed declarations (including removals and Secret rotations), and
pending recovery continue to reconcile wherever needed. Read-only checks
needed to detect overlapping physical write scopes still run for unselected
instances that require current source.

Periodic passes and resource events share one serial worker. The interval is a
fixed delay after a periodic pass finishes; slow passes do not accumulate timer
tasks. Each pass isolates invalid declarations and missing Secrets as described
below. An incomplete DataAccess catalog prevents reconciliation. Failed or
deferred transitions retain successful snapshots and are retried at the next
interval.
Shutdown cancels the timer and drains queued work before closing clients.
The pass uses the normal core prepare/apply/compensation contract and does not
persist failed-compensation recovery scopes across process restarts.

PACT runs without a DataAccess finalizer. At startup
and during reconciliation, the controller removes legacy `<group>/data-access`
finalizers from observed resources, including resources already being deleted.
Other controllers' finalizers are preserved. The controller needs `patch`
permission on DataAccess resources and their status subresource.

Deletion requests reconciliation of the remaining declarations and preserves
access still requested by another DataAccess. Kubernetes can complete deletion
before backend cleanup. A missed delete event, an offline controller, or a
restart after failed cleanup can leave external grants because the deleted
resource's `status.lastAppliedSpec` is gone. Failed cleanup is logged. When
revocation must be confirmed, first apply a declaration that revokes the grants
within the backend's documented scope and wait for successful reconciliation.

`KubernetesConfig` owns resource coordinate parsing and defaults. The
`controller` package contains informer, queue, status, and finalizer behavior;
the `compile` package translates DataAccess specs into PACT state.

The Fabric8 client uses its normal Kubernetes configuration, including the
in-cluster service account when running in Kubernetes. The configured resource
is expected to be namespace-scoped and to expose the `status` subresource.

## Read-only preview inputs

The provider's `PreviewStateProvider` implementation can build a proposed state
from the complete current cluster catalog plus explicit edits. Each upsert is a
DataAccess YAML manifest with `metadata.namespace`, `metadata.name`, and an
object `spec`; it adds a resource or replaces the current resource with that
namespace/name. Each deletion is an exact `namespace/name` pair. The provider
compiles the resulting aggregate with the same `DataAccessCompiler` and
identity ownership checks used by normal loading. It does not patch resources,
statuses, or finalizers and does not start the controller. Referenced Secrets
may be read to validate identity references, but returned preview states omit
Secret bytes. Status snapshots are used only for the prior identity password
version when `lastAppliedUID` matches the current Kubernetes object; older or
missing provenance leaves that identity version unknown so a backend planner
can report the preview as incomplete. The controller adds this status marker on
its next successful reconciliation and preserves unknown status fields.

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

### Identities

`DataAccess.spec.identities` can declare PostgreSQL roles and Elasticsearch
native users separately from grants. By default, `passwordSecretRef` reads the
Secret in the same namespace as the `DataAccess`:

```yaml
identities:
  - backend: analytics-db
    name: app
    ensure: true
    passwordSecretRef:
      name: app-credentials
      key: password
resources: []
```

Set `passwordSecretRef.namespace` to reference a Secret in another namespace.
On the target Secret, set `<group>/password-secret-from` to the comma-separated
namespaces allowed to reference it. For example, with the default DataAccess API
group, `com.example.ru/password-secret-from: "payments, reporting"` allows
references from `payments` and `reporting`. The controller also needs named
`get` access to that Secret in the target namespace. The annotation is checked
on each read and applies to all keys in the Secret. Use a dedicated Secret if
only certain keys should be shared.

`ensure` defaults to `true`; explicitly set `false` to require an existing
account. Elasticsearch creation also requires backend `principal-mode: ensure`.
`passwordSecretRef` is optional. Existing PostgreSQL
roles must have `LOGIN` when PACT is asked to set a password; PACT does not
change existing role attributes. PACT does not delete roles when an identity
declaration is removed. Each backend/principal identity must be declared by
only one `DataAccess` resource. During informer resync, PACT checks the
resource version of each referenced Secret; a changed version triggers
reconciliation without requiring a `DataAccess` generation change. The
default resync interval is five seconds, so rotation is applied on the next
resync. A missing or invalid Secret reports an error and is retried by a later
resync. Passwords are not written to `DataAccess` status or applied-state
snapshots.

Use `backends` instead of `backend` to ensure the same named identity across
several configured instances, each of which must support explicit identities:

```yaml
identities:
  - backends: [analytics-db, search]
    name: app
    passwordSecretRef: {name: app-credentials, key: password}
resources: []
```

Exactly one of `backend` or `backends` is required; the list must be non-empty.
Each backend/principal pair has independent ownership and persisted password
version. One Secret read supplies consistent data to identities sharing that
Secret within a resolution. Removing a backend from the list removes its
identity declaration without deleting its account. Ranger and Artifact Keeper
currently reject explicit identities with a checked not-implemented error;
their existing principal ensure behavior from access declarations is separate.

PostgreSQL identities can also set `roleMemberships` to reconcile direct
cluster roles. Omit the field to leave memberships in place, or specify `[]`
to revoke the identity's direct memberships within the configured scope. See
the [PostgreSQL membership contract](../pact-postgresql/README.md#role-memberships)
for allowlists, inheritance, and examples.

### Target lists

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

## Controller behavior

- Startup lists all `DataAccess` resources and rebuilds previous applied state
  from `status.lastAppliedSpec`. It reconciles current active specs before
  starting the informer. Legacy finalizers are removed before backend writes.
  Core reconciles participating backends even when current and restored
  declarations are equal.
- A malformed declaration, an unavailable password Secret, or a reference error
  attributed to an individual grant during backend preparation (such as a missing
  required Artifact Keeper user) marks the declaring `DataAccess` as `Error`.
  Reconciliation uses that object's last successful declaration when available
  and applies the other valid declarations as an aggregate. If a backend needs
  an unavailable Secret or reference from an agreed declaration, the controller
  defers that backend and keeps its applied scope. Already applied siblings keep
  their successful `lastAppliedSpec`, but report `Pending` with a blocking reason
  while that backend is deferred, even when their generation was previously
  `Ready`. `observedGeneration` records the generation evaluated in that blocked
  pass. They return to `Ready` after a successful reconciliation. New or changed
  siblings that depend on that backend also report `Pending`. Independent
  backends can still reconcile.
- A failed Kubernetes catalog read, invalid restored status, or an unattributed
  startup backend failure prevents startup. A batch failure with several possible
  owners is logged without assigning its details to each object.
- Startup reconciliation repairs only scopes recoverable from current/restored
  declarations and backend configuration. Attempted scopes known only to the
  previous process are lost; interrupted compensation is not resumed.
- Add and changed-generation update events are processed in FIFO order. Updates
  that do not change `metadata.generation` normally do not trigger reconciliation.
  Informer resync also retries pending declarations and checks password Secret
  versions. A deletion timestamp
  takes priority over generation checks; status-only updates produced while
  cleanup is in progress do not enqueue repeated cleanup passes.
- Each event computes the cluster-wide desired state from the last successful
  snapshot of every resource. An event only replaces its own
  `namespace/name` snapshot after the core reports successful reconciliation.
- Status is written through the status subresource. Failed validation or
  backend reconciliation sets `phase: Error` and `observedGeneration` while
  preserving the last successful `lastAppliedSpec`. After a successful periodic
  pass, a `Ready` status that already matches the listed resource's UID and
  applied snapshot needs no per-resource status request.
- When a resource is deleted, the controller attempts to reconcile the remaining
  aggregate. A repeated delete callback is a no-op when the applied snapshot
  has already been removed.
- Shutdown stops accepting events, lets queued reconciliation work finish,
  stops the informer, and closes the Kubernetes client.

Required cluster-wide RBAC:

```yaml
rules:
  - apiGroups: ["com.example.ru"]
    resources: ["dataaccesses"]
    verbs: ["get", "list", "watch", "patch"]
  - apiGroups: ["com.example.ru"]
    resources: ["dataaccesses/status"]
    verbs: ["patch"]
```

Replace the API group above when configuring a different group. The controller
does not create or modify the CRD. Secret reads are only needed when identities
use `passwordSecretRef`. The controller reads each referenced Secret with a
named `get`; it does not need `list` or `watch` permission on Secrets. Grant
access with a Role and RoleBinding alongside the SealedSecret, restricted by
`resourceNames` to that Secret. The binding subject is the controller's
ServiceAccount, even when it lives in a different namespace:

```yaml
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: pact-read-app-credentials
  namespace: payments
rules:
  - apiGroups: [""]
    resources: ["secrets"]
    resourceNames: ["app-credentials"]
    verbs: ["get"]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata:
  name: pact-read-app-credentials
  namespace: payments
subjects:
  - kind: ServiceAccount
    name: pact
    namespace: pact-system
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: Role
  name: pact-read-app-credentials
```

The `Role` and `RoleBinding` can be managed by ArgoCD in the same GitOps
application as the SealedSecret. The Role restricts access to the Secret
object, not to an individual data key; use one Secret per credential when
separate key-level access boundaries are required. Do not add cluster-wide
`get secrets` permission to the controller role.

## Current scope

Registry resources for Artifact Keeper are wired end to end. Ozone and Trino
resources require a configured Ranger backend with a matching backend id.
The in-repository Helm chart is in [`charts/pact`](../charts/pact); it can
install a generic `DataAccess` CRD and the controller's RBAC. Service-specific
CRD schema validation and external backend deployments remain operator
responsibilities.

## Artifact Keeper end-to-end verification

The opt-in `KubernetesArtifactKeeperLiveIntegrationTest` uses a real isolated
Kubernetes API and Artifact Keeper 1.11.1. It covers named subjects/objects,
mixed users and service accounts, arbitrary backend IDs, flat CIDRs, status
persistence, updates and deletion cleanup. A second scenario starts two
separate controller JVMs and verifies restart restores and reconciles applied
state without rewriting already matching permissions. This is a graceful
restart test, not a hard-kill test during reconciliation. Run it using the `kubernetes` Compose profile described
in [INTEGRATION_TESTS.md](../INTEGRATION_TESTS.md).

A Kubernetes/Artifact Keeper scenario starts from a deleting resource held by
a legacy PACT finalizer and injects a cleanup failure. It checks that the API
completes deletion while the backend grants remain.

Repository recreation tests delete an AK repository, recreate its key with a
new ID, delete the DataAccess and create the same Kubernetes name with a new
UID. They verify that grants use the replacement repository and that old
physical permissions are removed. A separate startup case seeds a legacy
finalizer to keep the deleting object's last applied snapshot available.

Replacing one of two declarations with identical accesses leaves their
aggregate unchanged and does not force backend reconciliation. A separate live
test verifies this limit and repairs the recreated repository on controller
startup. When periodic reconciliation is enabled, a separate live case repairs
the same unchanged overlapping declarations without restart.
