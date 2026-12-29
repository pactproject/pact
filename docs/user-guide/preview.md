# Preview a change

Preview uses the configured backend credentials, current declarations,
live service and checkpoint database. It reads state without applying policy
or updating Kubernetes status. Use credentials and output handling suitable
for an administrator. A preview may reveal resource names, grants and SQL.

From an unpacked distribution with Java 21, preview one **instance ID**.

```sh
java --enable-preview -cp 'lib/*' io.github.pactproject.app.Main \
  pact-preview config.yaml plugins reporting
```

With the released image, pass the arguments starting at `pact-preview` to
its entrypoint. The [quickstart](../../examples/quickstart/README.md) includes
a working Docker Compose command.

## Propose Kubernetes edits

```sh
java --enable-preview -cp 'lib/*' io.github.pactproject.app.Main \
  pact-preview config.yaml plugins reporting \
  --upsert proposed.yaml --delete analytics/old-readers
```

An upsert replaces or adds an object by namespace and name. Repeat edits
as needed to preview the full change together. Check every affected backend.
Filesystem preview reads its configured snapshot without overlays.

## Read the result

- A heading identifies each unit. Its plugin prints text or `No changes.`
- Exit code 0 means observation succeeded. Read warnings even on success.
  Code 1 signals an observation failure and 2 signals invalid arguments.
- Review removals, ownership changes and future grants. Catalog changes can
  invalidate a forecast. [PostgreSQL SQL preview](../../pact-postgresql/README.md#read-only-sql-preview)
  can omit uncertain SQL. Do not execute preview text as a script.

See [how to distinguish drift from a proposed change](../operations/access-review.md)
or use the [HTTP interface](../reference/preview-api.md) for source metadata
and observation times.
