# Elasticsearch

[Documentation](../docs/README.md) · [Reconciliation scope](#reconciliation-scope) · [Backend configuration](#backend-configuration) · [Kubernetes declarations](#kubernetes-declarations) · [Testing](#testing)

`pact-elasticsearch` reconciles native users' index and cluster privileges and
existing role assignments. It uses the official Java API client 9.2.3 and is
tested against Elasticsearch 9.2.3. The existing index declaration format and
generated role names remain compatible.

## Reconciliation scope

PACT 14 is authoritative for each native username in current accesses,
identities or an accepted checkpoint. The exact set of assignments is the
union of declared existing roles and the owned role for direct privileges.
An identity alone with no grants clears all assignments. Removing the last
declaration clears assignments and deletes only the verified generated role.
Accounts, profile fields, enabled state, shared role definitions and users
outside this scope are preserved.

[Operator recipes](docs/recipes.md) · [Passwords](#account-passwords-and-recovery) · [Upgrade](#upgrade-from-pact-12)

## Backend configuration

```yaml
backends:
  - id: search
    type: elasticsearch
    config:
      endpoint: https://elasticsearch.example:9200
      username: pact
      password: ${ES_PASSWORD}
      principal-mode: ensure
      ca-certificate: /etc/pact-ca/elasticsearch/ca.crt
```

Configure exactly one authentication method: `username` with `password`, or
`api-key` containing an encoded Elasticsearch API key. `endpoint` must be an
absolute HTTP(S) URL; a reverse proxy base path is supported. Unknown config
keys fail at initialization.

`principal-mode` defaults to `require`: users must already exist. `ensure`
permits creation only for users with a matching explicit `Identity` declaring
`ensure: true` (the default for explicit identities). `ensure: false` opts out
of creation. Kubernetes identities accept singular `backend` or a non-empty
`backends` list. Built-in users such as `elastic` and `kibana_system` cannot be
managed; built-in roles can be assigned.

`ca-certificate` is an optional PEM certificate bundle for this backend's HTTPS
client. When omitted, JVM system trust is used. When supplied, the bundle is
the client's trust roots; hostname verification remains enabled. Invalid or
unreadable bundles fail during initialization. It does not change global JVM
trust or affect other backend instances. See the [Helm CA example](../charts/pact/examples/elasticsearch-ca.yaml)
for mounting an existing ConfigMap; a Secret volume also works.

The connecting account needs Security API administration privileges to read
users, role definitions and the built-in privilege catalog, manage generated
roles and native-user assignments, and create/change passwords when requested
(`manage_security` covers these operations). Also grant cluster `monitor`
for GET / to verify the physical cluster UUID. Keep the connecting account
outside the users PACT reconciles.

## Kubernetes declarations

Targets retain the usual `type: name` shape: `index: logs-*` or `cluster: "*"`.
The latter means the cluster behind this backend's endpoint; no other cluster
target value is accepted. Index privileges belong under `permissions.indices`,
cluster privileges under `permissions.cluster`. Names are checked against the
server's privilege catalog before writes.

```yaml
apiVersion: pactproject.github.io/v1
kind: DataAccess
metadata:
  name: log-reader
  namespace: operations
spec:
  identities:
    - backend: search
      name: alice
      ensure: true
  resources:
    - search:
        index: logs-*
      access:
        - users: [alice]
          permissions:
            indices: [read, view_index_metadata]
    - search:
        cluster: "*"
      access:
        - users: [alice]
          permissions:
            cluster: [monitor]
          roles: [monitoring_user, kibana_admin]
```

`roles` refers to existing built-in or custom roles by exact name and is only
accepted on `cluster: "*"`. It can appear without `permissions`, and can grant
application, `run_as`, DLS/FLS or other rights defined in those roles. PACT
validates each referenced role before writes but never edits/deletes its
definition. Generated Pact roles cannot be shared through `roles`; declare
their permissions instead. Elasticsearch's built-in roles may evolve with
the server. Its implicit default self-service user privileges also apply.

Direct privileges are unioned across declarations into one generated role per
backend ID and principal. The name is deterministic (`pact-` plus a hash), with
ownership metadata identifying PACT, the backend ID and principal. A collision
without matching ownership metadata fails instead of overwriting the role.
Roles-only declarations do not create an empty generated role. Direct
application privileges, DLS/FLS and deny rules are not declaration fields.

The filesystem provider uses the same target and attributes, for example:

```yaml
accesses:
  - principal: alice
    resource:
      backendId: search
      target: {cluster: "*"}
    attributes:
      permissions: {cluster: [monitor]}
      roles: [monitoring_user]
```

## Lifecycle and upgrades

### Upgrade from PACT 12

Keep the backend ID and usernames stable. Inventory all existing assignments
before starting the writer. Explicitly declare every required shared role,
including Kibana roles, under `roles` on `cluster: "*"`. Reproduce generated
roles through permissions. Review preview for unexpected removals. Remove
`reconciliation-mode` even if it was set to `authoritative`. Both values
are rejected. A previously `managed` user loses every undeclared assignment
on the first successful pass. Grant the PACT account `monitor` as well as
`manage_security`. A fresh store cannot find previously removed users.

## External deletion and recreation

Index targets are native names/patterns, not index UUID bindings. They may name
future indices. Dropping/recreating an index matched by a role does not require
PACT to rewrite that role: Elasticsearch applies its name/pattern privileges
to the new index immediately. Unrelated index names remain outside the pattern.
PACT does not load an index catalog or treat an absent index as an invalid
desired reference. Existing shared roles also have native name identity; their
definitions remain externally managed, including replacement under that name.

Native users are addressed by username. A recreated existing username is the
current account; PACT preserves its current profile/enabled fields and does not
reset its password unless an explicit identity rotation calls for it. A missing
desired user fails before any writes unless both explicit ensure and the
backend's principal-mode permit creation. Missing previous users do not block
cleanup of their verified owned generated roles. Missing shared-role references
and changed generated-role ownership still fail closed before writes.
Every pass checks live references, including unchanged declarations.
Kubernetes can schedule additional passes via `reconciliation-interval-millis`
(default 0, disabled).

## Account passwords and recovery

Identity creation is independent of grants, so `spec.identities` alone can
ensure an account. Without `passwordSecretRef`, PACT generates a random
password only when creating the user. It sends the password to Elasticsearch
and never logs or persists it. Operators can later set a password manually;
subsequent reconciliation does not reset it.

An optional `passwordSecretRef: {name: credentials, key: password}` on a
Kubernetes identity uses that Secret for creation and rotates an existing
password when its source or resource version changes. Configure Secret read
RBAC separately as described by the Helm chart. Checkpoints and status never contain password values.

Account creation and password changes survive later failures. Elasticsearch
has no conditional role-assignment update. Use one writer per user and
generated role.

## PACT 14 unit reconciliation

One `user/<username>` unit handles all declarations for a user, including
cleanup after removal. A failure for one user leaves successful peers intact.
Each user unit holds its input and any resolved credential for one pass.
Each pass checks live accounts, generated roles and referenced shared roles.
Users share one lazy privilege catalog for validation. With a matching
confirmed checkpoint and no planned changes, each user and generated role
is read once. Adoption, changed bindings, pending recovery and removal
still require fresh inspection after `begin`, as do writes. These inspections
share a second lazy privilege catalog. Writes are verified against live state.
Concurrent changes after a read may need another pass.

The installation reserves the cluster UUID for one backend ID.
Checkpoint v2 stores endpoint, username and an optional confirmed Secret
reference and version. Before rotation the unit clears the credential
confirmation. An interrupted write therefore requires another rotation
from the current Secret, even on a return to the last confirmed version.
A v1 pilot checkpoint blocks reconciliation before writes. Do not relabel
or discard it. With the writer stopped, inventory every adopted username
and outstanding cleanup with the previous build before a reviewed cutover.
Keep the endpoint and backend ID stable. Exclude the administrator and the
owner of an API key, whose name is unavailable to this plugin.

Preview reads current references and reports planned changes. Apply rechecks
them and verifies generated role definitions and native assignments by
reading them back. Before assigning roles the unit rereads shared references
and checks the generated role's ownership and definition. Before rotating a
password it verifies the expected profile and assignments. A conflicting
change retains recovery information. Identical replacement profiles cannot
be distinguished by username. After adoption, even an interrupted first
write can lead to assignment cleanup.

## Testing

Run `mvn -B -pl pact-elasticsearch -am test` for local checks.
See [test coverage](../docs/development/testing.md#pact-elasticsearch),
the [9.2.3 TLS fixture](../docs/development/integration-tests.md#focused-elasticsearch-923-with-tls)
and the [filesystem E2E](../docs/development/integration-tests.md#local-docker-compose-stack)
for live enforcement, revocation and cleanup.
