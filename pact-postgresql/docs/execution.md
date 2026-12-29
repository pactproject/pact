# PostgreSQL reconciliation internals

With [stateStore](../../pact-store/README.md) the app runs `PostgreSqlUnits`
through `UnitEngine`. Supply all per-source PactState values
for one backend ID and a single writer. Explicit resource scopes participate
even without accesses. Each database checkpoint stores the database name and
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

## Server-side direct ACL comparison

For database units, [acl-diff.sql](../src/main/resources/io/github/pactproject/postgresql/client/acl-diff.sql)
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

[PostgreSQL contract](../README.md) · [Engine](../../pact-core/README.md)
