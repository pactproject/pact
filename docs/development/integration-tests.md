# PACT integration tests

## What runs on GitHub Actions

Each integration job uses a GitHub-hosted Ubuntu runner and its own disposable
Compose project. The workflows select jobs by event and changed paths.

| Workflow | Services and coverage |
| --- | --- |
| [Filesystem E2E](../../.github/workflows/filesystem-e2e.yml) | Ranger Admin with the HDFS service definition, Artifact Keeper, PostgreSQL and Elasticsearch. Runs packaged plugins against successive filesystem snapshots. |
| [Artifact Keeper](../../.github/workflows/artifact-keeper-compatibility.yml) | API and enforcement tests with Artifact Keeper, PostgreSQL, OpenSearch and proxy fixtures. A separate job uses k3s and Artifact Keeper for DataAccess lifecycle and restart tests. |
| [Elasticsearch](../../.github/workflows/elasticsearch-integration.yml) | Elasticsearch with TLS and a test CA, plus build and Helm checks. |
| [Grafana](../../.github/workflows/grafana-integration.yml) | Grafana API tests against a disposable instance. |

The full five-backend live suite and both PACT 12 upgrade rehearsals are
separate runs. Ranger tests do not start HDFS, Ozone, Trino or Kafka.
[Image publication](../../.github/workflows/publish-image.yml) runs on the release
tag independently of the integration jobs on master. Check those jobs before
pushing a release tag.

## PostgreSQL dblink pass-through

This focused suite starts two disposable PostgreSQL 18 clusters with TCP SCRAM
authentication. `PostgreSqlDblinkLiveIntegrationTest#precomputedVerifierEnablesPassThroughAndCleanupPreservesDeveloperMappings`
uses the Fabric8 mock API for a DataAccess and a read-only credential Secret.
It confirms `dblink` is untrusted and administrator-installed, PACT grants the
developer `dblink_fdw` USAGE before server creation, PACT grants only direct
server USAGE and ordinary local/remote ACLs, and a developer-created user
mapping remains unchanged through reconciliation and cleanup. The test runs
real SCRAM pass-through queries, checks a denied remote table, and verifies
cleanup in a new connection. The parameterized `PostgreSqlDblinkLiveIntegrationTest#applicationOwnsServerAndMappingWithWrapperUsage` additionally runs with the app role as a database non-owner and owner. It proves the PACT wrapper grant enables that role to create and own its server and mapping, and that reconciliation leaves those objects intact while the app uses direct and dblink connections.

SQL permissions and dblink traffic run against
real servers. Run from the repository root with JDK 21:

```powershell
docker compose -p pact-dblink-it -f integration/compose.dblink.yaml up -d --wait
mvn -B -pl pact-postgresql -am test "-Dpact.dblink.integration=true" "-Dtest=PostgreSqlDblinkLiveIntegrationTest" "-Dsurefire.failIfNoSpecifiedTests=false"
docker compose -p pact-dblink-it -f integration/compose.dblink.yaml down
```

Set `PACT_IT_DBLINK_LOCAL_PORT` and `PACT_IT_DBLINK_REMOTE_PORT` for both
commands if the default loopback ports 35431 and 35432 are busy.

## PostgreSQL six-DataAccess scenario

This focused suite sends the six PostgreSQL scenario resources through the
Kubernetes controller and checks the resulting access in two disposable
PostgreSQL 18 clusters. It uses the Fabric8 mock Kubernetes API.

```powershell
docker compose -p pact-six-cr-it -f integration/compose.six-cr.yaml up -d --wait
$env:PACT_IT_SIXCR_PRODUCT_JDBC_URL = 'jdbc:postgresql://127.0.0.1:35433/postgres'
$env:PACT_IT_SIXCR_ODN_JDBC_URL = 'jdbc:postgresql://127.0.0.1:35434/postgres'
mvn -B -pl pact-postgresql -am test "-Dpact.sixcr.integration=true" "-Dtest=PostgreSqlSixDataAccessLiveIntegrationTest" "-Dsurefire.failIfNoSpecifiedTests=false"
docker compose -p pact-six-cr-it -f integration/compose.six-cr.yaml down
```

If either loopback port is in use, set `PACT_IT_SIXCR_PRODUCT_PORT` or
`PACT_IT_SIXCR_ODN_PORT` before starting Compose and use the matching port in
the corresponding JDBC URL.

### PostgreSQL PACT 12 upgrade rehearsal

