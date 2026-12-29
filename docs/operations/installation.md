# Install PACT 14

Use the [isolated quickstart](../../examples/quickstart/README.md) to try
PACT. For an existing service, first inventory all permissions in the
[plugin's scope](../../README.md#supported-backends). Save an independent
backup of current permissions, owners and account settings before adoption.
Keep exactly one writer per physical scope, including during upgrades.

## Prepare the checkpoint database

Provision a dedicated PostgreSQL database outside all managed targets.
Follow the [schema and grants](../../pact-store/README.md#install) once
as its owner. The application does not create or upgrade tables. If using
an unpacked distribution, extract the schema from the matching store JAR.

```sh
unzip -p lib/pact-store-14.jar io/github/pactproject/store/schema.sql > schema.sql
```

Keep the installation ID stable across restarts. Protect the store and
its backups. Checkpoints authorize cleanup and contain infrastructure metadata.

## Configuration and execution

A configuration selects one provider, a store and one or more backend
instances. This template assumes the Helm chart's DataAccess group and a
PostgreSQL target. Substitute real hostnames, grant the documented
[service privileges](../../pact-postgresql/README.md#configuration-and-scope)
and inject the two environment variables into the process.

```yaml
stateStore:
  installationId: reporting-controller
  jdbcUrl: jdbc:postgresql://store.example:5432/checkpoints?sslmode=verify-full
  username: writer
  password: "${PACT_STORE_PASSWORD}"
stateProvider:
  type: kubernetes
  config:
    group: pactproject.github.io
    version: v1
    plural: dataaccesses
    reconciliation-interval-millis: "300000"
backends:
  - id: reporting
    type: postgresql
    config:
      jdbc-url: jdbc:postgresql://db.example:5432/postgres?sslmode=verify-full
      username: pact_admin
      password: "${PACT_BACKEND_PASSWORD}"
```

The `id` is the key used in declarations. The `type` selects a plugin.
Use a separate ID and credential set per instance. Do not repoint an ID
at a replacement system. Configuration values under each plugin's `config`
are strings. The loader expands environment variables in the configuration.
Keep credentials out of Git and avoid passing passwords on the command line.

## Deploy on Kubernetes

1. Follow [the Helm chart](../../charts/pact/README.md) for the store Secret,
   backend credentials, CRD and RBAC. Align the provider's API coordinates
   with the installed CRD. The standalone provider has a different default group.
2. Restrict write access to DataAccess. The controller aggregates declarations
   cluster-wide. Namespace boundaries alone do not isolate target permissions.
   Give the controller named Secret reads only where needed.
3. Before starting a writer, run [preview](../user-guide/preview.md) with the
   intended configuration and complete source for each ID. Inspect removals,
   generated accounts, ownership changes and warnings.
4. Start one controller. Check [readiness](../../pact-kubernetes/README.md#controller-health),
   logs, source errors and effective access under a real application principal.

## Run the image directly

The image entrypoint runs Java 21 with preview features. It defaults to
`/etc/pact/config.yaml` and `/opt/pact/plugins`. Mount the configuration,
credentials, trusted certificates and inputs required by your provider.
For the [filesystem provider](../../pact-filesystem/README.md), replace
the whole stateProvider block with its path configuration.

```sh
docker run --rm -v "$PWD/config:/etc/pact:ro" \
  -e PACT_STORE_PASSWORD -e PACT_BACKEND_PASSWORD \
  ghcr.io/pactproject/pact:14 pact-preview /etc/pact/config.yaml /opt/pact/plugins reporting
```

After reviewing the forecast, omit `pact-preview` and its arguments to
use the default command. A filesystem run exits after one pass. Kubernetes
requires access to the API server and keeps running. See [recovery](recovery.md)
if startup or a pass fails.
