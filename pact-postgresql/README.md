# PostgreSQL

[Documentation](../docs/README.md) · [Configuration and scope](#configuration-and-scope) · [Access and ownership](#access-and-ownership) · [Schema defaults](#schema-defaults) · [Identity reconciliation](#identity-reconciliation) · [Read-only SQL preview](#read-only-sql-preview) · [Testing](#testing)

PACT reconciles direct grants across an entire database. It can also
manage ownership, selected schema defaults and cluster roles. Use one
writer for a physical cluster. **Review `PUBLIC` grants before applying
even a single rule.** Removing the final reference revokes managed grants.

[Local lab](../examples/quickstart/README.md) · [Worked scenarios](docs/scenarios.md) ·
[dblink](docs/dblink.md) · [Implementation and recovery](docs/execution.md)

For an existing database, the [read-only adoption tool](../tools/postgresql/README.md)
is distributed separately. It checks exact, wildcard and native default privilege
drafts. Review the additional grants on future objects in `review.json` before
choosing `recommended.yaml`. Run preview again with the full source and checkpoint store.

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

Exact database names in current declarations select active databases.
Checkpoints also retain databases awaiting final cleanup. The administrative database participates only if explicitly referenced.
An exact database reference participates even when its object selectors match
nothing, there are no users, or the policy lists no privileges. PACT reconciles
the managed direct ACLs across grantors, including `PUBLIC`, in every
participating database. Role identities and memberships have separate
cluster-wide scopes. Use one writer per physical cluster. The core checks cluster bindings within an installation. The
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

## Schema defaults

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

## Final database cleanup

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

## Reconciliation and upgrades

Every pass verifies physical bindings and reads live grants. Each database
transaction applies ownership before the ACL and verifies mutations before
commit. Independent units can succeed when a sibling fails. The next pass
reconciles the latest declarations. Back up the checkpoint database before
upgrading. The plugin does not implement `rowPolicy`.

## Identity reconciliation

Identity declarations live at `DataAccess.spec.identities`, independently of
the `resources` grants list. They are backend-neutral in PACT's state model;
this PostgreSQL plugin reconciles only identities whose backend id matches its
configured ID. Role names are cluster-wide. The superuser JDBC login inspects
roles and creates or updates them when required by the identity declaration.

PACT cannot read an existing role's plaintext password. It applies a password
when the role is created or when the referenced Secret source/resource version
changes; it does not compare the desired value to PostgreSQL's stored verifier.
Role creation and password changes are not compensatable: if a later grant
operation fails, the password remains changed. Check controller logs and attributable errors in DataAccess status.
The next pass retries the current declarations. Removing an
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

The [test contract](../docs/development/testing.md) and [live test instructions](../docs/development/integration-tests.md)
list coverage and disposable fixtures. The focused PostgreSQL 18 suites exercise
catalog selection and drift, native ACL and owner changes, native default ACL
preservation, role membership, authentication, and lost commit responses. The
two-cluster dblink suite also verifies server and wrapper USAGE, developer-owned
mappings, and PostgreSQL SCRAM pass-through. The randomized ACL suite compares
direct table grants with an independent expected model.