The rehearsal starts the exact published PACT 12 image, a disposable k3s API,
and two PostgreSQL 18 clusters on a dedicated Docker network without publishing
ports. PACT 12 applies the six original DataAccess resources and writes the
successful status snapshots. The runner stops that controller, initializes a
separate checkpoint database and starts PACT 14 against the same API and data.

```powershell
docker build -t pact:postgresql-upgrade-vnext .
python integration/scripts/rehearse-postgresql-v12-upgrade.py --project pact-upgrade-postgresql --vnext-image pact:postgresql-upgrade-vnext --evidence (Join-Path $env:TEMP pact-upgrade-postgresql-evidence)
```

Choose a unique project name and a new evidence directory for each run. The
runner removes its containers and network on exit. Docker must support
privileged Linux containers for the isolated k3s instance.

The default run keeps the six UIDs and specs, including five declarations
with `defaultPrivileges`. It checks historical snapshot preservation, removal
of old finalizers and phase fields, two cluster and five database checkpoints,
password logins, effective access, owners, native defaults and PUBLIC revocations.
The evidence directory includes controller logs and before/after catalogs.

To rehearse a migration that replaces the resources and starts with empty
controller history, build PACT 14 from the current source and run:

```powershell
python integration/scripts/rehearse-postgresql-v12-upgrade.py --recreate --project pact-upgrade-postgresql-recreate --vnext-image pact:postgresql-upgrade-vnext --evidence (Join-Path $env:TEMP pact-upgrade-postgresql-recreate-evidence)
```

In this disposable test, both writers are off during the replacement. The
runner requests deletion and verifies that the six old UIDs are terminating
with their PACT 12 finalizers still present. It removes only the PACT finalizer
from each verified terminating resource, then waits for all six deletions.
It creates the entire replacement declaration set before starting PACT 14,
verifies fresh UIDs and empty status, and compares database catalogs across the
writer gap. On startup it checks the seven checkpoints, the same
password logins and requested access, revocation of selected undeclared
`PUBLIC` grants seeded before the writer gap, and preservation of native
default ACLs. Finally it stops PACT 14 and verifies deletion completes without
a writer or additional catalog changes. The replacement path applies
authoritative ACLs in all databases referenced by the new declarations.

## Focused Grafana live tests

Use the standalone disposable Grafana 13.3.0 Compose fixture. It uses a separate
project and no persistent/shared volumes, and binds only to localhost:

```powershell
docker compose -p pact-grafana-it -f integration/compose.grafana.yaml up -d --wait
$env:PACT_IT_GRAFANA_DISPOSABLE = 'true'
$env:PACT_IT_GRAFANA_URL = 'http://127.0.0.1:33080'
mvn -B -pl pact-grafana -am test -Dpact.integration=true -Dtest=GrafanaLiveIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false
docker compose -p pact-grafana-it -f integration/compose.grafana.yaml down
```

Run Maven with JDK 21. Change `PACT_IT_GRAFANA_PORT` when the default port is
occupied and set the matching test URL. Never set the disposable marker for a
shared Grafana. The runner creates uniquely named users, a service account,
folders and dashboards as fixture setup, then removes only those IDs. User
creation is not a plugin capability; fixtures stand in for users already
registered through OIDC. No OIDC login/linking is tested.

The suite exercises real search pagination with page size one, names and UIDs,
filesystem and Kubernetes compilation through core, dashboard read and edit
enforcement, unrelated-object denial, inherited folder access, empty-state
revocation, and retry after an injected client-boundary error
following a successful real ACL write. This focused suite does not run the
other backend or Kubernetes API live environments described below.

## Isolation and cleanup

Live tests are opt-in. Use disposable services and supply credentials through
environment variables. Never run these fixtures against a shared installation.
See the [test inventory](testing.md) for individual assertions and coverage gaps.

| Fixture | Prerequisites and side effects |
| --- | --- |
| Kubernetes | Dedicated namespace and cluster-wide empty test CRD preserving unknown fields in `spec.resources` and `status.errors`. Tests delete their temporary resources. |
| Ranger | Empty HDFS, Ozone, Trino and Kafka services. Tests remove **all policies**, including defaults, and retain the test user. Only the Ranger API and ServiceDefs are exercised. |
| Artifact Keeper | Empty permission collection, an existing user and at least two repositories. Cleanup removes grants, revokes the test token and deletes the private test repository. The generated service account remains. |
| PostgreSQL | Disposable PostgreSQL 18 cluster with a superuser. Tests create and drop temporary databases and roles. The randomized ACL suite logs its seed. |
| Elasticsearch | Dedicated 9.2.3 cluster with Security API administration. Tests remove fixture users, roles and indices. Compose `down -v` removes the data volume. |
| Grafana | Dedicated 13.3.0 instance. Tests remove fixture users, Admin service account/token, folders and dashboards by ID. |

