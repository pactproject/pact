# PACT Artifact Keeper backend

## PACT 14 unit execution

`ArtifactKeeperBackendFactory.create` creates the unit backend. Pass the current declarations for one configured backend ID, one
`Declaration<PactState>` per source. The single `permissions` unit owns the
entire permission collection. Each pass rechecks the live permission collection.
Merge overlapping accesses across sources before
diffing. Explicit identities, empty declarations, empty resource scopes and
missing or empty action sets fail validation. Replace empty access rules with
explicit grants or deliberately remove the source after reviewing cleanup.

An empty source list without history does nothing. The admin token must be
able to read the local peer UUID from GET /api/v1/peers/identity. After
adoption, an empty list revokes all permissions including unmanaged rows,
even if the first write was interrupted.
Accounts survive. Release the checkpoint only after a fresh read confirms
cleanup. A selector with no matches still participates in the authoritative
diff under the existing selector rules.

Preview, validation, apply and verification each share one catalog per pass
across all sources. Preview counts physical permission writes and missing
service accounts. Apply accepts the whole permission batch at begin, then
reads the service again only if changes were needed. A failure or lost acknowledgement during apply leaves
accepted participation. Reconcile fresh input and live permissions on retry.
Only participation is persisted. Keep a single writer and a stable physical
endpoint per ID. Readback checks permissions, not effective content access.

`pact-artifact-keeper` reconciles Artifact Keeper permissions for all target
types, including `repository`, `artifact`, `project`, `group`, `system`, and
`global`. Its configured backend instance is the authoritative source of
truth for the permissions returned by the Artifact Keeper `GET
/api/v1/permissions` endpoint: a permission absent from PACT's desired state is
deleted. The integration currently does not have a preserve-unmanaged mode.
Scope the configured Artifact Keeper instance accordingly.

## Current PACT model

The Kubernetes `registry: {name: repository-name}` form still maps to a
repository. The generic `registry: {type: artifact, id: <UUID>}` form addresses
any target type by its exact type string and UUID. In filesystem state, use
`target: {repository: repository-name}` or `target: {type: artifact, id: <UUID>}`.
PACT does not reinterpret `artifact` as a repository, or map arbitrary target IDs
to repository names. The server accepts open target strings, so PACT also
preserves unfamiliar target types.

The existing `<backend_id>.name` form works with any configured Artifact Keeper
backend ID, and `users` can mix human names and `svc-*` service accounts without
adding `principal-type`. For example:

```yaml
resources:
  - company-registry:
      name: repository-a
    access:
      - users: [alice, svc-build]
        permissions: [read]
```

The backend accepts `name` as a repository-name alias and `permissions` as an
`actions` alias. Conflicting `actions` and `permissions` are rejected.

An access lists principals and the `read`, `write`, `delete`, and `admin` actions.
PACT resolves usernames and repository names to Artifact Keeper IDs before
creating permissions. Existing principals are classified using server account
metadata, even when their username starts with `svc-`. The backend requires the
boolean `is_service_account` field from `/users`; it does not fall back to a
separate service-account listing.
An absent principal beginning with `svc-` is created through the service-account
API; an absent principal with any other name is rejected. The backend does not
manage identity passwords or API tokens, and retains created service accounts
when their permissions are removed.

Within PACT, service-account grants always have the logical type
`service_account`, which is also the type used for new permission writes.
Previously stored `user`-typed grants naming a service account are normalized
on read and preserved when their actions already match. If both wire types
exist, revocation deletes every matching permission ID. Missing or invalid
`is_service_account` metadata fails state loading instead of guessing an
existing account's type.

All four principal types are supported: `user`, `service_account`, `group`,
and `anonymous`. Set `principal-type` in access attributes when needed;
user/service-account classification for existing accounts still comes from
server metadata. Group principals accept group names or UUIDs; PACT does not
create groups or manage memberships. Anonymous principals use the nil UUID
and may only grant `read` on repository or project targets.

Optional `allowed_cidrs: [...]` directly in the
access entry restricts a grant by client IP. PACT preserves this restriction when
reading, diffing, creating, and retrying grants. Empty CIDR lists, malformed
CIDRs, unknown access attributes, and conflicting CIDR restrictions for the same
principal and target are rejected. Nested `conditions` is not accepted in Artifact
Keeper declarations. Anonymous and IP-restricted desired grants require `current`.

Example Kubernetes `DataAccess.spec`:

```yaml
resources:
  - registry:
      type: project
      name: payments
    access:
      - users: [release-readers]
        principal-type: group
        permissions: [read]
        allowed_cidrs: [10.0.0.0/8]
```

### Names and explicit IDs

