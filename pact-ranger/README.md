# Apache Ranger

[Documentation](../docs/README.md) · [Configuration](#configuration) · [Access mapping](#access-mapping) · [Integration tests](#integration-tests)

`pact-ranger` reconciles a PACT backend state with policy state in one Apache
Ranger service. Each pass loads the configured Ranger ServiceDef and uses
its resource names, parent relationships,
recursive-resource support, access types, and optional data-mask/row-filter
definitions when compiling PACT `Access` objects. Compilation has no
service-type-specific Ozone or Trino branches.

The backend id identifies the service block used in PACT state (and in
`DataAccess.spec.resources`); it is an arbitrary instance name and need not
match the Ranger ServiceDef type. PACT discovers the type from the configured
Ranger service. Configure one backend per Ranger
service instance. PACT treats every policy in the configured
service as part of its authoritative state: policies absent from desired state
are deleted, and a same-name policy may be updated to match PACT's desired
policy. This is intentionally a service-wide, destructive scope; use a
dedicated Ranger service for PACT or explicitly accept that PACT owns all its
policies.

## Configuration

```yaml
backends:
  - id: ozone
    type: ranger
    config:
      base-url: http://ranger.example/service/
      username: pact
      password: "<secret>"
      service-name: ozone-cluster
  - id: trino
    type: ranger
    config:
      base-url: http://ranger.example/service/
      username: pact
      password: "<secret>"
      service-name: trino-cluster
      page-size: "100"
```

Required settings are `base-url`, `username`, `password`, and `service-name`;
`page-size` defaults to 100. The base URL is the Ranger `/service/` API root.
Credentials use HTTP Basic authentication. At reconciliation time, PACT loads
the named Ranger service, reads its ServiceDef type from that service, and
fetches that ServiceDef. `service-type` is not configured separately.

### Upgrading to full-service reconciliation

Remove `managed-only` from the configuration, even if its value was false.
Both values are rejected before client creation. PACT keeps the `managed`
label on generated policies for compatibility. Labels never restrict scope.
A policy matching a desired name is updated in place. All other undeclared
policies, including Ranger defaults, are deleted.

Before switching from label-only management, export the service policies,
declare every policy that must survive and stop all writers. Existing
`/all/` checkpoints remain valid. A pre-release v14 `/managed/` checkpoint
blocks reconciliation, including final cleanup. To opt in, back up the
store, verify the service GUID, numeric ID, type and name, then change only
the scope segment of that exact row's `unit_id` from `/managed/` to `/all/`
in `pact_store.unit_state`. Match the instance, backend, old unit ID and revision.
Expect exactly one row and no existing full-service checkpoint. Keep the
binding and state intact. This step is unnecessary for upgrades from v12.
Review dry-run updates and deletions before enabling apply.

## Access mapping

Resource target keys are matched to ServiceDef resource `name` values. A
permission map is keyed by those same names, for example
`permissions: { table: [select] }`. PACT compiles a separate policy at every
non-empty permission level and includes the resource's ServiceDef parent chain.
Access values are checked against the ServiceDef access types and any
resource-specific access type restrictions. `denyPermissions` compiles into
Ranger deny policy items.

`conditions` become Ranger `_expression` conditions and each
`validitySchedule` interval becomes a Ranger schedule in `Europe/Moscow`.
`override` maps to `isOverride`. `dataMask` and `rowFilter` are accepted only
when the loaded ServiceDef defines `dataMaskDef` or `rowFilterDef`. Their
required target fields, access types, and supported mask types come from those
definitions; the legacy mask values (`mask`, `showLast4`, `hash`, `custom`,
etc.) are mapped to Ranger's mask type names. They compile to policy types 1
and 2. Different transformations with the same policy identity share one
policy and remain separate policy items. Recursive resource flags use the
target convention `is<ResourceName>Recursive`, for example `isKeyRecursive`,
and are checked against `recursiveSupported`.

The Ranger backend/compiler and Kubernetes DataAccess compiler do not have an
Ozone/Trino/Kafka service allow-list. A new Ranger service can be used by
configuring a backend whose id matches the service block name in
`spec.resources`, and setting the name of an existing Ranger service.
Resource names, parents, and permissions are resolved
through its ServiceDef. The special `registry` service block remains reserved
for Artifact Keeper.

The CRD access shape stays the legacy shape: `users`, `permissions` and
`denyPermissions` are retained, with permission maps keyed by Ranger resource
names. Other Ranger service types can provide their own location map and
permission map without adding service-specific code. `dataMask` and
`rowFilter` are still top-level access fields as in the legacy contract, and
are accepted only when the Ranger ServiceDef provides the corresponding
definitions; no service name is hard-coded in the Ranger backend.

The ServiceDef is authoritative for supported Ranger access types. This is
broader than the legacy Ozone permission enum: current Apache Ranger's Ozone
ServiceDef also exposes `read_acl`, `write_acl`, and `assume_role`. The generic
DataAccess compiler intentionally does not impose those old service-specific
enums; values are checked against the configured service's ServiceDef.

Policy names are deterministic. Scope includes every policy in the configured service.

Before creating or updating desired policies, PACT ensures every user referenced
by their allow, deny, data-mask, or row-filter items exists in Ranger. It uses
Ranger's user-name lookup endpoint and creates a missing Ranger user with a
cryptographically random password, active status, and visibility enabled,
matching legacy behavior. The password is not persisted or logged; these users
are only principals in Ranger policies and do not need to authenticate to
Ranger.

Explicit identities fail with a checked not-implemented validation error
before policy writes. This is separate from the access-driven Ranger user
ensure behavior above.

The Ranger service account needs permission to read the configured service,
ServiceDefs, policies, and Ranger users, and to create users and policies and
to update/delete policies for the configured service.

## External lifecycle and repair

Ranger policies refer to native resource strings and principal names, rather
than HDFS/Ozone/Trino/Kafka object UUIDs. Recreating an external path, table or
topic under the same name retains the policy's name-based meaning; PACT does
not query those applications' object catalogs or prove their enforcement.
Ranger policy IDs are physical CRUD identities: apply/cleanup reads current
policies and never relies on a stale ID saved during preparation.

Every pass reads the configured service type and ServiceDef
and recompiles its target declaration before user or policy writes. A service
type changed since preparation requires a fresh reconciliation; disappeared or
invalid privileges fail before writes. Access-driven user ensure also runs for
matching policies, allowing a removed Ranger user to be restored on an actual
apply without rewriting the policy. These accounts remain after cleanup.
Every pass checks unchanged declarations too. Kubernetes may schedule
additional passes with `reconciliation-interval-millis`. Failures reading
the service, definition or policy catalog stop writes.

## Reconciliation and recovery

`RangerBackendFactory.create` supplies one SimpleUnit per service.
Each pass reads the current service definition and policies.
Use a stable endpoint per instance ID. The key includes service ID, type,
and name. Discovery requires an exact name and numeric ID.
The service GUID binds the instance in the store. A missing GUID blocks it.
An unused instance is skipped. Removing the last declaration after adoption
clears in-scope policies and retains users even after a lost first response. Explicit identities, empty
per-source entries and standalone resource scopes are rejected.

Registration reads the ServiceDef. Every reconciliation validates the aggregate
against the current definition, even when declarations are unchanged.
Preview lists policy changes and warns about possible user creation. Apply
revalidates the service and definition, finishes the accepted service batch and reads
policies back before confirmation. Run one writer and force reconciliation
after external changes. Service IDs alone cannot detect endpoint replacement.
Ranger 2.9 can omit empty `groups` and `roles` arrays on policy items.
Comparison treats these omissions as empty lists for allow, deny, mask and
row filter items. Non-empty groups and roles still participate in the diff.

The policy catalog must identify the configured service on every policy. A missing or mismatched
service blocks the entire pass before user or policy writes. Policy comparison
includes allow and deny exceptions and additional resource maps. Since PACT does
not declare these fields, existing non-empty values are removed when reconciling
a policy to its declared form. Missing, null and empty arrays are equivalent.

## Integration tests

Policy catalog reads check all supported envelopes, duplicate IDs, changing
totals and premature termination. A short page with a larger advertised total
does not terminate the read. Without `totalCount`, PACT advances by the number
of policies returned until it receives an empty page, even when the server
caps the requested page size. Failed/incomplete reads stop before mutations.
PACT verifies policy/API behavior; enforcement inside HDFS/Ozone/Trino/Kafka is
Ranger's responsibility. See [diagnostics](../docs/development/diagnostics.md) for logging.

Unknown configuration keys now fail initialization. Use `service-name` to select
the service; its type is read from Ranger, so a stale `service-type` key should
be removed rather than retained as an ignored setting.

See the [shared test contract and coverage map](../docs/development/testing.md) for unit coverage,
including pagination, lost-response recovery and safe error handling.
Adapter errors retain HTTP status, operation and sanitized server/parser details.
Passwords and authentication material are masked; users, resources and policies
remain available for diagnosis.

With `-Dpact.integration=true`, `RangerLiveIntegrationTest` exercises HDFS,
Ozone, Trino, and Kafka ServiceDefs through a live Ranger API. The Ozone test
creates a key policy, the Trino test creates a table policy, and the Kafka test
creates a topic policy; each verifies service type, resource hierarchy,
principal, access types, managed label, update, idempotence, and cleanup. These
tests do not require the Ozone, Trino, or Kafka applications to be running.
Use empty dedicated services outside disposable Compose fixtures. See
[`docs/development/integration-tests.md`](../docs/development/integration-tests.md) for configuration and the
local Compose setup.
