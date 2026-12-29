# PostgreSQL 18 dblink SCRAM pass-through

This example uses PostgreSQL 18 or later. PostgreSQL 18 added SCRAM pass-through
to `dblink_fdw`; the incoming application session and outgoing server connection
must both use SCRAM, and both clusters must hold the same SCRAM verifier for the
connecting role. A verifier is different from the original password.
See the PostgreSQL 18 [`dblink_connect`](https://www.postgresql.org/docs/18/contrib-dblink-connect.html)
and [`CREATE EXTENSION`](https://www.postgresql.org/docs/18/sql-createextension.html)
documentation for server options and extension installation.

## 1. Install the extension and delegate server creation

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

## 2. Declare narrow runtime privileges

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

## 3. Use a matching SCRAM verifier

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

## Scope, removal, and upgrades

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

[Back to PostgreSQL](../README.md)
