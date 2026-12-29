# PostgreSQL policy scenarios

These six example manifests use two backend IDs on distinct clusters.
Use disposable databases. Each reference adopts all managed direct grants.
Create the named databases, schemas, owner roles and namespace-local Secrets
before testing. These fragments assume the Helm group and a complete
inventory of the disposable targets.

| Database | Expected effect |
| --- | --- |
| `app_db_1` and `app_db_3` | Application ownership and execution of matching postgres-owned routines |
| `app_db_2` | Database and schema access plus data manipulation on selected tables |
| `shared_db_1` | Two readers retain independent grounds for access |
| `shared_db_2` | Database and schema access without a direct table grant |

```yaml
apiVersion: pactproject.github.io/v1
kind: DataAccess
metadata: {name: access-app-1, namespace: ns-app-1}
spec:
  identities:
    - backend: applications
      name: app_1
      ensure: true
      passwordSecretRef: {name: secret-app-1, key: password}
  resources:
    - applications: {database: 'app_db_1', schema: 'public'}
      access:
        - users: [app_1]
          ownership: [database, schema]
    - applications: {database: 'app_db_1', schema: 'public', function: '*', owner: 'postgres'}
      access:
        - users: [app_1]
          permissions: {function: [EXECUTE]}
    - applications: {database: 'app_db_1', schema: 'public', procedure: '*', owner: 'postgres'}
      access:
        - users: [app_1]
          permissions: {procedure: [EXECUTE]}
---
apiVersion: pactproject.github.io/v1
kind: DataAccess
metadata: {name: access-app-2, namespace: ns-app-2}
spec:
  identities:
    - backend: applications
      name: app_2
      ensure: true
      passwordSecretRef: {name: secret-app-2, key: DB_PASSWORD}
  resources:
    - applications: {database: 'app_db_2', schema: 'public'}
      access:
        - users: [app_2]
          permissions: {database: [CONNECT], schema: [CREATE, USAGE]}
    - applications: {database: 'app_db_2', schema: 'public', table: '*', owner: 'postgres'}
      access:
        - users: [app_2]
          permissions: {table: [SELECT, INSERT, UPDATE, DELETE]}
---
apiVersion: pactproject.github.io/v1
kind: DataAccess
metadata: {name: access-app-3, namespace: ns-app-3}
spec:
  identities:
    - backend: applications
      name: app_3
      ensure: true
      passwordSecretRef: {name: secret-app-3, key: dbPassword}
  resources:
    - applications: {database: 'app_db_3', schema: 'public'}
      access:
        - users: [app_3]
          ownership: [database, schema]
    - applications: {database: 'app_db_3', schema: 'public', function: '*', owner: 'postgres'}
      access:
        - users: [app_3]
          permissions: {function: [EXECUTE]}
    - applications: {database: 'app_db_3', schema: 'public', procedure: '*', owner: 'postgres'}
      access:
        - users: [app_3]
          permissions: {procedure: [EXECUTE]}
---
apiVersion: pactproject.github.io/v1
kind: DataAccess
metadata: {name: access-user-1, namespace: ns-user-1}
spec:
  identities:
    - backend: shared
      name: user_1
      ensure: true
      passwordSecretRef: {name: secret-user-1, key: password}
  resources:
    - shared: {database: 'shared_db_1', schema: 'public'}
      access:
        - users: [user_1]
          permissions: {database: [CONNECT], schema: [USAGE]}
    - shared: {database: 'shared_db_1', schema: 'public', table: '*', owner: 'creator_service_1'}
      access:
        - users: [user_1]
          permissions: {table: [SELECT]}
---
apiVersion: pactproject.github.io/v1
kind: DataAccess
metadata: {name: access-user-2, namespace: ns-user-2}
spec:
  identities:
    - backend: shared
      name: user_2
      ensure: true
      passwordSecretRef: {name: secret-user-2, key: password}
  resources:
    - shared: {database: 'shared_db_1', schema: 'public'}
      access:
        - users: [user_2]
          permissions: {database: [CONNECT], schema: [USAGE]}
    - shared: {database: 'shared_db_1', schema: 'public', table: '*', owner: 'creator_service_1'}
      access:
        - users: [user_2]
          permissions: {table: [SELECT]}
---
apiVersion: pactproject.github.io/v1
kind: DataAccess
metadata: {name: access-user-3, namespace: ns-user-3}
spec:
  identities:
    - backend: applications
      name: user_3
      ensure: true
      passwordSecretRef: {name: secret-user-3, key: password}
  resources:
    - applications: {database: 'shared_db_2', schema: 'schema_1'}
      access:
        - users: [user_3]
          permissions: {database: [CONNECT], schema: [USAGE]}
```

## Verify outcomes

- Remove one reader on a shared database. The other reader keeps access.
  Remove the last reference. Check direct ACL cleanup and retained accounts.
- Create a matching object and repeat reconciliation. An exact exception
  can narrow grants from a default rule. Test immediately after creation
  and again after the next pass. Check `PUBLIC` and role inheritance separately.
- For an ownership change, compare owner OIDs, dependent sequences and ACLs.
  Removing the rule leaves ownership in place.
- For memberships, compare `pg_auth_members` with a query as the member.
  Compare an omitted field with an explicit empty list.
- Exercise [dblink](dblink.md) using new sessions after revocation. Check that
  foreign servers and mappings survive cleanup.
- Simulate a lost commit response. Restart with the same store and reconcile
  the latest input. Inspect [test coverage](../../docs/development/testing.md)
  and the [live scenario](../../docs/development/integration-tests.md#postgresql-six-dataaccess-scenario).

[Back to the PostgreSQL contract](../README.md)