## Configuration

Set these variables in the test process:

| Variable | Required | Purpose |
| --- | --- | --- |
| `PACT_IT_K8S_NAMESPACE` | Yes | Dedicated namespace where the temporary DataAccess object is created. |
| `PACT_IT_K8S_GROUP` | Yes | API group of the separately installed generic DataAccess CRD. |
| `PACT_IT_K8S_VERSION` | No | CRD version; defaults to `v1`. |
| `PACT_IT_K8S_PLURAL` | No | CRD plural; defaults to `dataaccesses`. |
| `PACT_IT_RANGER_BASE_URL` | Yes | Ranger `/service` API base URL. |
| `PACT_IT_RANGER_USERNAME` | Yes | Ranger test account. |
| `PACT_IT_RANGER_PASSWORD` | Yes | Ranger test account password. |
| `PACT_IT_RANGER_SERVICE_NAME` | Yes | Dedicated, otherwise-unused Ranger service. |
| `PACT_IT_RANGER_RESOURCE` | Yes | Resource name from that service's live ServiceDef. |
| `PACT_IT_RANGER_OZONE_SERVICE_NAME` | Yes | Dedicated Ranger service whose ServiceDef type is `ozone`. |
| `PACT_IT_RANGER_TRINO_SERVICE_NAME` | Yes | Dedicated Ranger service whose ServiceDef type is `trino`. |
| `PACT_IT_RANGER_KAFKA_SERVICE_NAME` | Yes | Dedicated Ranger service whose ServiceDef type is `kafka`. |
| `PACT_IT_RANGER_TEST_USER` | Yes | Dedicated principal used in test policies. |
| `PACT_IT_ARTIFACT_KEEPER_URL` | Yes | Artifact Keeper API base URL. |
| `PACT_IT_ARTIFACT_KEEPER_TOKEN` | Yes | Artifact Keeper test token. |
| `PACT_IT_ARTIFACT_KEEPER_USER` | Yes | Existing user in the test instance. |
| `PACT_IT_ARTIFACT_KEEPER_REPOSITORY` | Yes | Existing repository in the test instance. |
| `PACT_IT_ARTIFACT_KEEPER_API_PROFILE` | No | `current` (default), tested with 1.11.1; `legacy` fails at initialization. |
| `PACT_IT_POSTGRESQL_JDBC_URL` | Yes | JDBC URL to an administrative database on a disposable PostgreSQL cluster. |
| `PACT_IT_POSTGRESQL_USERNAME` | Yes | Superuser account on the disposable PostgreSQL test cluster. |
| `PACT_IT_POSTGRESQL_PASSWORD` | Yes | PostgreSQL test account password. |
| `PACT_IT_ELASTICSEARCH_ENDPOINT` | Yes | Elasticsearch 9 HTTP(S) endpoint. |
| `PACT_IT_ELASTICSEARCH_USERNAME` | Yes | Elasticsearch Security API administrator/test account. |
| `PACT_IT_ELASTICSEARCH_PASSWORD` | Yes | Elasticsearch test account password. |
| `PACT_IT_ELASTICSEARCH_CA_CERTIFICATE` | No | PEM CA bundle path for private HTTPS test servers; enables the real private-CA rejection/acceptance test. |

Kubernetes connectivity uses Fabric8's normal client configuration (for
example, the current kubeconfig or in-cluster credentials). Because the
provider lists and watches the CRD cluster-wide, the test identity needs
cluster-wide `get`, `list`, `watch`, and `patch` access to the custom resource,
plus `patch` access to its `/status` subresource.

## Focused Elasticsearch 9.2.3 with TLS

This standalone Compose stack creates a private CA and a server certificate
with localhost and service-name SANs. It uses a separate project/volumes and
port 19201 by default:

