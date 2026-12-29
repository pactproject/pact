# Elasticsearch access recipes

**Adopting a native user replaces their complete role assignment list.**
Include all required shared roles, even when the only new request is a
password change. Keep the PACT administrative login outside this scope.
Check [connection privileges and configuration](../README.md#backend-configuration)
and use the ID of your own instance in place of `search`.

## Read logs with an existing user

This manifest grants Alice read access to names matching `logs-app-*`.
Use a dedicated user with no unrelated role requirements in a test cluster.

```yaml
apiVersion: pactproject.github.io/v1
kind: DataAccess
metadata:
  name: app-log-reader
  namespace: analytics
spec:
  resources:
    - search:
        index: "logs-app-*"
      access:
        - users: [alice]
          permissions:
            indices: [read, view_index_metadata]
```

Elasticsearch interprets index patterns. Test the actual index, alias or
data stream through which the client works. Check a neighboring index that
must remain inaccessible. A broader pattern also reaches future names.

## Add an existing role or a cluster privilege

Append this entry to the same `spec.resources` only if both permissions are
required. Remove the `permissions` block if all you need is role assignment.

```yaml
- search:
    cluster: "*"
  access:
    - users: [alice]
      permissions:
        cluster: [monitor]
      roles: [reporting_ui]
```

Create and review `reporting_ui` outside PACT. Use referenced roles for
application privileges, field or document restrictions and impersonation.
Inspect the combined result of all roles. A separate direct read grant can
widen access beyond a restrictive role. PACT validates the role reference
without editing its definition. Never reference a generated role as shared.

## Provision a writer

Enable `principal-mode: ensure` for this instance. Supply a namespace-local
Secret and the controller's [named read permission](../../charts/pact/README.md#secret-access-for-identities)
before applying this example. The example assumes an existing destination
and a client that creates documents without overwriting them.

```yaml
apiVersion: pactproject.github.io/v1
kind: DataAccess
metadata:
  name: ingest-events
  namespace: analytics
spec:
  identities:
    - backend: search
      name: event_writer
      passwordSecretRef: {name: ingestion, key: password}
  resources:
    - search:
        index: "events-*"
      access:
        - users: [event_writer]
          permissions:
            indices: [create_doc]
```

Review the required client operations separately. Creating an index,
installing a template, reading mappings and updating an existing document
can require other privileges. Inspect the live privilege catalog with
`GET /_security/privilege/_builtin` under an authorized administrative account.
Never grant cluster administration just to address an ingestion failure.

## Verify and revoke

1. [Preview](../../docs/user-guide/preview.md) the complete change.
   Check the username, generated role and every shared role assignment.
2. As an administrator, inspect `GET /_security/user/alice` and the definitions
   of assigned roles. As Alice, check `GET /_security/_authenticate` and
   try the intended read and a denied operation on disposable data.
3. Remove the grant. If another declaration contributes the same privilege
   it remains. Removing all grants while keeping an identity clears the role
   list. Final cleanup retains the account and shared roles.
4. If access persists, inspect remaining assignments, patterns and the
   actual login. If a password did not rotate, check Secret ownership,
   read access and the source version. For a CA error, check the mounted
   bundle and endpoint hostname.

[Elasticsearch contract and recovery](../README.md)
