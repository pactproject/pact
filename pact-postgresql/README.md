# PACT PostgreSQL backend

This page documents the PostgreSQL plugin in the checked-out source. See the
[policy specification](SPEC.ru.md) and [declaration scenarios](SPEC-SCENARIOS.ru.md)
for the detailed contract.

## Configuration and scope

```yaml
backends:
  - id: application-db
    type: postgresql
    config:
      jdbc-url: jdbc:postgresql://postgres.example:5432/postgres?sslmode=verify-full
      username: pact_admin
      password: "<deployment secret>"
stateProvider:
  type: kubernetes
  config:
    reconciliation-interval-millis: "10000"
```

Choose any configured backend ID and supply an existing administrative database
in the JDBC URL. Each connection requires PostgreSQL 16 or newer and a
superuser. The live fixture uses PostgreSQL 18. Supply connect and socket
timeouts through JDBC URL parameters as needed. Keep the JDBC login separate
from application identities and ownership assignments. The optional
`role-membership-allowlist` configures role memberships. The removed
`reconciliation-mode` key, including an explicit `authoritative` value, fails
configuration validation. Every supported policy is authoritative.

The union of exact database names in current declarations defines the write
scope. The administrative database participates only if explicitly referenced.
An exact database reference participates even when its object selectors match
nothing, there are no users, or the policy lists no privileges. PACT reconciles
the managed direct ACLs across grantors, including `PUBLIC`, in every
participating database. Role identities and memberships have separate
cluster-wide scopes. Use one writer per physical database. The core blocks
overlapping physical database scopes it observes in the same process, and the
JDBC writer uses a transaction advisory lock to coordinate writes. Operators
must prevent overlapping ownership of policies by independent controllers.

Keep a current database reference with an empty ACL policy to revoke all
managed direct grants. Removing the last reference releases the database with
its existing ACLs and owners. Moving a final reference from A to B releases A
and reconciles B when its dependencies are available. A current reference to a
missing database blocks preparation. PostgreSQL creates and drops databases
and objects through ordinary infrastructure operations. Native default ACLs
remain under administrator control. PACT reconciles the direct grants those
defaults materialize on newly created objects at the next successful pass.

This Kubernetes declaration keeps `appdb` in scope with no desired ACLs of
its own. Other current resources referencing `appdb` still contribute grants.

```yaml
spec:
  resources:
    - application-db:
        database: appdb
      access: []
```

## Access and ownership

| Target level | Required parent | Privileges |
| --- | --- | --- |
| `database` | | `CONNECT`, `CREATE`, `TEMPORARY` (`TEMP`) |
| `schema` | `database` | `USAGE`, `CREATE` |
| `table` | `schema` | `SELECT`, `INSERT`, `UPDATE`, `DELETE`, `TRUNCATE`, `REFERENCES`, `TRIGGER`, `MAINTAIN` (PostgreSQL 17+) |
| `column` | `table` | `SELECT`, `INSERT`, `UPDATE`, `REFERENCES` |
| `sequence` | `schema` | `USAGE`, `SELECT`, `UPDATE` |
| `function` | `schema` | `EXECUTE` |
| `procedure` | `schema` | `EXECUTE` |
| `foreignDataWrapper` | `database` | `USAGE` |
| `foreignServer` | `database` | `USAGE` |

Database names are exact and case sensitive. Other target names support `*`
for zero or more characters and `?` for one character. Escape literal
metacharacters and backslashes as `\*`, `\?`, and `\\`. Exact routine
selectors require the argument signature, including `()`. Routine name
patterns omit the signature and match every overload of the selected type.
Resolve child selectors within matched parents. Valid selectors with zero
matches contribute no grants. Use a separate rule for an ancestor if its grant
must apply independently of any matches below it. Grants from overlapping
rules are additive. Group membership and ownership can confer effective access
independently of these direct grants.

```yaml
spec:
  resources:
    - application-db:
        database: appdb
      access:
        - users: [analyst]
          permissions:
            database: [CONNECT]
    - application-db:
        database: appdb
        schema: reporting
      access:
        - users: [analyst]
          permissions:
            schema: [USAGE]
    - application-db:
        database: appdb
        schema: reporting
        table: 'orders_*'
        owner: app_writer
      access:
        - users: [analyst]
          permissions:
            table: [SELECT]
```

