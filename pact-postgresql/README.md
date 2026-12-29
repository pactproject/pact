# PACT PostgreSQL backend

### PACT 14

For an existing database, the [read-only adoption tool](../tools/postgresql/README.md)
is distributed separately. It checks exact, wildcard and native default privilege
drafts. Review the additional grants on future objects in `review.json` before
choosing `recommended.yaml`. Run preview again with the full source and checkpoint store.

With [stateStore](../docs/run-14.ru.md) the app runs `PostgreSqlUnits`
through `UnitEngine`. Supply all per-source PactState values
for one backend ID and a single writer. Explicit resource scopes participate
even without accesses. Each database stores its name and
physical binding. Each pass validates references and compares the live ACL even
when declarations are unchanged. Replacement and disappearance of a
previously tracked database block automatic adoption or cleanup.
Each database unit holds its own rules and bindings for one pass.

The plugin registers a cluster unit before database units when identities
or a cluster checkpoint exist. The installation reserves the PostgreSQL
system identifier for one backend ID. Each database validates locally after
role reconciliation. A cluster failure stops dependent database writes.
An invalid database can leave a role created and siblings applied.
The cluster checkpoint stores cluster identity and password reference
versions. Uncertain password changes invalidate the affected versions for retry.
Dropping the last identity releases the checkpoint without deleting roles
or revoking memberships. Explicit empty memberships still request clearing.

Preview shows projected SQL where predictable. Each database unit applies in
one JDBC transaction on one connection to that database. Under the advisory
lock it checks the physical scope, resolves roles, owners and default ACL
categories, and plans against live ACLs. The checkpoint covers previous and
current default bindings before the first write, even for an empty plan.
A failed checkpoint aborts the transaction. A missing creator or schema fails
only that database. The cluster unit may already have applied role changes.
An empty plan requires no second catalog read. Mutations still require
verification and native cascades can require additional reads. A lost response leaves
an accepted binding for retry. Database errors list contributing declarations.
Successful siblings remain confirmed.

#### Server-side direct ACL comparison

For database units, [acl-diff.sql](src/main/resources/io/github/pactproject/postgresql/client/acl-diff.sql)
receives bound text arrays with one row per rule path and privilege.
It resolves object selectors, owner filters and ancestor grants and compares
the resulting permissions with the direct ACLs of the entire database
scope. An empty set of declarations still scans for revocations. Columns
without ACLs can be skipped when no column selectors are present.
The query returns only differences. The unit preview contains the SQL and
warnings and can omit the catalog and grant sets.

Java resolves the native default ACL categories and their previous physical
bindings, checks role references, renders DDL and manages the transaction.
Exact rules with an empty permission list suppress default-derived grants
at that level. Native defaults and direct ACLs are verified after a write.

All v14 database units use the same SQL comparison, including exact routine
signatures and version-specific MAINTAIN checks on matched targets. Ownership
rules still load the object catalog in Java to validate dependencies and
project owners by type and OID. After ALTER OWNER the unit verifies object
identities and projected owners and compares live ACLs again.

A preview is incomplete if delegated grants, a potential column cascade,
a grantor rewrite or unresolved identity effects make the DDL uncertain.
After a potentially cascading revoke, apply recomputes missing grants in the
same transaction before granting. SQL errors abort the unit.

#### Schema defaults in the v14 unit adapter

PACT 14 accepts schema-level `defaultPrivileges` rules.

```yaml
spec:
  resources:
    - analytics-db:
        database: analytics
        schema: sales
      access:
        - users: [analyst]
          defaultPrivileges:
            permissions:
              table: [SELECT, UPDATE]
```

One exact schema rule manages the native default ACL for the creator and
the direct grants on matching objects owned by that creator after planned
ownership changes. An explicit `creator` takes precedence. Otherwise PACT
uses the projected schema owner, resolving `pg_database_owner` to the
projected database owner. The creator must already exist for OID binding.
Tables, sequences and routines are supported. Functions and procedures
share one native category. Global defaults remain outside this scope.
Within each tracked category, undeclared non-owner default grants and grant
options are removed, including grants to PUBLIC. Removing a rule while
retaining the database releases both parts after reconciling all sources.