Name matching is case-sensitive. PACT resolves every desired reference before
changing permissions and rejects missing required references and ambiguous exact
matches. Repository and project selectors can match zero or more targets, as described
below. A name and an ID resolving to the same object produce the same grant; switching forms
does not recreate it. Catalogs are loaded only when needed and only cached within
one reconciliation, so renames and new objects are visible on the next apply.

| Object or subject | Named form | Explicit ID form |
| --- | --- | --- |
| Repository target | `{name: releases}` or `{type: repository, name: releases}`; repository key or unique display name | `{type: repository, id: <UUID>}` |
| Project target | `{type: project, name: payments}`; project key or unique display name | `{type: project, id: <UUID>}` |
| Group target | `{type: group, name: developers}` | `{type: group, id: <UUID>}` |
| Artifact target | `{type: artifact, repository: releases, path: org/app.jar}` | `{type: artifact, id: <UUID>}` |
| User/service-account subject | `users: [alice, svc-build]` | UUIDs in `users`; existing account metadata determines type |
| Group subject | `users: [developers]` with `principal-type: group` | UUIDs with the same principal type |

Artifact `name` is also accepted in place of `path`, but it denotes the complete
relative artifact path, not a basename search. Repository scope is required.
An optional `version` selects a revision number or label on version-enabled
repositories; without it the server resolves HEAD. Different repositories and
versions are resolved separately. No artifact-name lookup uses fuzzy search.
If a revision selector is supplied, the returned revision/label must match it;
PACT rejects a response that silently fell back to HEAD.

```yaml
resources:
  - company-registry:
      type: artifact
      repository: releases
      path: org/example/app/1.0/app.jar
    access:
      - users: [release-readers]
        principal-type: group
        permissions: [read]
```

`{type: system}` and `{type: global}` use the nil UUID without a catalog lookup;
their optional `name` must equal the type. Unfamiliar target types still require
an explicit UUID. Anonymous subjects remain the nil principal with read-only
repository/project grants. Resolving a name never creates groups, projects,
repositories, or artifacts, and never adds group memberships.

Project names, group names, and repository-qualified artifact paths with
optional `version` selectors use the current API contract. Explicit IDs
continue to avoid optional catalog reads.

Names are configuration references, not durable snapshots of an object ID.
Reusing a name for another object changes what the next reconciliation targets;
use an explicit ID when the declaration must remain bound to one object.

Repository and project names accept full-string selectors: `*` matches zero or more
characters, `?` matches one character, and `\*`, `\?`, and `\\` escape
those characters. Matching is case-sensitive and applies to keys and display
names. The legacy repository target forms and the generic
`{type: repository, name: value}` and `{type: project, name: value}` forms share
this syntax. An exact selector matching multiple objects fails. Wildcard
selectors select every matching object. No match is valid and produces no grant
for that selector, so an object created later can match during a subsequent
forced reconciliation. Explicit IDs remain exact UUIDs. An explicit project ID
continues to bypass the optional project catalog. Group names and artifact
repository references retain exact matching.

Every reconciliation reads the complete catalog for the selected target type
before resolving a selector. An incomplete or failed catalog read blocks all permission writes and
cleanup. Overlapping selectors and name/ID-equivalent declarations resolve to
the same native target IDs and merge actions only when their restrictions are
identical; conflicting `allowed_cidrs` values fail before writes. The existing
authoritative scope remains the entire configured Artifact Keeper permission
collection, so an unmatched desired selector does not narrow cleanup scope.

Artifact Keeper deny rules
and conditional policy expressions are not currently represented: PACT supports
allow actions with optional `allowed_cidrs` only. Supporting deny conditions
requires a separate declaration model and server enforcement tests; it must not
be inferred from or merged into CIDR restrictions.

### Repository deletion and recreation

Permissions are compared using the native target type and ID. A stored
repository permission whose target ID is absent from the complete repository
catalog remains part of the authoritative diff. PACT deletes that orphan by
its permission ID and logs `action=delete_orphan_permission` with the old target
ID. It does not guess the deleted repository's name or treat its permission as
a grant on a newly created repository with the same name. All physical orphan
permission IDs participate in cleanup, including duplicate grants.

On the next apply, a named declaration resolves to the recreated repository's
new ID and creates the requested grants there. A grant already matching that
new ID is retained. An explicit old repository ID or an ambiguous exact
repository name fails validation before any permission or account writes,
including orphan deletion. An unmatched repository name contributes no desired
grants. Failed or incomplete catalog reads
also stop reconciliation; they are never interpreted as an empty catalog.
Each pass re-resolves names against the current catalog. Replacing a
repository outside PACT does not itself trigger a pass. Kubernetes can
complete deletion while permission cleanup is still pending.

Kubernetes can enable `reconciliation-interval-millis` (default `0`, disabled).
Each periodic pass reads current source and Secrets and re-resolves names through
the unit for this instance. A same-key replacement is then repaired
without a spec change or restart, including overlapping DataAccess declarations.
Missing required references, ambiguous exact matches and incomplete catalogs prevent writes;
the next interval retries. An explicit old UUID never follows the replacement.

