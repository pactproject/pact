# Inventory a PostgreSQL database for PACT

This standalone tool reads a PostgreSQL 16+ database and generates candidate
DataAccess manifests. It needs complete catalog visibility. It runs in one
read-only repeatable-read transaction. No controller, old declarations,
Kubernetes credentials or checkpoint store are required. Try a copy first
for large databases.

## Generate a review directory

Use Java 21 and keep the extracted `adopt.jar` and `lib/` together.
Set `PACT_PG_URL` (for example `jdbc:postgresql://db.example:5432/warehouse?sslmode=verify-full`),
`PACT_PG_USER` and `PACT_PG_PASSWORD` through your secret manager. Keep
the password out of the URL and arguments.

```sh
java --enable-preview -jar adopt.jar warehouse reporting analytics warehouse-grants ./review
```

Arguments are the exact database name, configured backend ID, namespace,
DataAccess name and a **new** directory. The explicit name guards against
exporting the wrong database. Protect the output like a permission inventory.
Stop on any nonzero exit. Never apply the whole directory.

## Compare the candidates

Read `review.json` first. Choose one candidate after checking both current
access and future behavior. A grant observed in a catalog may be accidental.

| File | Meaning |
| --- | --- |
| `snapshot.json` | Objects, OIDs, owners, grantors, grant options, PUBLIC and raw native defaults. Use for manual comparison and keep a separate database and role backup. |
| `exact.yaml` | Groups identical grants with escaped names and exact routine signatures. Start here to minimize changes for future objects. |
| `patterns.yaml` | Tries wildcards for groups of at least three schemas, tables or sequences. The pattern must preserve direct rights on the current catalog. |
| `defaults.yaml` | When supported native schema defaults exist, includes the entire database with exact exceptions for existing objects. |
| `recommended.yaml` | Also proposes defaults common to at least three objects of a schema, owner and category, then compresses remaining groups with patterns. No new defaults or wildcard suggestions for PUBLIC. |

The tool checks each generated policy with the PACT compiler and SQL
comparison. Direct ACL differences must be empty on the snapshot.
The defaults candidate must also preserve the managed categories without
new default DDL. Non-owner direct grants with grant option prevent export.
A native default with grant option excludes the whole creator/schema/category
from management. Check `skippedGrantOptions`. Empty direct grants can mean
there is no exact or patterns draft. Roles, ownership and memberships need
separate declarations.

## Review future access

- `recommended.newDefaultPrivileges` lists proposed grants. Confirm the
  actual DDL role. The current owner may differ from the creator. Existing
  local or global defaults for that creator and category suppress proposals.
- `recommended.sql` shows the proposed native changes. Do not execute it
  separately from the chosen declaration.
- `recommended.wildcardsOnReconciliation` shows grants on future matches.
  A pattern like `log_??` also matches `log_ab`. Without an owner filter
  it can match objects belonging to other owners.

An existing exception such as `payroll` below can receive a native grant
after recreation until the next pass corrects it.

```yaml
- reporting:
    database: warehouse
    schema: sales
  access:
    - users: [reader]
      defaultPrivileges:
        permissions:
          table: [SELECT]
- reporting:
    database: warehouse
    schema: sales
    table: payroll
  access:
    - users: [reader]
      permissions:
        table: []
```

The implicit creator follows the schema owner, resolving `pg_database_owner`
to the database owner. A different creator must be explicit. Functions and
procedures share the function category. Global defaults stay outside management.

Exact and pattern drafts leave native defaults unmanaged. Adopting a default
category gives PACT control over all its recipients. Removing the last
rule can revoke native grants. Check existing checkpoints before switching
drafts. If several declarations already share this database, preserve their
ownership boundaries. Adding an export alongside them can prevent revocation.
Preview the complete source against the intended store. Verify inherited
and PUBLIC access before switching writers.

## Build and test from source

From the repository root with JDK 21, Python 3 and a matching distribution
containing `lib` and `plugins`, supply a fresh output directory and a path
to PostgreSQL binaries for a temporary test cluster.

```sh
python tools/postgresql/build.py DIST target/pact-adopt-postgresql
python integration/scripts/check-unit-app.py DIST PG_BIN --adopt-jar target/pact-adopt-postgresql/adopt.jar
```

The build also creates a ZIP. The test only checks the adoption tool when
the JAR argument is supplied.