```powershell
docker compose -p pact-es-923 -f integration/compose.elasticsearch.yaml up -d --wait --wait-timeout 240
New-Item -ItemType Directory -Force target | Out-Null
docker cp pact-es-923-elasticsearch-certificates-1:/certificates/ca/ca.crt target/pact-es-ca.crt
$env:PACT_IT_ELASTICSEARCH_ENDPOINT = 'https://localhost:19201'
$env:PACT_IT_ELASTICSEARCH_USERNAME = 'elastic'
$env:PACT_IT_ELASTICSEARCH_PASSWORD = 'PactLocalElastic2!'
$env:PACT_IT_ELASTICSEARCH_CA_CERTIFICATE = (Resolve-Path target/pact-es-ca.crt).Path
mvn -B -pl pact-elasticsearch -am -Dpact.integration=true test
docker compose -p pact-es-923 -f integration/compose.elasticsearch.yaml down -v
```

The checked-in password is only for this disposable stack. Override
`PACT_IT_ELASTICSEARCH_PASSWORD` before starting it if needed. The CA private
key and server key stay in its disposable certificate volume. Linux CI follows
the same sequence in `.github/workflows/elasticsearch-integration.yml`, also
running the full unit suite and checking Helm defaults, CA mounts and init
containers. The existing full multi-backend Compose stack uses plain HTTP for
Elasticsearch 9.2.3; use this focused stack for live private TLS coverage.

## Running

On PowerShell, set the required `$env:PACT_IT_*` variables, then run one module:

```powershell
mvn -pl pact-kubernetes -am -Dtest=KubernetesLiveIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false -Dpact.integration=true test
mvn -pl pact-ranger -am -Dtest=RangerLiveIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false -Dpact.integration=true test
mvn -pl pact-artifact-keeper -am -Dtest=ArtifactKeeperLiveIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false -Dpact.integration=true test
mvn -B -pl pact-postgresql -am "-Dtest=PostgreSqlLiveIntegrationTest,PostgreSqlOwnershipLiveIntegrationTest,PostgreSqlRandomizedAclLiveIntegrationTest" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dpact.integration=true" test
mvn -pl pact-elasticsearch -am -Dtest=ElasticsearchLiveIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false -Dpact.integration=true test
```

To run the complete unit and live integration suite after all variables and
test services are ready:

```powershell
mvn -Dpact.integration=true test
```

The system property is required in addition to the environment configuration;
without `-Dpact.integration=true`, live tests are skipped and do not connect to
external services.

## Local Docker Compose stack

`integration/compose.yaml` starts local instances of Apache Ranger, Artifact
Keeper, their required databases/search service, a separate PostgreSQL target
for PACT, a security-enabled Elasticsearch 9 target, and the test runner.
Ranger uses PostgreSQL for its database, and Artifact Keeper requires its own
OpenSearch service. Elasticsearch uses a dedicated disposable volume and
local-only administrator password.

Copy `integration/.env.example` to `integration/.env` and adjust the local-only
credentials if needed. Start the backend services and their one-time bootstrap
jobs first:

```powershell
docker compose --env-file .\integration\.env -f .\integration\compose.yaml `
  up -d --build
```

The Ranger image uses `RANGER_DB_PASSWORD` for its PostgreSQL credentials and
initial `admin` account; the example matches the password expected by its
bundled development-service bootstrap.

Once they are ready, run the backend Maven live tests:

```powershell
docker compose --env-file .\integration\.env -f .\integration\compose.yaml `
  --profile tests run --rm backend-live-tests
```

