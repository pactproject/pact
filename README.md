# PACT

**PACT** stands for **Policy & Authentication/Access Control Tool**. It
mediates between a declarative source of truth and the systems that enforce
access: PACT reads the desired state, translates it for configured backends,
and reconciles each backend to match.

PACT is designed to be extensible, stateless in its desired-state model, and
precise about what it manages in each backend.

### PACT 14 development

Application and preview require `stateStore`. Follow the
[startup and migration guide](docs/run-14.ru.md) before upgrading from PACT 12.
Rebuild all plugins against the PACT 14 API.
[UnitEngine](pact-core/README.md) connects two independent Java contracts.
Backend plugins use [pact-spi](pact-spi/src/main/java/io/github/pactproject/spi)
for typed units, preview, validation and application. Storage adapters implement
[UnitStore](pact-core-api/src/main/java/io/github/pactproject/core/api/UnitStore.java)
with versioned opaque payloads. [pact-store](pact-store/README.md) implements
this contract on PostgreSQL. There is no automatic schema or status migration.

All five backend plugins expose [BackendFactory](pact-api/src/main/java/io/github/pactproject/api/BackendFactory.java)
through their existing ServiceLoader registrations. Java callers can use
`create(id, config)` and pass a complete list of `Declaration<PactState>`
to the engine. Each entry describes one source restricted to that instance.
An empty list means confirmed source absence. Never pass an empty list on
read failure. Check the plugin README for scope and migration limits.

To check a packaged installation with JDK 21, run from the project root
`java --enable-preview --source 21 -cp "/dist/lib/*" integration/scripts/CheckUnitFactories.java /dist/plugins`.
This test loads all five backend JARs and checks unused instances without
connecting to any target. The in-memory store is only for tests.

The isolation goal is to change a policy rule and verify it locally in one
module. Run `mvn -pl pact-postgresql-policy test` for direct ACL decisions.
The existing PostgreSQL plugin also uses this module. Include its JAR on the
runtime classpath when assembling a distribution manually.

Run `python integration/scripts/check-module-isolation.py` with JDK 21 to
compile the production sources of each contract and the ACL module separately
with only `java.base` on an empty classpath.

## How it works

```text
Declarative source of truth
            |
            v
          PACT
       /    |    \
      v     v     v
  Backend Backend Backend
```

A provider groups current declarations by configured backend ID. Each backend
splits its work into units. Each pass checks live permissions, including when
the source is unchanged. Successful units remain applied if a peer fails.
The next pass retries using current declarations. There is no cross-backend
rollback.

PostgreSQL checkpoints retain bindings and cleanup scope across restarts.
Back up this database and keep the installation ID stable. After a declaration
disappears, its former targets may only be known from these checkpoints.

## Design principles

### Declarative reconciliation, not another source of truth

Operators declare the access they want in a state provider. PACT translates
that declaration into backend-specific objects and brings those systems into
line with it. PACT does not own the declaration or require a separate database
of desired state.

### Centralized control with backend-level detail

PACT provides one place to declare access across multiple systems while
preserving each backend's own authorization model. A backend plugin decides
how resources and permissions map to that system; PACT does not force every
backend into a lowest-common-denominator permission model.

Each configured backend instance has an `id` that declarations reference.
This lets one PACT process manage separate services or clusters independently,
including multiple instances of the same backend type.

### Extensible through plugins

Backends and state providers are plugins. PACT discovers plugin factories
through Java `ServiceLoader`, so a new backend can be added without adding
backend-specific branches to the PACT core. Plugin JARs and their runtime
dependencies are loaded from the configured plugins directory.

The backend plugin authoring guide is
[`BACKEND_DEVELOPMENT.md`](BACKEND_DEVELOPMENT.md). The extension points are
`BackendFactory` and `StateProviderFactory` in `pact-api`. Backends implement
`pact-spi` contracts. Managed providers implement `UnitStateProvider`.

### Principals and connection credentials have separate responsibilities

Backends may need a principal to exist before they can create a policy or
grant. PACT's backend-specific ensure behavior handles that prerequisite where
supported: a backend can create a missing principal with a random password,
create one without a password, or report that the principal must already
exist. This is about making access declarations valid in the target system;
it is not a general identity or password lifecycle manager.

Credentials PACT itself uses to connect and authenticate to a backend are
configuration inputs. PACT does not provision or rotate those credentials;
provide them through the deployment's secret/configuration mechanism.