The optional `owner` selector filters one terminal object path by its exact
owner and limits permissions and ownership directives to that terminal level.

Use `access.denyPermissions` (filesystem `attributes.denyPermissions`) with
the same shape and selector rules as `permissions`, for example
`denyPermissions: {table: [SELECT]}`. After resolving all rules, PACT subtracts
the union of denied grants from the union of allowed grants for each concrete
object, principal and privilege, across all declarations. A rule can contain
only denials. Removing a denial restores any overlapping permission still
declared in the current policy on the next reconciliation.

Denials limit direct ACL grants. Ownership, role membership, grants to
`PUBLIC`, and table-level privileges can still confer effective access. To
exclude a `PUBLIC` grant, use `PUBLIC` as the principal of the denial. A
column denial has no effect on a grant at table level. Preview and application
use the same resolved grant set.
Roles must exist or be explicitly ensured in the same desired aggregate.
Kubernetes target lists expand to scalar paths. Filesystem declarations use
`accesses[].resource.backendId`, `accesses[].resource.target`, `principal`
and `attributes.permissions`. Use a filesystem entry with `attributes: {}`
and a database target to keep a database in scope with no desired ACLs. The
filesystem provider has no identity parser.

`ownership` is an explicit list of levels on the path owned by the access
principal. Supported levels are database, schema, table, sequence, function,
and procedure. Ownership-only rules still participate in full database ACL
reconciliation. Conflicting owners and incompatible owned-sequence assignments
fail in preparation. An owner-filtered assignment must select the same
objects before and after the projected owner changes. A rule transferring an
object from one owner to another should select by name. PostgreSQL transfers owned serial and identity sequences
with their table. Other children require their own owner rules. Removing an
ownership rule leaves the last owner in place. A SECURITY DEFINER routine
executes with the privileges of its assigned owner.

## Reconciliation and upgrades

Preparation resolves current role, database and object references through
read-only catalogs. The admin connection looks up requested database names
in one catalog query. Each target connection verifies its physical cluster
and database and checks all required rule roles in one query per check.
Apply rechecks the catalog, ensures explicit identities,
and changes owners before reconciling ACLs against the resulting owners. Owner
changes and ACLs commit together for each database. Identity writes and
database transactions have separate commit boundaries. When fresh read-only
checks show that every database already matches and identity reconciliation
makes no changes, one source verification covers the batch without opening
database write transactions. Recovery passes still use per-database
reconciliation. Compensation reapplies previous agreed rules in currently
confirmed databases that reached synchronization or passed the batch check.
A first ownership assignment, role creation, and password rotation
can survive compensation. A failed transition does not advance the agreed
snapshot. Startup starts from current declarations and applies them again.
A positive Kubernetes reconciliation interval also reloads the current source
and repairs catalog or ACL drift without a DataAccess edit.

The PostgreSQL upgrade path is exercised by the isolated recreate-live
rehearsal documented in [INTEGRATION_TESTS.md](../INTEGRATION_TESTS.md). The
rehearsal checks CR and status handling, restoration of the agreed declarations,
and the resulting database policy. The plugin does not implement `rowPolicy`.

## Identity reconciliation

### PostgreSQL 18 dblink SCRAM pass-through