The `tests` profile covers all five backends. For PostgreSQL the suite checks
both an explicitly empty in-scope policy and [cleanup after final removal](../../pact-postgresql/README.md#final-database-cleanup)
using the accepted database binding. See the [external lifecycle matrix](testing.md#external-lifecycle-matrix-b12)
for rename, recreation and recovery scenarios.

Artifact Keeper 1.11.1 distinguishes permission CRUD from content enforcement.
An artifact-only grant does **not** open the repository download gate.
See [target semantics](../../pact-artifact-keeper/README.md#target-semantics)
for download, project inheritance, CIDR and lost-response checks.

The enforcement suite requires `current`. Its CIDR scenario additionally needs
`PACT_IT_ARTIFACT_KEEPER_ALLOWED_PROBE_URL`,
`PACT_IT_ARTIFACT_KEEPER_DENIED_PROBE_URL`, and
`PACT_IT_ARTIFACT_KEEPER_ALLOWED_PROBE_HOST` (the allowed proxy's IP or a DNS name
resolvable by the test runner). Compose and compatibility CI configure these
automatically. Without the allowed-probe URL, that one scenario is skipped;
the other current-profile enforcement checks still run. The probe proxies use
real TCP addresses; do not configure them as trusted forwarding proxies in AK.
Name-resolution scenarios create temporary groups, repositories/artifacts and
projects. They verify exact name-to-ID mapping, repository scope, revision
selectors, and no grant rewrite when switching a named declaration to equivalent
IDs. Artifact Keeper 1.5.1 is no longer supported; `api-profile: legacy` fails
at backend initialization before any request. Image 1.0.6 is the last compatible
release for that server version.
The Compose defaults and `integration/.env.example` use:

```dotenv
ARTIFACT_KEEPER_VERSION=1.11.1
PACT_IT_ARTIFACT_KEEPER_API_PROFILE=current
```

Use separate Compose project names (`-p`) for different server versions so their
databases and storage volumes are isolated. Do not downgrade an upgraded database.
The profile is passed to the Maven runner and both E2E apply/cleanup configurations.

Compose sets the server's `ADMIN_PASSWORD` setting.
The bootstrap job reads the one-time admin password from the storage volume
when upgrading an existing test volume, then changes it to the configured
test admin password before creating fixtures.

The bootstrap creates the dedicated Ranger HDFS service and Artifact Keeper
test user/repositories. Ranger's test image also provides Ozone, Trino, and
Kafka service definitions; bootstrap explicitly ensures their `pact-it-ozone`,
`pact-it-trino` and `pact-it-kafka` test services, including on fresh databases.
If Ranger concurrently creates a demo service during bootstrap, a duplicate
response is accepted only after an exact read confirms the expected service
type; the bootstrap does not retry the write or ignore lookup failures.
Compose sets `PACT_IT_RANGER_DISPOSABLE=true` for the Maven tests. Only the
four exact default `pact-it-<type>` fixture names may start with existing policies, including
policies created automatically by Ranger. No corresponding backend applications
are started. The bootstrap rejects an Artifact Keeper instance with existing
permissions. If a failed test leaves data behind, reset the
disposable local stack with:

```powershell
docker compose --env-file .\integration\.env -f .\integration\compose.yaml down -v
```

`down -v` deletes all local test databases and stored data. Do not use this
Compose project with production or shared backends.

To run the PACT end-to-end path through the `filesystem` state provider,
reconcile grants to Ranger, Artifact Keeper, PostgreSQL and Elasticsearch, then reconcile an
empty state to clean them up:

```powershell
docker compose --env-file .\integration\.env -f .\integration\compose.yaml `
  --profile e2e run --rm pact-e2e
```

Use a fresh volume so PostgreSQL initializes `pact_checkpoints`. The
[filesystem E2E](testing.md#other-test-entry-points-and-execution) applies
successive snapshots through one application instance. `PactE2E.java`
expands fixture markers and creates the Elasticsearch user and indices.
The filesystem provider itself accepts neither identities nor environment
variable substitutions in the snapshot.

## Kubernetes to Artifact Keeper E2E and process restart

The `kubernetes` profile starts a disposable, privileged k3s container. It does
not use or modify Docker Desktop's Kubernetes cluster or the user's kubeconfig.
Run it with Artifact Keeper 1.11.1 / `current` selected as above:

```powershell
docker compose --env-file integration/.env -p pact-k8s-it -f integration/compose.yaml `
  --profile kubernetes build artifact-keeper-bootstrap
docker compose --env-file integration/.env -p pact-k8s-it -f integration/compose.yaml `
  --profile kubernetes run --rm kubernetes-artifact-keeper-tests
docker compose --env-file integration/.env -p pact-k8s-it -f integration/compose.yaml `
  --profile kubernetes down -v
```

`KubernetesArtifactKeeperLiveIntegrationTest` checks named targets, mixed
principals and CIDRs through a real API and controller. It verifies stable
permission IDs across a JVM restart, replacement IDs after recreation,
periodic repair with unchanged overlapping declarations and final cleanup.
Project wildcard checks exercise permission CRUD. The separate enforcement
suite verifies downloads.

The tests create and remove only their dedicated
`integration.pactproject.github.io` CRD and namespace when absent, and require
that CRD to contain no existing resources cluster-wide. The generated k3s admin
kubeconfig is shared only with the disposable runner; the runner removes its
temporary copy on exit. `down -v` removes the cluster and credentials volume.
The CI workflow runs these E2Es separately from the Artifact Keeper live-test job.
Set `PACT_INTEGRATION_TEST_IMAGE` to select a separately tagged local runner
image; the default is `pact-integration-tests:local`.