## Current components

| Module | Purpose |
| --- | --- |
| `pact-api` | Shared plugin interfaces and access-state model |
| `pact-spi` | Backend, reconciliation and typed unit contracts |
| `pact-core-api` | Checkpoint store contract |
| `pact-store` | PostgreSQL checkpoint storage |
| `pact-core` | Runs independent units and records checkpoints |
| `pact-app` | Loads configuration and plugins, then runs PACT |
| `pact-filesystem` | Reads a YAML snapshot as desired state |
| `pact-kubernetes` | Watches `DataAccess` custom resources and reconciles their combined state |
| `pact-ranger` | Reconciles all policies in a configured Apache Ranger service |
| `pact-artifact-keeper` | Reconciles Artifact Keeper permissions for all target types ([scope and compatibility](pact-artifact-keeper/README.md)) |
| `pact-postgresql` | Reconciles PostgreSQL object privileges, explicit object ownership, declared role identities, direct role memberships, and selected `dblink_fdw` / foreign-server USAGE grants |
| `pact-elasticsearch` | Reconciles Elasticsearch 9 native users, index/cluster privileges and existing role assignments |
| `pact-grafana` | Reconciles existing users' direct folder/dashboard ACLs in one Grafana organization, using exact names or UIDs ([scope and examples](pact-grafana/README.md)) |

Backend-specific configuration, supported access fields, permissions, and
operational requirements belong in each module's README.

For Elasticsearch DataAccess recipes and scope, see the
[operator guide (Russian)](pact-elasticsearch/OPERATOR_GUIDE.ru.md).

The [`pact-dataaccess` OpenCode skill](.opencode/skills/pact-dataaccess/SKILL.md)
helps Russian-speaking operators write and review declarations and diagnose
reconciliation against the checked-out source and documentation. OpenCode
discovers the skill when run from this repository.

## Configuration and execution

PACT is configured with a YAML file that selects one state provider and one or
more backend instances. The `id` is the name declarations use to route access;
`type` selects the plugin implementation; `config` is interpreted by that
plugin.

```yaml
stateStore:
  installationId: example
  jdbcUrl: jdbc:postgresql://store:5432/checkpoints
  username: writer
  password: "${PACT_STORE_PASSWORD}"
stateProvider:
  type: filesystem
  config:
    path: ./desired-state.yaml

backends:
  - id: analytics
    type: postgresql
    config:
      jdbc-url: jdbc:postgresql://postgres.example:5432/postgres
      username: pact
      password: "<injected-secret>"
```

The filesystem state file contains an `accesses` array. Each access identifies
a principal, a backend instance, a backend-specific resource target, and
attributes interpreted by that backend. For example:

```yaml
accesses:
  - principal: alice
    resource:
      backendId: analytics
      target:
        database: warehouse
    attributes:
      permissions:
        database:
          - CONNECT
```

Run the application with the config path and plugins directory:

```text
pact-app <config> <plugins-directory>
```

### Preview backend policy

Use the `pact-preview` subcommand with the same configuration, plugin directory
and Kubernetes credentials as the controller. Select one backend
by its configured ID. Repeat `--upsert` to add or replace DataAccess manifests
by namespace and name, or `--delete` to remove resources from the proposed
aggregate. With no edits, the preview compares the live catalog against the
current declarations.

```sh
java --enable-preview -cp '/opt/pact/lib/*' io.github.pactproject.app.Main \
  pact-preview /etc/pact/config.yaml /opt/pact/plugins analytics \
  --upsert proposed.yaml --delete team-a/old-policy
```

