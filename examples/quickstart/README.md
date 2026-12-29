# Give a role read access, change it and revoke it

Use Docker Compose v2 with support for `up --wait`. Run the commands from
`examples/quickstart` in a checkout of PACT 14. You need Docker and access
to the images. The containers include PostgreSQL, psql and the PACT runtime.

This lab creates two disposable PostgreSQL servers on an internal network.
One stores checkpoints. The other contains the `warehouse` database, a table
and an existing `analyst` role. No ports are published. Use this example
only with its own containers. It uses public test passwords and database
superusers. Keep the same Compose project throughout.

## 1. Start the lab

```sh
docker compose up -d --wait
docker compose exec -T target psql -U analyst -d warehouse -c 'SELECT * FROM reports.sales'
```

Expect `permission denied for schema reports`. The role can connect through
PostgreSQL's default grant to `PUBLIC` but cannot read the table.

## 2. Inspect the proposed SQL

Read [the input](read.yaml). It declares three privileges for the same role
along the path from the database to the table. The backend ID `reporting`
selects a connection in [config.yaml](config.yaml).

```sh
docker compose run --rm pact pact-preview /lab/config.yaml /opt/pact/plugins reporting
```

**Look for REVOKE as well as GRANT.** One reference puts the whole database
in scope. On a fresh target PACT also proposes removing undeclared `PUBLIC`
privileges on the database and the public schema. Preview leaves access unchanged.

## 3. Apply and verify as the actual user

```sh
docker compose run --rm pact
docker compose exec -T target psql -U analyst -d warehouse -c 'SELECT * FROM reports.sales'
docker compose run --rm pact pact-preview /lab/config.yaml /opt/pact/plugins reporting
```

Expect `north | 42` and then `No changes.` Each run starts a fresh process.
The filesystem provider reads one complete snapshot. The database servers
stay up between runs.

## 4. Add UPDATE

[write.yaml](write.yaml) includes the original grants and adds `UPDATE`.

```sh
docker compose run --rm -e SNAPSHOT=/lab/write.yaml pact
docker compose exec -T target psql -U analyst -d warehouse -c 'UPDATE reports.sales SET total = 43 RETURNING *'
```

The query returns `north | 43`.

## 5. Remove the last declaration

[empty.yaml](empty.yaml) requests no access. The checkpoint tells this new
process which database to clean up.

```sh
docker compose run --rm -e SNAPSHOT=/lab/empty.yaml pact
docker compose exec -T target psql -U analyst -d warehouse -c 'SELECT * FROM reports.sales'
```

The connection now fails with `permission denied for database "warehouse"`.
Confirm the role still exists and the effective privilege is false.

```sh
docker compose exec -T target psql -U postgres -d warehouse -c "SELECT rolname, has_database_privilege(rolname, 'warehouse', 'CONNECT') FROM pg_roles WHERE rolname = 'analyst'"
```

## 6. Remove the lab

From this example directory, remove the disposable containers and their data.

```sh
docker compose down -v
```

For an existing database, start with the [read-only inventory tool](../../tools/postgresql/README.md).
For a controller, see [installation](../../docs/operations/installation.md).