This example uses PostgreSQL 18 or later. PostgreSQL 18 added SCRAM pass-through
to `dblink_fdw`; the incoming application session and outgoing server connection
must both use SCRAM, and both clusters must hold the same SCRAM verifier for the
connecting role. A verifier is different from the original password.
See the PostgreSQL 18 [`dblink_connect`](https://www.postgresql.org/docs/18/contrib-dblink-connect.html)
and [`CREATE EXTENSION`](https://www.postgresql.org/docs/18/sql-createextension.html)
documentation for server options and extension installation.

#### 1. Install the extension and delegate server creation

`dblink` is an untrusted extension. A PostgreSQL administrator installs it once
in each local database that will call dblink. This one-time SQL step is outside
PACT reconciliation. Then give a narrowly scoped developer role permission to
create the foreign server. PACT can grant `USAGE` on `dblink_fdw`; it does not
install extensions or create, alter, or drop foreign servers.

```sql
-- Connect to the local database as a PostgreSQL administrator.
CREATE EXTENSION IF NOT EXISTS dblink;
REVOKE USAGE ON FOREIGN DATA WRAPPER dblink_fdw FROM PUBLIC;
```

Run the next PACT declaration before the developer creates the server. It gives
the existing developer login `dblink_server_admin` explicit `CONNECT` on
`appdb` and `USAGE` on `dblink_fdw`. Include any other ordinary local database
grants that must remain in effect when authoritative reconciliation first
includes `appdb`. PostgreSQL installs a separate
`dblink_fdw` wrapper in each database, and each database has its own wrapper
ACL. Repeat the bootstrap and declaration for every local database that needs
dblink. Use one writer for each database/wrapper/principal scope. See the
[PostgreSQL 18 `pg_foreign_data_wrapper` catalog](https://www.postgresql.org/docs/18/catalog-pg-foreign-data-wrapper.html)
and [privilege reference](https://www.postgresql.org/docs/18/ddl-priv.html).

```yaml
spec:
  resources:
    - local-db:
        database: appdb
      access:
        - users: [dblink_server_admin]
          permissions:
            database: [CONNECT]
    - local-db:
        database: appdb
        foreignDataWrapper: dblink_fdw
      access:
        - users: [dblink_server_admin]
          permissions:
            foreignDataWrapper: [USAGE]
```

After PACT has applied that grant, connect as `dblink_server_admin` and create
the server. The role becomes its owner. Supply the actual host, port, and remote
database for the deployment:

```sql
CREATE SERVER app_link FOREIGN DATA WRAPPER dblink_fdw
  OPTIONS (host 'remote-db.example', port '5432', dbname 'remote_app',
           use_scram_passthrough 'true');
```

The server owner can create user mappings for it. Server ownership belongs to the role that runs `CREATE SERVER`; that role need not own the database when it has `USAGE` on the wrapper. The application role can create and own both the server and its mapping after PACT grants wrapper `USAGE`, including when the app role is not the database owner. The opt-in live test exercises both database-owner arrangements; PACT preserves that server and mapping through reconciliation and manages direct server `USAGE` only when explicitly declared. See [PostgreSQL 18
`CREATE SERVER`](https://www.postgresql.org/docs/18/sql-createserver.html) and
[`CREATE USER MAPPING`](https://www.postgresql.org/docs/18/sql-createusermapping.html).

#### 2. Declare narrow runtime privileges

The application role needs local database `CONNECT`, schema `USAGE`, function
`EXECUTE` on the exact `dblink(text, text)` overload, and direct `USAGE` on the
server. It also needs `CONNECT` on the remote database and the remote schema
and table privileges required by its query. List each grant explicitly:
authoritative mode removes undeclared direct ACLs within each participating
database scope. Carry forward the developer's `CONNECT` and wrapper `USAGE`
when updating the bootstrap declaration so that the developer can reconnect and
continue administering servers.

```yaml
spec:
  identities:
    - name: dblink_app
      backends: [local-db, remote-db]
      passwordSecretRef: {name: dblink-app-scram, key: verifier}
  resources:
    - local-db:
        database: appdb
      access:
        - users: [dblink_app, dblink_server_admin]
          permissions:
            database: [CONNECT]
    - local-db:
        database: appdb
        foreignDataWrapper: dblink_fdw
      access:
        - users: [dblink_server_admin]
          permissions:
            foreignDataWrapper: [USAGE]
    - local-db:
        database: appdb
        schema: public
      access:
        - users: [dblink_app]
          permissions:
            schema: [USAGE]
    - local-db:
        database: appdb
        schema: public
        function: dblink(text, text)
      access:
        - users: [dblink_app]
          permissions:
            function: [EXECUTE]
    - local-db:
        database: appdb
        foreignServer: app_link
      access:
        - users: [dblink_app]
          permissions:
            foreignServer: [USAGE]
    - remote-db:
        database: remote_app
      access:
        - users: [dblink_app]
          permissions:
            database: [CONNECT]
    - remote-db:
        database: remote_app
        schema: app_data
      access:
        - users: [dblink_app]
          permissions:
            schema: [USAGE]
    - remote-db:
        database: remote_app
        schema: app_data
        table: documents
      access:
        - users: [dblink_app]
          permissions:
            table: [SELECT]
```

Keep the broad declarations at database level separate from the exact routine
and table declarations so each scope is visible. `function` targets include the
exact argument signature. The PostgreSQL compiler supports `USAGE` on foreign-data wrappers and foreign servers.

Grant `EXECUTE` on the overload used by the two-argument call below. The
one-argument `dblink(text)` is a separate overload: it is not included by
granting `dblink(text, text)`, and should be declared separately only if the
application uses it. For example, this call uses the two-argument overload;
the result columns must match the remote query's output types:

```sql
SELECT * FROM dblink(
  'app_link',
  'SELECT id, title FROM app_data.documents'
) AS remote_documents(id bigint, title text);
```

#### 3. Use a matching SCRAM verifier

For pass-through, the identity Secret contains a precomputed PostgreSQL SCRAM
verifier, and PACT sets the same value for `dblink_app` on both clusters. The
application still connects to the local PostgreSQL server with the original
plaintext password; it must not use the verifier as its login password. The
verifier is only the shared stored credential used by SCRAM pass-through for
the outgoing connection. Generate the verifier once using a trusted credential
process and distribute that identical verifier to both cluster identity
declarations. A plain password in the Secret
is not sufficient for pass-through: each PostgreSQL server would generate a
different salt and verifier. Rotate by supplying a new verifier and resyncing;
password changes cannot be compensated if a later grant write fails. The
controller needs read access only to the named Secret.

After PACT has ensured the local role, the developer who owns `app_link` creates
its user mapping. Pass-through still needs the remote username, but does not use
a mapping password:

```sql
CREATE USER MAPPING FOR dblink_app SERVER app_link
  OPTIONS (user 'dblink_app');
```

For ordinary password authentication instead, the application Secret contains
the plaintext login password. The developer provisions a user mapping with the
remote username and plaintext remote password; protect the SQL input and
catalog access accordingly. Do not put that remote password or mapping in PACT
declarations. Manage the lifecycle of the mappings in PostgreSQL, where their
options are stored separately from role passwords.

#### Scope, removal, and upgrades

Every exact database reference in this example brings the entire managed direct
ACL collection of that database into scope, including the wrapper and server.
Keep the developer's `CONNECT` and wrapper `USAGE` in the active policy as long
as they are needed. Removing only the server rule while other references remain
revokes undeclared direct server grants. Removing the last local database
reference releases it with its current grants. Existing dblink sessions can
remain open after revocation, so verify with a new session.

PACT leaves existing server ownership, server options, and user mappings in
place. `userMapping` is not a supported declaration field; manage mapping
creation, alteration and removal directly in PostgreSQL.

If the backend reports an error, inspect the SQLSTATE and relevant native
catalog before retrying. A missing database with a current reference blocks
preparation. For `42501` (insufficient privilege), check the relevant database,
schema, function, wrapper, or server ACL. `42704` means
an expected object was not found. See PostgreSQL 18's
[`SQLSTATE` appendix](https://www.postgresql.org/docs/18/errcodes-appendix.html).
Do not treat an incomplete catalog read or failed GRANT/REVOKE as an empty
scope. Use PostgreSQL's [`dblink_connect`](https://www.postgresql.org/docs/18/contrib-dblink-connect.html)
and [`GRANT`](https://www.postgresql.org/docs/18/sql-grant.html) references when
checking version-specific behavior.

Identity declarations live at `DataAccess.spec.identities`, independently of
the `resources` grants list. They are backend-neutral in PACT's state model;
this PostgreSQL plugin reconciles only identities whose backend id matches its
configured ID. Role names are cluster-wide. The superuser JDBC login inspects
roles and creates or updates them when required by the identity declaration.

PACT cannot read an existing role's plaintext password. It applies a password
when the role is created or when the referenced Secret source/resource version
changes; it does not compare the desired value to PostgreSQL's stored verifier.
Role creation and password changes are not compensatable: if a later grant
operation fails, the password remains changed. The failed DataAccess is marked
in error and a later reconciliation retries the declarative state. Removing an
identity does not drop the role.

### Role memberships

Declare cluster-wide membership on the member's `DataAccess.spec.identities`
entry. The target may be an existing `LOGIN` or `NOLOGIN` role.

```yaml
spec:
  identities:
    - backend: analytics-db
      name: app
      ensure: false
      roleMemberships:
        - role: analysts
          inherit: true
          set: false
  resources: []
```

`inherit` defaults to `true` and lets the member use the role's privileges
automatically. `set` defaults to `false` and controls `SET ROLE`. PACT enforces
`ADMIN FALSE` for listed roles, so the membership itself gives no authority to
delegate the role. `ensure: true` can create the member before issuing grants.
Target roles must exist when preparation starts. `pg_database_owner` has
implicit membership only. These declarations use the Kubernetes provider.

The presence of `roleMemberships` opts the identity into authoritative
reconciliation of its direct memberships within the configured membership scope.

| Declaration | Behavior |
| --- | --- |
| Field omitted | Leave the identity's memberships as they are, including when the field is removed from a previously applied identity. |
| `roleMemberships: []` | Revoke all direct memberships of this identity within the membership scope. |
| Non-empty `roleMemberships` | Reconcile the identity's direct memberships in scope to exactly the listed memberships. |

An omitted identity or deleted `DataAccess` leaves its memberships in place.
Membership management uses PostgreSQL 16 or later with a superuser connection. `role-membership-allowlist`
is an optional backend config string with one exact name per line.

```yaml
role-membership-allowlist: |-
  analysts
  auditors
```

When the setting is omitted,
all direct memberships of each opted-in identity are in scope, including
manual grants and grants by other grantors. A configured allowlist limits both
grants and revokes. An empty allowlist string selects no roles. Role accounts
and object ACLs are managed independently.

If `app` is a member of `analysts` and `analysts` inherits `auditors`, revoking
the `app` to `analysts` membership removes that path to `auditors`. The
`analysts` to `auditors` relationship still serves other members of `analysts`.
A direct `auditors` membership of `app` follows `app`'s list and the allowlist.

Preparation checks role references and the resulting membership graph without
writes. If a revoked `ADMIN` grant has dependent grants outside the planned
revocations, validation fails. Revokes also use `RESTRICT` at execution. The cluster
membership and identity writes share a JDBC transaction; database ACL changes
run separately. Compensation reapplies previous explicit memberships for the
identities whose membership writes were attempted. A first change can survive
compensation when no prior membership list was declared. Use one writer for
overlapping membership scopes on the same PostgreSQL cluster.

## Read-only SQL preview

The read-only PostgreSQL preview uses the same ordered ownership and ACL
commands as reconciliation where the catalog provides a complete projection.
SQL reflects the current database snapshot and requires the configured
superuser and a transaction per database. The report includes actual direct
ACL entries with grantor and grant option, materialized desired grants, and
current and desired owners. It reports released databases without connecting
to them. An incomplete report suppresses SQL across the whole preview.
Identity creation, password rotation, role membership changes, and ACL effects
whose native cascade or lookup behavior cannot be projected are reported as
incomplete. Existing roles and memberships with no planned change allow a
complete report. For a Secret-backed role, the preview requires a matching
applied Secret reference and resource version to rule out rotation.

## Testing

The [test contract](../TESTING.md) and [live test instructions](../INTEGRATION_TESTS.md)
list coverage and disposable fixtures. The focused PostgreSQL 18 suites exercise
catalog selection and drift, native ACL and owner changes, native default ACL
preservation, role membership, authentication, and lost commit responses. The
two-cluster dblink suite also verifies server and wrapper USAGE, developer-owned
mappings, and PostgreSQL SCRAM pass-through. The randomized ACL suite compares
direct table grants with an independent expected model.