For a repository selected by a still-valid name/key, deleting its only
DataAccess and then creating it again is a supported repair path: deletion
reconciles the aggregate without those grants, and creation resolves the new
repository ID. Wait for the old DataAccess to disappear before recreating the
same Kubernetes name. Backend cleanup runs asynchronously after deletion.
A declaration pinned to the old repository ID must be updated to the new ID.

If another DataAccess still requests the same permissions, removing just
one retains access. The next pass also checks for repository replacement.

Regression tests cover stable-ID rename, keys equal to another target's UUID,
duplicate orphan grants, preflight/apply changes and retry. A live
enforcement scenario deletes/recreates a private repository under the same key,
verifies a new ID and denied downloads before repair, then checks startup repair,
name/ID equivalence and revocation. Fake tests force orphan rows independently of
the server's cascade behavior.
Real Kubernetes/AK tests also cover delete/recreate, startup with a deleting
resource held by a legacy PACT finalizer, and the unchanged overlapping-state
case followed by startup repair. With periodic reconciliation enabled, live tests
verify replacement-ID repair in the same process with unchanged overlapping specs.

Filesystem access uses `principal`, `resource.backendId`, `resource.target`,
and `attributes` (`actions`, `principal-type`, and optional `allowed_cidrs`), as
shown in the [filesystem fixture](../integration/e2e/desired-state.yaml).

Existing permissions of all target types participate in the normal authoritative
diff, including deletion when absent from desired state. Add grants you intend
to retain to desired state before upgrading; no manual deletion is needed to
work around the former `Unsupported Artifact Keeper target type: artifact`
error.

## API compatibility and configuration

Starting with image **1.0.7**, PACT supports only the current API contract,
tested against Artifact Keeper **1.11.1**. Omitted `api-profile` defaults to
`current`; explicitly setting `current` is also accepted. The retired
`api-profile: legacy` throws an exception during backend initialization,
before any API request. Other unknown profile values are rejected as well.

Image **1.0.6** is the last release supporting Artifact Keeper 1.5.1. To migrate,
upgrade the server to 1.11.1, remove `api-profile: legacy` (or change it to
`current`), then deploy the new PACT image. Existing repository declarations,
mixed `users` lists, and stored user-typed service-account grants remain valid.

```yaml
backends:
  - id: registry
    type: artifact-keeper
    config:
      url: ${ARTIFACT_KEEPER_URL}
      token: ${ARTIFACT_KEEPER_TOKEN}
      api-profile: current
```

`per-page` remains optional and defaults to `100`. PACT does not guess API
behavior by retrying writes after `400`/`403` responses. The checked server
release is 1.11.1; compatibility with other releases requires checking their
contract and authorization behavior, not just their version number.

Service-account creation uses
`POST /api/v1/service-accounts` with `{"name":"build"}` and returns the account's
`id` and `username` (`svc-build`). The create response does not need an
`is_service_account` field because the endpoint establishes its type.
PACT checks the returned username and ID before granting permissions. It
rejects an empty ID, an ID already present in the catalog or another newly
ensured account, and a response for a different username. A created account
can remain after a failed response check. The next pass reads the catalog again.

For an already tracked scope with a matching live permission set, PACT reads the
catalog once and checks the source checkpoint before returning. A change to
the service after that read is detected on the next reconciliation. New scopes,
changes and final cleanup still re-read the catalog after beginning the unit.

