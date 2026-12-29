# PostgreSQL unit checkpoints

[Documentation](../docs/README.md)

The PACT 14 adapter implements `UnitStore` for one installation, backend and
unit key at a time. A checkpoint contains a single accepted state. The adapter
does not manage grants or store source declarations. Plugins must encode only
secret-free recovery data, including all unresolved bindings on a retry.
PostgreSQL `json` validates syntax and preserves the exact serialized text.

## Install

Use a dedicated database outside all managed targets, including their aliases.
Run [schema.sql](src/main/resources/io/github/pactproject/store/schema.sql)
once as the schema owner in a fresh database. Grant the runtime role USAGE on
schema `pact_store` and sequence `pact_store.unit_revision`, and SELECT,
INSERT, UPDATE and DELETE on `pact_store.unit_state`. Grant SELECT and INSERT
on `pact_store.backend`. Keep DDL privileges
separate. Use durable commits, one active writer per physical scope and
a trusted runtime role with visibility of every row. Isolation by installation
and backend is enforced by query keys, not separate SQL users.

Supply a PostgreSQL JDBC driver and a dedicated auto-commit DataSource to
`new PostgreSqlUnitStore(dataSource)`. The caller owns the pool, connection
timeouts and credentials. Each method borrows and closes one connection.
No database transaction spans an external call.

For a role named `writer`, run these grants after installing the schema.

```sql
GRANT USAGE ON SCHEMA pact_store TO writer;
GRANT USAGE ON SEQUENCE pact_store.unit_revision TO writer;
GRANT SELECT, INSERT ON pact_store.backend TO writer;
GRANT SELECT, INSERT, UPDATE, DELETE ON pact_store.unit_state TO writer;
```

## Recovery

Bind each configured ID to a stable pair of backend type and physical scope.
The binding remains after final unit cleanup. The same scope cannot be
reserved twice in an installation. For a new key use revision zero. For
updates and releases pass the loaded revision. A successful put before
the first mutation accepts the scope. A second put can narrow the scope
after success. Remove a checkpoint only after verified cleanup.
Revisions come from a noncycling sequence. Never reset it or reuse cached
revisions after restoring a backup. This schema replaces the pilot with
two payloads. See [migration notes](../docs/operations/upgrades.md).

A conflict or database failure stops the step. A lost response may follow
a successful commit. Reload and reconcile fresh source and actual state
before deciding what to do next. Never blindly replay a write.

## Tests

Run `mvn -B -pl pact-store -am test`. For the live suite, point
`PACT_STORE_IT_URL`, `PACT_STORE_IT_USER` and `PACT_STORE_IT_PASSWORD` at
a new disposable PostgreSQL database and add `-Dpact.integration=true`.
The suite installs the schema and leaves it in the disposable database.
An existing schema causes setup to fail before test mutations.
