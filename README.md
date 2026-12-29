# PACT

PACT lets infrastructure teams manage access to data services through
Kubernetes declarations or a complete YAML file. It compares policies with
live permissions and reconciles each service through its own plugin.

**Reviewing a change?** [Compare previews with your AI agent](docs/operations/access-review.md)
to identify unexpected revocations before deployment. For a failed pass,
start with [troubleshooting](docs/operations/recovery.md).

## Example

A team wants two analysts to read one PostgreSQL table. The controller has a
PostgreSQL connection named `reporting`. Both roles already exist.

**Scope matters.** PostgreSQL reconciliation covers the entire referenced
database. This example is for a disposable database. Applying it on an
existing system can revoke other grants, including defaults granted to `PUBLIC`.

```yaml
apiVersion: pactproject.github.io/v1
kind: DataAccess
metadata:
  name: sales-readers
  namespace: analytics
spec:
  resources:
    - reporting:
        database: warehouse
        schema: reports
        table: sales
      access:
        - users: [alice, bob]
          permissions:
            database: [CONNECT]
            schema: [USAGE]
            table: [SELECT]
```

All active declarations for `reporting` contribute to one policy. Removing Bob
from this rule revokes grants that no other rule requests. He keeps his
account and may still have access through other roles.

## Try it locally

The [Docker Compose quickstart](examples/quickstart/README.md) takes you
through preview, grant, update and revocation. Verify each step in PostgreSQL
as the affected user. You need Docker Compose and a checkout of this repository.

## Supported backends

Read the plugin's scope before connecting a writer. Each plugin can remove
manual permissions inside its boundary.

| Backend | What PACT manages |
| --- | --- |
| [PostgreSQL](pact-postgresql/README.md) | Direct ACLs in referenced databases, selected default privileges, explicit ownership and role membership |
| [Elasticsearch](pact-elasticsearch/README.md) | All role assignments of adopted native users and PACT-generated roles |
| [Apache Ranger](pact-ranger/README.md) | All policies of the configured service |
| [Grafana](pact-grafana/README.md) | Direct ACLs on selected folders and dashboards |
| [Artifact Keeper](pact-artifact-keeper/README.md) | The instance's full permission collection |

## How it works

The [Kubernetes controller](pact-kubernetes/README.md) watches DataAccess
resources. The [filesystem provider](pact-filesystem/README.md) runs one pass
and exits. Both require a separate [PostgreSQL checkpoint store](pact-store/README.md),
including for preview. Checkpoints retain the bindings needed to clean up
removed declarations after a restart.

Applications continue to enforce access locally. Successful changes in one
system survive failures in another. See [reconciliation and failure behavior](docs/getting-started/concepts.md).

## Documentation

- [Write a policy](docs/user-guide/declarations.md) and [preview a change](docs/user-guide/preview.md)
- [Deploy PACT](docs/operations/installation.md) or [upgrade an existing installation](docs/operations/upgrades.md)
- [Connect another service from a separate Java project](docs/development/backend-development.md#build-an-external-plugin)
- [Documentation index](docs/README.md) and [changelog](CHANGELOG.md)

## Contributing

Start with the [contributor guide](CONTRIBUTING.md) for a focused build,
the project layout and examples of changes you can verify locally.

## License

[MIT](LICENSE) © 2026 PACT Contributors
