# Accounts and passwords

A grant identifies a principal. An identity asks a backend to provision or
check an account independently of grants. Removing an identity never asks
PACT to delete the account. Review each plugin's cleanup rules before use.

| Backend | Explicit identities | What to check first |
| --- | --- | --- |
| [PostgreSQL](../../pact-postgresql/README.md#identity-reconciliation) | Yes | Roles are cluster-wide. Membership management is opt-in. |
| [Elasticsearch](../../pact-elasticsearch/README.md#reconciliation-scope) | Yes | Identity-only adoption can clear all role assignments. Creation requires `principal-mode: ensure`. |
| [Ranger](../../pact-ranger/README.md) | No | The plugin can create missing policy users. |
| [Artifact Keeper](../../pact-artifact-keeper/README.md) | No | The plugin can ensure service accounts for grants. |
| [Grafana](../../pact-grafana/README.md) | No | Users need an account and organization membership. |

## Require or create a PostgreSQL role

```yaml
apiVersion: pactproject.github.io/v1
kind: DataAccess
metadata:
  name: report-job
  namespace: analytics
spec:
  identities:
    - backend: reporting
      name: report_job
      ensure: true
      passwordSecretRef:
        name: report-job-credentials
        key: password
  resources: []
```

The identity field is `name`. Omit `passwordSecretRef` to leave an existing
password alone. Use `ensure: false` to require an existing account. The
default is true. Existing PostgreSQL roles need LOGIN to accept a password
change. Exactly one DataAccess may own a backend/principal pair.

Use `backends: [east, west]` in place of `backend` to request the same
identity on multiple instances. Each instance has its own checkpoint and
can succeed independently. Avoid sharing passwords between security domains.

## Rotate a Secret

The Secret defaults to the DataAccess namespace. Grant the controller
named `get` access. Cross-namespace reads require an explicit namespace
and permission from the target Secret. See [Secret access](../../charts/pact/README.md#secret-access-for-identities).

Update the Secret through your normal secret manager. The controller checks
referenced versions periodically. Changing the source or resource version
can cause a password write. A subsequent grant failure does not restore the
old password. Verify a new connection before retiring old credentials.
No plaintext password belongs in a declaration, preview or checkpoint.