Exact object permissions replace default-derived rights for that object
and grantee. Exactness is evaluated per path. For example, a sibling
`sequence: "*"` does not turn an exact table into a wildcard. Wildcards add grants. Explicit grants from other sources
survive the override. Denies are subtracted last. **An exception is not
enforced at creation.** A recreated table can receive UPDATE until a
full reconciliation removes it. With periodic checks disabled this can
last indefinitely. Use separate schemas or creator roles when temporary
access is unacceptable. Preview warns about potential exceptions.

Database checkpoint version 2 records schema and creator OIDs for each
category. Old v1 pilot checkpoints fail closed. On creator change, the
previous accepted category and the new one reconcile in the same database
transaction. Missing or reused names block writes. Verify the binding before retrying.

#### Last database reference in v14

Removing the last reference to an accepted database, including a move to
another database, reconciles the old database against an empty policy.
Preview shows the planned SQL and warns about release. This revokes all
managed direct non-owner ACLs, including manual and PUBLIC grants, and
clears tracked schema default privileges. Roles, memberships, owners and
untracked defaults remain. This alone cannot guarantee an account has no
effective access. A remaining declaration still contributes its grants.

Only a verified commit allows the engine to release the database checkpoint.
Failures retain it for retry, including after a lost commit response or
restart. Adoption before the first SQL write authorizes database-wide cleanup.
An explicit empty database declaration remains managed until it too is
removed. Supply a complete source snapshot even on deletion.

The JDBC path still reads the complete authoritative catalog. Within each
catalog snapshot, exact selectors look up candidates by object type and leaf
name. Patterns scan candidates of their own type. Both paths check parent
selectors, routine signatures and owner filters. A revoke plan checks schema
USAGE once per grantor and schema. Every nonempty revoke or grant phase
reloads the ACL to observe native cascades and verify the outcome. An empty
phase reuses the preceding read within the same transaction.

See [startup and migration](../docs/run-14.ru.md) for the required store
configuration. Use a single writer per physical PostgreSQL cluster.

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

An explicit empty policy revokes managed direct grants. Removing the last
reference also triggers cleanup through the checkpoint. Owners and roles
remain. A missing or replaced database blocks release of its binding.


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

Every pass verifies physical bindings and reads live grants. Each database
transaction applies ownership before the ACL and verifies mutations before
commit. Independent units can succeed when a sibling fails. The next pass
reconciles the latest declarations. Back up the checkpoint database before
upgrading. The plugin does not implement `rowPolicy`.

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
reference revokes managed grants before release. Existing dblink sessions can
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
run separately. Successful cluster changes remain in place after database
failures. The next pass uses current explicit memberships. Use one writer for
overlapping membership scopes on the same PostgreSQL cluster.

## Read-only SQL preview

The cluster unit reports role creation, possible password rotation and
membership changes once per pass. It compares the Secret reference and version
with the confirmed checkpoint. Database units receive the names of roles to
ensure and check their own physical scope in a read-only transaction.

The database preview shows SQL in planned order, including cleanup. Warnings
appear as SQL comments. For uncertain ownership or cascade effects the plugin
comments out the projected statements too. A change to another unit does not
hide these details. Treat this text as an observation only. Apply reads the
catalog again and may recompute grants after ownership changes and revocations.

## Testing

The [test contract](../TESTING.md) and [live test instructions](../INTEGRATION_TESTS.md)
list coverage and disposable fixtures. The focused PostgreSQL 18 suites exercise
catalog selection and drift, native ACL and owner changes, native default ACL
preservation, role membership, authentication, and lost commit responses. The
two-cluster dblink suite also verifies server and wrapper USAGE, developer-owned
mappings, and PostgreSQL SCRAM pass-through. The randomized ACL suite compares
direct table grants with an independent expected model.