In the PACT container, pass arguments starting with `pact-preview` to the
existing entrypoint. The command reads Kubernetes source and backend
catalogs without starting the controller, changing DataAccess resources or
status, or applying policy. Filesystem preview reads its configured snapshot without overlays.
The CLI prints a heading for each unit followed by plugin text or `No changes.`.
Exit status 0 means the observation succeeded, including previews with warnings.
Observation failures return 1 and invalid arguments return 2. Use the HTTP API
for JSON with source metadata and observation times. Treat any SQL as a forecast.
[PostgreSQL plugin](pact-postgresql/README.md#read-only-sql-preview).

Agents can submit inline DataAccess edits to a loopback HTTP service that uses
the same planner. [Preview HTTP API](docs/pact-preview-api.md)

## Configuration and reconciliation scope

The PostgreSQL plugin in this tree reconciles direct ACLs across grantors
in databases referenced by current declarations. It requires a superuser
connection. Declare every required managed direct grant, including `PUBLIC`
grants, before enabling reconciliation. Removing the last reference triggers cleanup in the confirmed database.
Roles and owners remain in place.
[PostgreSQL backend](pact-postgresql/README.md)

Elasticsearch owns the full role list of every adopted native user, including
identity-only users. Declare all required shared roles before adoption.
[Elasticsearch backend](pact-elasticsearch/README.md)

Explicit Kubernetes identities default to `ensure: true`; set `false` to require
an existing account. Use either `backend: id` or `backends: [id1, id2]`.
Unsupported explicit identities fail validation instead of being ignored.
See the module READMEs for scope and credentials.

## Docker image

Build the image from the repository root so the Docker build can access the
multi-module Maven project:

```shell
docker build -t pact:local .
```

The image includes the application and the currently implemented state
providers and backends as plugins. Mount a PACT YAML configuration file at
`/etc/pact/config.yaml`; the default command uses that file and
`/opt/pact/plugins`. Supply backend credentials through the deployment's
secret mechanism rather than baking them into the image.

GitHub Actions builds the image for pull requests and publishes it to GHCR
when an image version tag is pushed. Prefix release tags with `image-v`; replace
`N` below with the next release number:

```shell
python integration/scripts/check-release.py N
git tag image-vN
git push origin image-vN
docker pull ghcr.io/pactproject/pact:N
```

GHCR package visibility is managed in GitHub; make the package public there if
the image should be available without authentication.

The Kubernetes state provider runs as a controller and watches `DataAccess`
resources cluster-wide. It requires the corresponding CRD, status subresource,
and RBAC; see [`pact-kubernetes/README.md`](pact-kubernetes/README.md) and the
[PACT Helm chart](charts/pact).

### Versioning

PACT releases use one increasing positive integer, starting with `8` after
the historical image `1.0.7`: `8`, `9`, `10`, and so on. This is a release
sequence, not a semantic-version compatibility promise. Existing published tags
remain unchanged.

The root Maven version identifies the PACT API, core, and application. Each
backend/state-provider plugin has its own version in that module's `pom.xml`;
plugin versions may advance without changing the root application version. The
plugins still depend on the API version declared by `pact.api.version` in the
root POM.

The container image uses the same release number as the root Maven/application
and `pact.api.version`. Git tag `image-vN` publishes image tag `N` (plus a
commit-SHA tag). Each image contains the plugin JARs built from that source
revision. Updating a plugin
therefore requires advancing the PACT release number. Plugin JARs are not published
independently.

The Helm chart package version in `charts/pact/Chart.yaml` tracks the chart
itself. Its `appVersion` and the default `image.tag` in
`charts/pact/values.yaml` should identify the image version the chart deploys.
Keep these image values quoted so numeric release tags stay YAML strings. The
chart package version remains independent SemVer, as required by Helm.
Run `python integration/scripts/check-release.py N` before creating `image-vN`;
the publishing workflow rejects non-integer or inconsistent release versions.

## Build

The repository is a Maven multi-module Java project. Build and run unit tests
with:

```shell
mvn test
```

Live integration tests and their isolation requirements are described in
[`INTEGRATION_TESTS.md`](INTEGRATION_TESTS.md).

The shared backend test contract, links to concrete assertions and current
coverage gaps are in [`TESTING.md`](TESTING.md). Check its inventory and
references with `python integration/scripts/check-test-contract.py`.

For diagnostics, readers of PACT logs are trusted as administrators of all
configured backends. Users, resource names, ACLs, declarations and operational
details may be logged. Passwords, API tokens/keys and Authorization values must
be masked, including in response/error details and nested causes.

The local Docker Compose backend and end-to-end test stack is documented there
as well. Its E2E run exercises the filesystem provider and the Ranger,
Artifact Keeper, PostgreSQL and Elasticsearch backends against disposable services.
Elasticsearch checks real read/write operations, privilege updates, an unrelated
index boundary and empty-state revocation through the same application instance.
The Grafana plugin has a separate focused suite for real folder/dashboard
authorization, both provider declaration paths, revocation and retry;
it is also included in the Compose backend live-test runner. See the
[Grafana backend README](pact-grafana/README.md) for the existing-user prerequisite,
exact name/UID selectors and authoritative ACL scope.
