# Grafana

[Documentation](../docs/README.md) · [Configuration](#configuration) · [Access examples](#access-examples) · [Identity reconciliation](#identity-reconciliation) · [Testing](#testing)

Manage direct permissions on folders and dashboards in one organization.
Users must exist in the organization. Account provisioning and sign-in
belong to your identity provider. PACT does not change passwords, organization
roles, team membership or the objects themselves.

## Grant ownership contract

The only reconciliation mode is `authoritative` (the default). The scope is
the set of current objects and verified bindings retained for cleanup. For
each such object PACT replaces its entire direct ACL: undeclared user, team
and Viewer/Editor role entries are removed, including manually added entries.
Objects outside that scope are not changed. There is no preserve-unmanaged
mode. Use one writer for overlapping scopes; Grafana's ACL replacement has
no conditional revision check.

Removing the final declaration clears that object's direct ACL; accounts,
folders, dashboards and organization roles remain. Folder permissions are
inherited by descendants. Clearing a dashboard's direct ACL does not remove
access inherited from its parent, team membership, or administrator status.
Managing a folder's ACL therefore affects effective descendant access without
putting the descendants' own direct ACLs in write scope. This plugin cannot
restrict Prometheus queries or provide data-source/metric tenant isolation.

## Configuration

```yaml
backends:
  - id: monitoring
    type: grafana
    config:
      endpoint: https://grafana.example
      token: ${GRAFANA_TOKEN}
      org-id: "1"
      reconciliation-mode: authoritative
      timeout-seconds: "30"
      page-size: "1000"
```

Use an organization Admin service-account token for complete organization-user,
folder/dashboard and ACL reads and ACL writes. The token must belong to the
configured positive `org-id`; PACT verifies `/api/org` before reconciliation.
An organization-scoped service-account token does not require server-admin
Basic credentials. Keep token privileges independent of reconciled ACLs.
Unknown keys and unsupported modes fail initialization. HTTPS uses JVM trust
and hostname verification; this version has no backend-specific CA option.
A reverse-proxy base path is supported. Redirects are not followed.

## Access contract

Targets preserve Grafana's folder/dashboard hierarchy. This plugin uses a
flat `permissions` set because the target selects one ACL; it does not use
PostgreSQL's level-keyed permission map.

| Resource | Target fields | Permissions |
| --- | --- | --- |
| Folder | `folder` or `folderUid` | `View`, `Edit`, `Admin` |
| Dashboard by title | `folder` or `folderUid`, plus `dashboard` | `View`, `Edit`, `Admin` |
| Dashboard by UID | `dashboardUid`, optionally a folder selector | `View`, `Edit`, `Admin` |

The principal is the **exact Grafana login**, not a display name or an OIDC
subject unless your login mapping makes it one. Missing or ambiguous users
fail before writes with a reminder to sign in first. Resources must exist.

Native permission levels are `View` (1), `Edit` (2), and `Admin` (4), accepted
case-insensitively. There are no deny rules, wildcards, custom RBAC or privilege
catalog endpoints for these three fixed OSS ACL levels. Overlapping accesses
for the same canonical user/object aggregate to the highest permission.

Use `folder` (an exact full path from the organization root) or `folderUid`.
Use `dashboard` (an exact title with a required folder selector) or
`dashboardUid`. A dashboard UID may optionally have a folder selector, which
must match its actual parent. `folder: /` selects root dashboards but cannot
be used alone because the virtual root has no folder ACL. Empty path segments
are rejected; for folder titles containing `/`, use `folderUid`.
Name and UID aliases for the same selector are mutually exclusive. Titles
may contain spaces and `/`; dashboard titles are not split into path segments.
Missing/ambiguous references fail; no fuzzy result or first match is adopted.
Names and equivalent UIDs normalize to identical canonical typed resources
within the current catalog. Named selectors are resolved again on subsequent
reconciliations, as described in the ownership boundary above.

## Access examples

Kubernetes uses the generic arbitrary-backend-ID path:

```yaml
apiVersion: pactproject.github.io/v1
kind: DataAccess
metadata:
  name: grafana-readers
  namespace: operations
spec:
  resources:
    - monitoring:
        folder: Kubernetes
      access:
        - users: [alice]
          permissions: [View]
    - monitoring:
        folder: Kubernetes/Production
        dashboard: Cluster Overview
      access:
        - users: [alice]
          permissions: [Edit]
    - monitoring:
        dashboardUid: cluster-overview
      access:
        - users: [bob]
          permissions: [View]
```

The filesystem declaration uses the same string target fields and typed attributes:

```yaml
accesses:
  - principal: alice
    resource:
      backendId: monitoring
      target:
        folder: Kubernetes/Production
        dashboard: Cluster Overview
    attributes:
      permissions: [View]
```

## Provisioning the permission-manager service account

Create a service account in the organization PACT will reconcile, assign its
organization role `Admin`, and generate a service-account token. Inject that
token through the deployment's Secret mechanism into the backend `token`
setting. PACT does not create its own connection identity or token.

The account needs complete organization-user and folder/dashboard catalogs,
folder details, all in-scope direct ACLs, and permission to replace those ACLs.
An organization Admin service account supplies this in Grafana OSS. An account
with access to only some dashboards can return an incomplete search catalog
and is unsuitable even if an individual permission write succeeds. Do not
configure hidden-user filtering for an otherwise authoritative scope: Grafana
may hide/preserve such ACL entries in its API independently of PACT.

The token is organization-scoped. Set `org-id` to that organization ID; PACT
checks the authenticated organization rather than silently switching it.
Use a separate backend ID and token for another organization or instance.
Keep emergency/server administrators outside declaration-driven access, and
use one writer per overlapping ACL scope.

## Reconciliation and ownership boundary

Each pass resolves current references and checks persisted bindings before
replacing direct ACLs. Changes are independent per object. After a partial
write or lost response, reconcile current declarations against live ACLs.
Kubernetes can schedule these passes with `reconciliation-interval-millis`.
See the UID and selector rules below for rename and replacement behavior.

A dashboard or login replacement detected before writing blocks that ACL
update. A retry resolves the current name or login. An explicit UID never
follows a same-titled replacement.

## Identity reconciliation

The plugin rejects `spec.identities`, including `ensure: false`.
Use existing organization users. With OIDC, a user may need to sign in
before the first grant.

## API compatibility and operations

The adapter targets the documented legacy HTTP API available in Grafana
13.3.0: `/api/org`, `/api/org/users`, `/api/search`, `/api/folders/:uid`,
`/api/folders/:uid/permissions`, and `/api/dashboards/uid/:uid/permissions`.
These APIs are deprecated in Grafana 13 but remain available; there is no
write-schema fallback. Compatibility with other versions requires testing.
The adapter uses JDK 21 `HttpClient` and the distribution's Jackson libraries.

Search catalogs are paginated using `limit` and `page`, including an empty
terminal page. Duplicate IDs, malformed rows, later-page failures, and a
non-empty page after a short page fail closed. The organization-user and ACL
APIs are unpaged; malformed/duplicate user IDs fail closed. Folder details
validate parent chains; missing parents and cycles are errors. No complete
snapshot or atomic catalog revision is provided by these APIs, so concurrent
catalog edits require a retry. HTTP connect/request timeouts are bounded by
`timeout-seconds` (1–300); there are no automatic read or write retries.
After a lost response, read the current ACL before retrying a replacement.
`close()` releases the HTTP client without permission or identity mutations.

## Unit reconciliation

Each typed UID (`folder/<uid>` or `dashboard/<uid>`) has one unit across
all declarations. Standalone empty resource scopes are unsupported.
Each pass starts with a fresh catalog. For an active object whose accepted
binding and live direct ACL both match, one ACL read suffices. Adoption,
binding changes, cleanup and drift repair require a second check after
`begin`. Active units share one catalog refresh. Cleanup units refresh the
catalog individually before replacing permissions, since an object can move
after a sibling unit writes. The initial catalog validates every folder.
Each cleanup rechecks the organization, users and all search pages, including
dashboard parent references. It fetches fresh folder details only for the
cleanup object, possible matches of its selectors and all active selectors,
and their ancestors. This includes duplicate titles in other branches.
Changes confined to unrelated folder details are checked on the next full
pass. Broad selectors with many candidates can still require all folders.
Changes to desired selectors or login IDs block writes even when the
merged ACL matches. PACT verifies each replacement.

The backend scope uses normalized endpoint and verified organization ID.
DNS aliases and replacements at the same address cannot be detected.
The unit store records endpoint, organization, kind, UID and selectors. Keep
UIDs unique across object lifetimes. After final removal, an accepted selector
that still matches its UID authorizes clearing that object's direct ACL.
Deleted objects and objects that left a named path or selected parent are
released without writes. If a former name now selects another UID, v14
requires an explicit current declaration for that replacement before releasing
the former binding.
An endpoint or organization change blocks reuse of a checkpoint.

A lost response still permits cleanup of a verified selector. A changed
cleanup selector blocks that unit. Independent folders can succeed.

## Testing

Run `mvn -B -pl pact-grafana -am test` with JDK 21 and preview support. The
compiler, resolver, backend, HTTP and provider tests cover the common contract;
see [test inventory](../docs/development/testing.md) for concrete references and limitations.
Live tests are opt-in and must use a disposable instance; see
[integration tests](../docs/development/integration-tests.md). Fixture-created local test
users stand in for already registered OIDC users and do not add user creation
to the backend. OIDC account linking itself is outside this plugin's scope.
