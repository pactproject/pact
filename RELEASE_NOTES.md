# PACT 14

- Chart 3.0.0 requires a pre-provisioned PostgreSQL State Store and its Secret.
  Keep installation and backend IDs stable. See the [chart guide](charts/pact/README.md).

- Elasticsearch rejects `reconciliation-mode`. Declare all assignments before
  startup, including shared roles for identity-only users. Grant the controller
  cluster `monitor` for UUID checks. Pilot v1 user checkpoints require review.
  See [Elasticsearch upgrade steps](pact-elasticsearch/README.md#upgrade-from-pact-12).
- Backends register units with the PACT 14 SPI. Rebuild every plugin.
  Unit preview returns display text. Apply returns an optional checkpoint.
- `pact-preview` prints text and exits successfully even when the forecast
  includes warnings. HTTP consumers should read `units[id].preview`.
  The [preview API](docs/pact-preview-api.md) no longer publishes a SQL script
  or a machine-readable completeness flag.
- Each pass checks live permissions. Successful units remain applied after
  peer failures. Recovery uses the current source and PostgreSQL checkpoints.
- Kubernetes reports errors in `status.errors`. Old snapshots are ignored.
  Unroutable declarations identify the blocked pass in status and logs.
  Helm enables HTTP probes on pod port 8081 by default.
- Ranger rejects `managed-only`. Review the whole service before upgrade,
  including default policies. Undeclared policies are removed.
- PostgreSQL reconciles managed defaults and existing objects together.
  **Removing the last database declaration now cleans up managed grants.**
  Roles and owners survive.

Before upgrading from 12, read the [deployment guide](docs/run-14.ru.md)
and [PostgreSQL scope rules](pact-postgresql/README.md).

# PACT 13

## Changes

- PostgreSQL now resolves declaration selectors against consistent catalog plans,
  coordinates overlapping writers, and can preview the resolved state and SQL
  through `pact-preview` or its HTTP API. Preview remains read-only. Direct ACLs,
  ownership, identity and membership handling follow the updated PostgreSQL policy
  contract; see `pact-postgresql/SPEC.ru.md` and the module README.
- Artifact Keeper repository and project selectors support wildcard names;
  matching remains scoped to the configured instance and valid selectors with no
  matches contribute no grants.
- Kubernetes adds an optional selective periodic reconciliation setting,
  `reconciliation-backends`, to force unchanged participating backend instances.
  The new Helm chart can optionally install a PrometheusRule and kube-state-metrics
  custom-resource config for DataAccess Error alerts.
- DataAccess finalizers are removed from the provider contract. Deletion proceeds
  independently of backend cleanup, so upgrade operators should check any failed
  cleanup before removing the old controller.
- PACT API/application release is 13. Artifact Keeper is 1.0.2, Kubernetes 1.0.4,
  and PostgreSQL 1.0.5; unchanged plugin versions remain independent. Helm chart
  2.0.0 defaults to image 13 because the provider configuration contract changed.

- PostgreSQL reduces repeated catalog scans, Kubernetes source reads and
  connections when all databases in a backend already match the desired ACLs
  and owners. PACT still checks current source before applying corrections.
- PostgreSQL reconciles direct grants across all grantors in each database
  named by a current declaration. Removing the last reference releases that
  database with its existing grants and owners. Object names support selectors.
  Matching declarations combine their grants, and `denyPermissions` subtracts
  direct privileges. Explicit ownership is reconciled separately.
- Replace PostgreSQL `defaultPrivileges` rules with grants on matching objects.
  Native PostgreSQL default ACLs remain in place.


## Upgrade from 12

Deploy image `13` with all bundled plugins rebuilt against API 13. Remove
`finalizers-enabled` from Kubernetes provider configuration and Helm overrides;
the key is no longer supported. DataAccess deletion no longer waits for backend
cleanup, so inspect existing failed cleanup before upgrading. If recreating
DataAccess resources, pause GitOps, stop the old writer, retain identity Secrets,
remove only PACT's finalizer from verified terminating objects, wait for deletion,
then recreate the entire declaration set before restarting the writer. Check
current-generation Ready statuses and application access. The disposable
[upgrade rehearsal](INTEGRATION_TESTS.md) covers startup with old applied snapshots.

Review PostgreSQL declarations against the current authoritative policy contract,
particularly removed default-privilege and reconciliation options. Use an
explicit in-scope empty policy when revoking direct grants; removing the final
database reference releases it with its current ACLs and owners. See the PostgreSQL
module README and policy specification for the complete migration details.

---

# PACT 12

## Changes

- PostgreSQL reconciles direct `USAGE` grants on the extension-provided
  `dblink_fdw` wrapper and developer-created foreign servers. PACT does not
  install extensions, create or alter servers, or manage user mappings. The
  PostgreSQL README now documents PostgreSQL 18 SCRAM pass-through, exact
  runtime grants, and a two-argument `dblink(text, text)` query example.
- Legacy `userMapping` declarations remain readable for compatibility but are
  ignored. Existing mappings created by PACT 11 remain in PostgreSQL and need
  operator-managed removal if no longer required.
- PostgreSQL plugin is 1.0.4. Helm chart 1.2.1 defaults to image 12; other
  plugin versions are unchanged.

## Upgrade from 11

Use the bundled PostgreSQL plugin rebuilt for this release. Review declarations
that include `userMapping`: PACT 12 no longer creates, updates, or removes those
mappings. Remove mappings created by PACT 11 manually if they are no longer
needed. Declare direct server `USAGE` and wrapper `USAGE` explicitly where
required; authoritative reconciliation can revoke undeclared direct grants in
participating database scopes. See the PostgreSQL module's [dblink guide]
(pact-postgresql/README.md#postgresql-18-dblink-scram-pass-through).

For SCRAM pass-through, keep the application's original password for its local
PostgreSQL login. The PACT identity Secret must contain the same precomputed
SCRAM verifier on both clusters; the verifier is not the application's login
password.

---

# PACT 11

## Changes

- Kubernetes supports opt-in periodic reconciliation through
  `reconciliation-interval-millis`, default `"0"` (disabled). `"300000"` enables
  a five-minute fixed delay. Each pass reads current DataAccess and Secret state
  and forces participating backends through ordinary prepare/apply/compensation,
  including unchanged declarations and retained cleanup/recovery scopes.
- Resource events and periodic passes share one serial worker. Failed passes
  preserve successful status snapshots and retry on the next interval. Deleting
  resources are excluded from desired state; their finalizers are released only
  after successful cleanup when enabled. Shutdown cancels the timer and drains work.
- Status snapshots use exact array replacement and resource-version checks.
  Periodic status writes are guarded by source UID/generation; queued events
  refresh current source to avoid replaying a spec older than a periodic pass.
- The Kubernetes controller isolates invalid declarations and unavailable references
  when it can identify the owning DataAccess. It retains the last successful
  declaration, defers backends whose retained state cannot be prepared safely,
  and continues applying declarations for independent backends.
- Kubernetes password Secret references can include an explicit namespace.
  The target Secret must authorize the DataAccess namespace through its
  `<group>/password-secret-from` annotation. The controller reads the named Secret.
- PostgreSQL identities can reconcile direct role memberships in authoritative
  mode on PostgreSQL 16 or later. An optional backend allowlist limits the
  roles in scope. Omit `roleMemberships` to leave memberships alone or use an
  empty list to clear direct memberships within scope.
- PostgreSQL `foreignServer` targets support passwordless `userMapping.remoteUser`
  and direct `USAGE` grants on a developer-provisioned `dblink_fdw` server.
  PostgreSQL 18 SCRAM pass-through uses a shared, precomputed verifier supplied
  through the existing `passwordSecretRef`.
- API adds `StateReconciler.reapply`; unsupported custom reconcilers fail
  explicitly. The application forwards it to `PactCore.reapply`, which bypasses
  equality while preserving backend ordering, scope and compensation.
- Kubernetes plugin is 1.0.3. Helm chart 1.2.0 defaults to image 11; other plugin
  versions are unchanged.

## Upgrade from 10

Use the bundled plugins rebuilt against API 11. Periodic behavior is disabled
unless configured; filesystem remains one-shot. In Helm values, set
`pact.stateProvider.config.reconciliation-interval-millis: "300000"` and restart
the controller. Repeated passes enforce each backend's existing authoritative
scope, so declare all intended permissions and use one writer per overlapping
scope. Unused configured backends still receive no empty state.

See the PostgreSQL module's [role membership](pact-postgresql/README.md#role-memberships)
and [dblink](https://github.com/pactproject/pact/blob/image-v11/pact-postgresql/README.md#scram-pass-through-with-dblink)
examples.
Both features opt in through explicit declarations and require authoritative
mode. Plan a handover for any existing manually created user mappings.

Same-name repository recreation can be repaired without changing DataAccess or
restarting PACT, including identical overlapping declarations. Explicit old IDs,
missing desired references and failed/incomplete catalog reads still fail closed.
Timer retries do not persist failed-compensation scopes across process restarts
or guarantee deletion cleanup with finalizers disabled.

---

# PACT 10

## Changes

- Kubernetes finalizers can be disabled with provider config
  `finalizers-enabled: "false"`. The default remains enabled. Opt-out removes
  existing PACT finalizers, including deleting resources, before backend cleanup;
  other controllers' finalizers are preserved.
- Artifact Keeper compares repository grants using native target IDs. Grants
  referencing deleted repositories participate in authoritative cleanup by
  permission ID instead of blocking the whole backend on a missing name.
  Named declarations resolve to recreated repositories' current IDs on apply.
  Missing/ambiguous desired references and failed catalogs still prevent writes.
- Added external lifecycle regressions for rename, ID-looking names, duplicate
  orphan rows, recreation between prepare/apply and compensation. Live tests
  verify private repository downloads before/after recreation/startup repair and
  real Kubernetes finalizer opt-out, including failed startup cleanup.
  The repository-recreation/delete/recreate DataAccess chain is tested in both
  finalizer modes, including startup cleanup and overlapping declarations.
- Shared backend contract B12 defines reference lifetime, typed identity,
  orphan cleanup, catalog failures, compensation and repair triggers. Lifecycle
  regressions now cover all backend native models, with concrete remaining
  limits recorded in TESTING.md.
- PostgreSQL validates desired grant/default/identity references before identity
  writes and rechecks them on apply. A removed previous database no longer blocks
  remaining-database cleanup; only exact native database-not-found is skipped.
- Ranger rechecks the service type and ServiceDef before apply/compensation and
  ensures declared users even when policy content already matches. A removed
  user can be restored on actual apply without a policy rewrite.
- Artifact Keeper plugin is 1.0.1, Kubernetes plugin is 1.0.2, and Helm chart
  1.1.2 defaults to image `ghcr.io/pactproject/pact:10`. PostgreSQL is 1.0.3 and
  Ranger is 1.0.1; the other plugin versions remain unchanged.

## Upgrade from 9

Rebuild/use the bundled plugins with PACT API 10. Declaration formats and
authoritative scopes remain unchanged. Artifact Keeper can now remove orphan
repository grants in its existing instance-wide scope, so review the complete
desired declaration before reconciliation. Correct references to repositories
that are still missing; restarting cannot make an invalid desired name valid.

External recreation alone does not trigger reconciliation. Startup reapplies
current declarations; after successful startup, equal declarations remain
skipped. This release does not introduce periodic drift repair.

Keep finalizers enabled to retain deletion cleanup guarantees. If explicitly
opting out, restart the controller to remove existing markers. Deletion then
uses best-effort cleanup; a backend failure, missed event or offline controller
can leave external grants after the DataAccess/status has disappeared.
Re-enabling finalizers cannot reconstruct deleted snapshots. To confirm
revocation, reconcile an empty access declaration successfully before deletion.

---

# PACT 9

## Changes

- The new Grafana backend reconciles existing users' direct folder/dashboard
  ACLs in one organization, through both filesystem and Kubernetes declarations.
  It supports exact names and UIDs, authoritative replacement within declared
  object scope, preflight validation and previous-declaration compensation.
  Users must already exist; account registration/OIDC linking and data-source
  authorization remain outside its scope. Native tests target Grafana 13.3.0.
- Startup reconciliation reapplies the current declaration to every backend in
  current or restored state, including equal declarations. Kubernetes validates
  and applies the complete aggregate of active specs before informer events.
  Configured backends absent from both states remain untouched. After a successful
  startup pass, unchanged declarations are skipped as before.
- PostgreSQL supports explicit `ownership: [database, schema, table, sequence,
  function, procedure]` constraints. The access principal becomes the owner of
  the selected concrete levels. Ownership requires authoritative mode and a
  superuser connection. Existing declarations without ownership retain their
  ownership behavior.
- PostgreSQL ownership changes precede creator-derived defaults and ACL
  reconciliation. Canonical reference/owner conflicts and dependent sequence
  constraints fail before identity writes. Owner ACL cleanup also works when
  the recorded grantor lacks schema USAGE, without retaining extra schema access.
- Helm chart 1.1.1 defaults to image `ghcr.io/pactproject/pact:9`.

## Upgrade from 8

Review the complete desired declaration before restarting. Startup now performs
real reconciliation even when YAML matches restored status: authoritative
backends can revoke manually added, undeclared permissions within their scope.
Changes to backend configuration also take effect during that startup pass.

Use plugins rebuilt against PACT API 9; the image bundles its matching plugins
and dependencies. Plugin module versions remain independent of the application
release number. The shared plugin transaction API has not changed.

For PostgreSQL, no ownership constraint means no owner changes. Removing the
last ownership declaration leaves the current owner in place. There is no
fallback owner or recursive adoption of database/schema children. PostgreSQL's
native table-owned serial/identity sequences still follow their table owner.
An ownership-only declaration still participates in the usual authoritative
database ACL scope; include every required grant in desired state.

Compensation restores only explicitly declared previous owners. A committed
first owner assignment can survive compensation when previous ownership was
unspecified. Original-owner snapshots are not stored.

## Recovery limits

Startup reconciles the current source; it does not resume interrupted rollback.
Repair is limited to scopes recoverable from current/restored declarations and
backend configuration. Attempted scopes known only to a lost process and unknown
original owners cannot be reconstructed. Kubernetes restores successful specs
from status; filesystem applied history remains process-local.