Artifact Keeper 1.11.1 validates the principal type against account metadata on
permission writes: `user` cannot name a service account. Previously stored
`user` grants for service accounts still work, so PACT preserves them on read.
This distinction is implemented in the tagged
[1.11.1 permission service](https://github.com/artifact-keeper/artifact-keeper/blob/v1.11.1/backend/src/services/permission_service.rs).

The backend credential needs administrator authorization and the scopes required
to list users/repositories/permissions and create/delete permissions and service
accounts. In 1.11.1, an admin-owned API token must also carry `admin` (or `*`) to
retain administrator authority; narrow artifact scopes alone do not suffice.
See the tagged [authentication middleware](https://github.com/artifact-keeper/artifact-keeper/blob/v1.11.1/backend/src/api/middleware/auth.rs).
A `403` indicates an authorization problem, not a reason to switch API profiles.
A service account can be created successfully before its permission request
fails, so inspect the failed endpoint and the nested HTTP error.

Preparation compiles and resolves desired references read-only, before core
applies any backend. No accounts or permissions are created in preparation.
Apply reloads actual state and rechecks references before permission writes,
because successful preparation cannot prevent concurrent catalog changes.
Explicit identities fail with a checked not-implemented validation error;
access-driven creation of absent `svc-*` service accounts remains supported.
After a lost response the next pass reads the permission collection again
and applies current grants. Accounts survive removal of permissions.

### Permission JSON contract

The permission create/list JSON contract in PACT matches the tagged Artifact
Keeper 1.11.1 server API: create uses `principal_type`, `principal_id`,
`target_type`, `target_id`, and `actions`; list returns those fields under
`items` and `pagination.total_pages`. The upstream request requires principal
and target IDs to be UUIDs. PACT resolves named repositories, projects, groups,
artifacts, and user/service-account references before writes, and forwards
explicit generic target UUIDs directly. Current-profile requests also carry
`conditions: {allowed_cidrs: [...]}` when configured; this is the server's JSON
contract, while PACT declarations use the flat `allowed_cidrs` attribute. Local
HTTP contract tests protect these shapes.

Each application uses its own immutable actual-state catalog and a local cache
for newly ensured service accounts; the backend retains no mutable working state
between calls. Catalog reads reject repeated IDs, inconsistent totals, empty
intermediate pages and failed/malformed later pages before mutations. Projects
use the server's unpaged contract and reject an advertised incomplete result.

One logical HTTP request, including all `429` attempts and waits, has a 30-second
budget. At most three retries are allowed, with waits no longer than five seconds
each. A larger server-requested delay fails immediately rather than retrying
early. HTTP-date/ISO `Retry-After`, seconds and `X-RateLimit-Reset` are handled;
interruption is propagated and lost-response writes are not blindly retried.
See [DIAGNOSTICS.md](../DIAGNOSTICS.md) for logging requirements.

Unknown configuration keys fail initialization. Use the documented `url`,
`token`, `per-page` and `api-profile` keys; previously ignored misspellings must
be corrected before upgrading.

The [shared test contract and coverage map](../TESTING.md) links the compiler,
resolver, adapter, transaction and enforcement tests and records remaining gaps.
Adapter errors retain HTTP status, operation and sanitized server/parser details.
Passwords and authentication material are masked; users, resources and permissions
remain available for diagnosis.

CI and opt-in live tests cover Artifact Keeper 1.11.1,
including service-account creation, repeated reconciliation, grant revocation,
and actual access to a private repository with a service-account token. Unit
tests also cover stored user-typed service-account grant normalization and
retry after a partially applied change. The live test deletes its private repository and revokes its
test token, retaining only the uniquely named service account. See
[integration instructions](../INTEGRATION_TESTS.md). Run the tests against the
actual deployed release before expanding compatibility claims. The permission
contract is pinned at the
[Artifact Keeper 1.11.1 permissions handler](https://github.com/artifact-keeper/artifact-keeper/blob/v1.11.1/backend/src/api/handlers/permissions.rs).

## Target semantics

Supporting permission CRUD does not change Artifact Keeper's enforcement rules:

- Repository permissions govern repository content; project permissions can
  be inherited by repositories assigned to that project.
- A `group` target governs group administration. It does not add the principal
  to that group. A `group` principal refers to the group's existing members.
- System administrative checks use `type: system` with the nil UUID.
- `artifact`, `global`, and unfamiliar targets round-trip through the permission
  API. This does not establish that every content endpoint checks those grants,
  or that `global` means access to all repositories. Use the server's documented
  scope for the operation being authorized.

The live suite checks create, read, update, repeated apply, and removal for every
listed target type plus an unfamiliar target string. The current profile also
checks conditions and group/anonymous principals. Content authorization
with a service-account token is verified separately on a private repository.
These CRUD checks do not claim individual-artifact enforcement.

Additional current-profile live tests verify actual artifact downloads from
allowed/denied TCP source IPs, resistance to untrusted forwarding headers,
project inheritance across two repositories and denial outside that project,
and immediate revocation. In 1.11.1, an artifact-only grant does **not** allow
downloads from a private repository: the content route still requires a
repository/project grant. A characterization test preserves this distinction.
Another test injects a real HTTP failure after a successful permission deletion
and checks convergence on retry with current permissions and CIDRs.
The Kubernetes E2E additionally checks named YAML and persisted state across
two controller JVMs. See the integration instructions for the disposable stack.

## Primary references

- [1.11.1 permission service: principal validation, target matching, project
  inheritance and conditions](https://github.com/artifact-keeper/artifact-keeper/blob/v1.11.1/backend/src/services/permission_service.rs)
- [1.11.1 permission handlers](https://github.com/artifact-keeper/artifact-keeper/blob/v1.11.1/backend/src/api/handlers/permissions.rs)
- [1.11.1 group administration](https://github.com/artifact-keeper/artifact-keeper/blob/v1.11.1/backend/src/api/handlers/groups.rs)
- [Project permission inheritance](https://artifactkeeper.com/docs/advanced/projects/)
- [Service-account access and group-target distinction](https://artifactkeeper.com/docs/advanced/service-account-access/)
