# Test contract and coverage map

## PACT 14 module tests

With `--adopt-jar`, the [CLI test](../../integration/scripts/check-unit-app.py) also runs
the standalone PostgreSQL export tool on a disposable cluster. It checks full coverage, partial prefix
and fixed-width masks, literal wildcards, overloads, grant options and a wrong
database name. It also checks native defaults for multiple creators and
recipients, explicit empty exceptions, and the separation of inferred grants
from native defaults. All drafts must have an empty direct ACL diff. The test
checks the recommended SQL on objects created before and after the default grant.

The SPI tests verify repeated full passes
(`UnitEngineTest.everyPassRechecksAllUnitsIncludingUnchangedSiblings`)
and client call counts for unchanged Grafana ACLs
(`GrafanaUnitsTest.sharesOneCatalogPerPhaseWithoutReusingItAcrossPasses`)
and Elasticsearch users
(`ElasticsearchUnitsTest.rechecksThousandUsersWithoutRewritingUnchangedGrants`).

- [RangerBackendTest](../../pact-ranger/src/test/java/io/github/pactproject/ranger/RangerBackendTest.java) covers lost creates, full-service cleanup, rejection of legacy label-only checkpoints and service replacement.
- [RangerPolicySyncTest](../../pact-ranger/src/test/java/io/github/pactproject/ranger/sync/RangerPolicySyncTest.java) checks catalog service boundaries, policy exceptions, additional resources and omitted empty group and role lists.
- [ArtifactKeeperUnitsTest](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/ArtifactKeeperUnitsTest.java) covers unchanged catalog reads, created account validation and confirmed cleanup.
- [ElasticsearchUnitsTest](../../pact-elasticsearch/src/test/java/io/github/pactproject/elasticsearch/ElasticsearchUnitsTest.java) covers exact assignments, restart after lost responses, v1 rejection, binding checks and Secret rotation.
- [GrafanaUnitsTest](../../pact-grafana/src/test/java/io/github/pactproject/grafana/GrafanaUnitsTest.java) covers object bindings, verified ACL replacement, login changes and dashboard moves between writes. [GrafanaHttpClientTest#cleanupRefreshesOnlyCandidateFolderChainsAndStillReadsEverySearchPage](../../pact-grafana/src/test/java/io/github/pactproject/grafana/GrafanaHttpClientTest.java) counts search and folder detail requests during cleanup.
- [PostgreSqlPolicyTest#wildcardSiblingKeepsExactEmptyTableOverride](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/compile/PostgreSqlPolicyTest.java) checks independent selector paths. [PostgreSqlLiveIntegrationTest#sqlDiffMatchesFullCatalogAcrossSelectorsAndCleanup](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlLiveIntegrationTest.java) verifies the resulting table ACL on PostgreSQL.

- [AclPolicyTest](../../pact-postgresql-policy/src/test/java/io/github/pactproject/postgresql/policy/AclPolicyTest.java) covers pure ACL decisions.
- [UnitEngineTest](../../pact-core/src/test/java/io/github/pactproject/core/UnitEngineTest.java) covers ordered registration, per-unit validation, typed bindings, presence-only checkpoints, recovery and release. A superseded pass preserves completed units and stops before the next validation or checkpoint. A shared store failure stops all remaining backends, including pending cleanup, until a fresh pass.
- [KubernetesPeriodicReconciliationTest#informerSupersedesSnapshotWithoutPublishingStaleStatus](../../pact-kubernetes/src/test/java/io/github/pactproject/kubernetes/KubernetesPeriodicReconciliationTest.java) exercises a new declaration arriving during an accepted unit.
- [KubernetesPeriodicReconciliationTest#unitFinishesAcceptedSnapshotAndPollingPicksUpSecretRotation](../../pact-kubernetes/src/test/java/io/github/pactproject/kubernetes/KubernetesPeriodicReconciliationTest.java) covers rotation without a Secret watch.
- [KubernetesPeriodicReconciliationTest#unitResyncIsIdleButAnEventRechecksEveryParticipatingBackend](../../pact-kubernetes/src/test/java/io/github/pactproject/kubernetes/KubernetesPeriodicReconciliationTest.java) checks idle resyncs and instance coverage after an event.
- [KubernetesPeriodicReconciliationTest#unitTimerRechecksUnchangedInputs](../../pact-kubernetes/src/test/java/io/github/pactproject/kubernetes/KubernetesPeriodicReconciliationTest.java) checks periodic drift repair scheduling.
- [KubernetesPeriodicReconciliationTest#unitDiagnosticsAreScopedRetainedOnOutageAndClearedOnRecovery](../../pact-kubernetes/src/test/java/io/github/pactproject/kubernetes/KubernetesPeriodicReconciliationTest.java) checks origin filtering, retention during an outage and removal after recovery.
- [PostgreSqlUnitsTest#snapshotReportsOnlyDeclarationsReferencingMissingRoleAndNeverCleansBlockedBackend](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlUnitsTest.java) checks two declarations for the same database, blocked input and final cleanup.
- [PostgreSqlUnitsTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlUnitsTest.java) checks adoption before first write, database isolation, physical bindings, origin reporting, incomplete forecasts, final cleanup after an explicit empty scope and retry after a lost cleanup response.
- [PostgreSqlLiveIntegrationTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlLiveIntegrationTest.java) exercises unit validation, dry-run and actual table privileges on a disposable cluster.
- [PostgreSqlUnitProviderLiveIntegrationTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlUnitProviderLiveIntegrationTest.java) drives the unit provider through Kubernetes mock events and checks final revocation on a live PostgreSQL database.
- [PostgreSqlUnitStoreTest](../../pact-store/src/test/java/io/github/pactproject/store/PostgreSqlUnitStoreTest.java) checks the storage adapter.
- [PostgreSqlUnitStoreLiveIntegrationTest](../../pact-store/src/test/java/io/github/pactproject/store/PostgreSqlUnitStoreLiveIntegrationTest.java) checks durable transitions on a [disposable database](../../pact-store/README.md).

This is the shared testing contract for new backends and changes to existing
ones. Backend-specific scope and supported capabilities remain defined in each
module README. [backend development](backend-development.md) defines the
implementation contract. The [integration guide](integration-tests.md) defines
live environments, isolation and commands.

Update requirements, test references and the affected module README in the
same change. A requirement below is not a claim that every existing backend
already satisfies it. Coverage describes assertions in source, not the result
of a particular run. Report execution and skipped scenarios separately.

## Required backend scenarios

| ID | Required assertion | Appropriate boundary |
| --- | --- | --- |
| B01 | Configuration defaults to authoritative reconciliation; required/unknown/removed keys fail clearly; the registered factory is discoverable. Explicit compatibility modes retain their documented boundary. | Config/factory and ServiceLoader tests. |
| B02 | Arbitrary configured IDs work, separate instances do not share ownership/state, and foreign backend IDs are rejected instead of ignored. | Compiler/backend tests; core routing is tested once centrally. |
| B03 | Validate the complete source and resolve references before mutating each unit. Independent units can succeed. | Check failures and writes by physical scope. |
| B04 | Create/update/delete/no-op and deterministic aggregation/normalization work. Reordering equivalent declarations or using equivalent references does not rewrite permissions. Repeat application directly through the plugin/synchronizer to establish idempotency. | Diff/synchronizer/backend tests. Core's equality shortcut is insufficient evidence. |
| B05 | Empty desired state/final removal revokes in-scope rights. Previous and desired targets retain cleanup scope; unrelated scopes survive. | Backend unit tests and live cleanup assertions. |
| B06 | The default removes undeclared rights within the documented scope, including manually added rights. Each opt-in preservation mode preserves only its documented objects and rejects ownership collisions. | Synchronizer tests plus live native ACL/ownership checks. |
| B07 | Reconcile drift from current declarations on every pass, including after restart. | Compare live grants after external edits and verify unchanged objects avoid rewrites. |
| B08 | Inject a lost response after a real or simulated mutation. | Verify that a retry converges and permissions remain removable. |
| B09 | Client mapping, authentication, quoting/encoding, complete pagination, malformed responses and failed reads are tested. A partial catalog must never be treated as an empty or complete actual state. Test applicable timeout/retry behavior. | Local HTTP/HTTPS server or JDBC boundary, with live native semantics. |
| B10 | Passwords, API tokens/keys and Authorization values are masked in errors, nested causes, logs and durable state. Preserve useful non-secret details. Persistent resources are closed, including initialization failures; closing does not revoke access. | Synthetic reflected-secret failures that also assert diagnostic details survive, state/status checks, client/application lifecycle tests. |
| B11 | Recover uncertain scopes on the latest source, including empty input. | Reuse the store after a failed pass and a new engine instance. |
| B12 | External rename/move/deletion/recreation preserves native object identity and permits safe in-scope cleanup. Document name versus ID selectors, cascade behavior and repair triggers; exercise the applicable matrix below. | Stateful resolver/backend tests, with real-service checks for deletion, reused names, enforcement and restart. |

Every backend must cover B08 (an effective write followed by error/lost response,
checkpoint recovery and retry) and B11 as applicable to its scope. Every catalog read
must cover B09 completeness: all pages/entries, later read failure, malformed or
inconsistent metadata, repeated IDs and premature termination. Unpaged SQL/SDK
catalogs need equivalent complete-read/failure tests, not artificial pagination.
Use [diagnostics](diagnostics.md) for required logging assertions.

Use observable state and mutation counts, not only successful return values.
Assert ordering only where correctness depends on it (for example, validation
before writes or identity creation before grants). Independent deletes need
not have a particular order. Do not require extra abstraction layers or tests
that merely restate Java set operations.

## External lifecycle matrix (B12)

| Scenario | Required assertion |
| --- | --- |
| Rename/move, stable native ID | ID selectors retain the object; name/parent selectors follow documented semantics without broadening scope. Current equivalent references are a no-op. |
| Missing desired target/principal | Fail before writes in the affected unit, except explicitly supported principal creation. |
| Missing previous target or orphan actual permission | Native cascade is converged; revoke remaining physical grant IDs precisely in scope without resolving a missing display name. Preserve duplicates; report safe failure when scope/type cannot be established. |
| Reuse a name with a new ID; use an ID-looking name or repeat a name across parents/types/backends | Name selectors re-resolve on actual apply; old IDs never silently bind to replacements. Reject ambiguity and preserve typed identity and scope. |
| Catalog error/incompleteness | Zero writes; do not infer deletion from authorization/transport failures, filtered data or missing pages. |
| Change after preview | Apply resolves references again and checks physical bindings. A preview grants no authority to write. |
| Equal source | Each reconciliation rechecks live state. Events, scheduled passes and startup trigger repair. |

Apply this matrix to supported native objects/principals. Record non-applicable
cases and coverage gaps explicitly. See
[reference lifetime rules](backend-development.md#external-deletion-recreation-and-reference-lifetime).

## Capability-dependent scenarios

| ID | When supported | Required assertions |
| --- | --- | --- |
| C01 | Names/IDs and catalogs | Equivalent name/ID inputs, ambiguity/missing references, parent/type/version preservation, every page, cache lifetime and alias conflicts before writes. |
| C02 | Identities | Identity-only state; ensure true/false; account creation before grants; generated passwords are creation-only; explicit Secret version rotation; no account deletion on grant removal; documented irreversible effects. Unsupported explicit identities fail during validation. |
| C03 | Native permission branches | Every supported hierarchy/privilege family, wildcards, deny/masks/filters, routine signatures, default privileges and overrides as applicable. Confirm actual service behavior rather than only compiler output. |
| C04 | HTTPS/private CA | Correct CA succeeds; absent/wrong CA and hostname mismatch fail. TLS configuration is local to the client; cleanup releases its resources. |
| C05 | Enforcement | Use the granted principal to attempt allowed and denied operations before/after revocation and across scope boundaries. CRUD alone proves storage, not enforcement. Record server limitations as characterization tests. |

Non-applicable capabilities need a documented reason, not empty placeholder
tests. An unsupported request must not silently succeed.


## Shared coordination and provider tests

Backend scenario tests use `UnitSession` from the core test JAR. Each session
owns a real `UnitEngine` and one in-memory checkpoint store. Calls submit
only current declarations. Empty input after a confirmed write tests release.
Empty input with no history must leave external permissions alone.

The Kubernetes suite exercises overlapping sources, final removal, Secret
rotation, source invalidation, blocked instances and error reporting. The live
two-JVM test re-reads current objects. The packaged CLI test separately checks
durable restart recovery against PostgreSQL.

## Backend evidence and remaining gaps

- [UnitEngineTest#partialFailureRetainsUncertaintyAcrossRetriesAndReleasesOnLatestSource](../../pact-core/src/test/java/io/github/pactproject/core/UnitEngineTest.java)
- [UnitEngineTest#supersededDuringValidationNeverAdoptsScope](../../pact-core/src/test/java/io/github/pactproject/core/UnitEngineTest.java)
- [KubernetesPeriodicReconciliationTest#unitFinalRemovalRetriesWithoutAnotherEventAndIncompleteListsCannotRelease](../../pact-kubernetes/src/test/java/io/github/pactproject/kubernetes/KubernetesPeriodicReconciliationTest.java)
- [KubernetesPeriodicReconciliationTest#unitBackendFailuresAndMissingSecretsDoNotSuppressHealthyPeers](../../pact-kubernetes/src/test/java/io/github/pactproject/kubernetes/KubernetesPeriodicReconciliationTest.java)
- [ArtifactKeeperUnitsTest#lostFirstResponseStillAllowsVerifiedCleanup](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/ArtifactKeeperUnitsTest.java)
- [RangerBackendTest#serviceUnitReleasesAdoptedServiceAfterLostCreate](../../pact-ranger/src/test/java/io/github/pactproject/ranger/RangerBackendTest.java)
- [GrafanaUnitsTest#previewAggregatesAliasesAndFinalRemovalVerifiesAndReleases](../../pact-grafana/src/test/java/io/github/pactproject/grafana/GrafanaUnitsTest.java)
- [ElasticsearchBackendTest#invalidUserDoesNotBlockIndependentIdentity](../../pact-elasticsearch/src/test/java/io/github/pactproject/elasticsearch/ElasticsearchBackendTest.java)
- [PostgreSqlUnitsTest#finalCleanupRetriesAfterLostResponseWithoutTouchingOtherDatabases](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlUnitsTest.java)
- [PostgreSqlUnitsTest#unknownPasswordOutcomeForcesCurrentSecretEvenWhenTheVersionReverts](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlUnitsTest.java)
- [PostgreSqlRandomizedAclLiveIntegrationTest#randomizedSequencesConvergeToIndependentDirectAclModel](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlRandomizedAclLiveIntegrationTest.java)

Live tests require disposable services. Ranger tests inspect ServiceDefs and
policy API responses. They cannot establish enforcement in other applications.
Check each plugin README for scope, account retention and protocol limits.

## Complete JUnit suite inventory

### pact-api

- [DiagnosticSanitizerTest](../../pact-api/src/test/java/io/github/pactproject/api/DiagnosticSanitizerTest.java)

### pact-app

- [PactConfigLoaderTest](../../pact-app/src/test/java/io/github/pactproject/app/config/PactConfigLoaderTest.java)
- [PactConfigValidatorTest](../../pact-app/src/test/java/io/github/pactproject/app/config/PactConfigValidatorTest.java)
- [PactComponentsFactoryTest](../../pact-app/src/test/java/io/github/pactproject/app/PactComponentsFactoryTest.java)
- [PluginLoaderTest](../../pact-app/src/test/java/io/github/pactproject/app/plugin/PluginLoaderTest.java)

### pact-artifact-keeper

- [ArtifactKeeperBackendTest](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/ArtifactKeeperBackendTest.java)
- [ArtifactKeeperConfigTest](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/ArtifactKeeperConfigTest.java)
- [ArtifactKeeperEnforcementLiveIntegrationTest](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/ArtifactKeeperEnforcementLiveIntegrationTest.java)
- [ArtifactKeeperLiveIntegrationTest](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/ArtifactKeeperLiveIntegrationTest.java)
- [ArtifactKeeperNameResolutionTest](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/ArtifactKeeperNameResolutionTest.java)
- [ArtifactKeeperUnitsTest](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/ArtifactKeeperUnitsTest.java)
- [ArtifactKeeperCatalogTest](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/client/ArtifactKeeperCatalogTest.java)
- [ArtifactKeeperHttpClientTest](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/client/ArtifactKeeperHttpClientTest.java)
- [ArtifactKeeperRetryTest](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/client/ArtifactKeeperRetryTest.java)
- [RateLimitPolicyTest](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/client/RateLimitPolicyTest.java)
- [ArtifactKeeperCompilerTest](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/compile/ArtifactKeeperCompilerTest.java)
- [ArtifactKeeperDiffTest](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/sync/ArtifactKeeperDiffTest.java)
- [ArtifactKeeperResolverTest](../../pact-artifact-keeper/src/test/java/io/github/pactproject/artifactkeeper/sync/ArtifactKeeperResolverTest.java)

### pact-core

- [UnitEngineTest](../../pact-core/src/test/java/io/github/pactproject/core/UnitEngineTest.java)

### pact-elasticsearch

- [ElasticsearchHttpClientTest](../../pact-elasticsearch/src/test/java/io/github/pactproject/elasticsearch/client/ElasticsearchHttpClientTest.java)
- [ElasticsearchTlsTest](../../pact-elasticsearch/src/test/java/io/github/pactproject/elasticsearch/client/ElasticsearchTlsTest.java)
- [ElasticsearchRoleCompilerTest](../../pact-elasticsearch/src/test/java/io/github/pactproject/elasticsearch/compile/ElasticsearchRoleCompilerTest.java)
- [ElasticsearchBackendTest](../../pact-elasticsearch/src/test/java/io/github/pactproject/elasticsearch/ElasticsearchBackendTest.java)
- [ElasticsearchConfigTest](../../pact-elasticsearch/src/test/java/io/github/pactproject/elasticsearch/ElasticsearchConfigTest.java)
- [ElasticsearchLiveIntegrationTest](../../pact-elasticsearch/src/test/java/io/github/pactproject/elasticsearch/ElasticsearchLiveIntegrationTest.java)
- [ElasticsearchUnitsTest](../../pact-elasticsearch/src/test/java/io/github/pactproject/elasticsearch/ElasticsearchUnitsTest.java)

### pact-filesystem

- [FileSystemStateProviderTest](../../pact-filesystem/src/test/java/filesystem/FileSystemStateProviderTest.java)

### pact-grafana

- [GrafanaBackendTest](../../pact-grafana/src/test/java/io/github/pactproject/grafana/GrafanaBackendTest.java)
- [GrafanaCompilerTest](../../pact-grafana/src/test/java/io/github/pactproject/grafana/GrafanaCompilerTest.java)
- [GrafanaConfigTest](../../pact-grafana/src/test/java/io/github/pactproject/grafana/GrafanaConfigTest.java)
- [GrafanaHttpClientTest](../../pact-grafana/src/test/java/io/github/pactproject/grafana/GrafanaHttpClientTest.java)
- [GrafanaLiveIntegrationTest](../../pact-grafana/src/test/java/io/github/pactproject/grafana/GrafanaLiveIntegrationTest.java)
- [GrafanaProviderTest](../../pact-grafana/src/test/java/io/github/pactproject/grafana/GrafanaProviderTest.java)
- [GrafanaUnitsTest](../../pact-grafana/src/test/java/io/github/pactproject/grafana/GrafanaUnitsTest.java)

### pact-kubernetes

- [DataAccessCompilerTest](../../pact-kubernetes/src/test/java/io/github/pactproject/kubernetes/compile/DataAccessCompilerTest.java)
- [ValueParserTest](../../pact-kubernetes/src/test/java/io/github/pactproject/kubernetes/compile/ValueParserTest.java)
- [KubernetesConfigTest](../../pact-kubernetes/src/test/java/io/github/pactproject/kubernetes/config/KubernetesConfigTest.java)
- [KubernetesArtifactKeeperLiveIntegrationTest](../../pact-kubernetes/src/test/java/io/github/pactproject/kubernetes/KubernetesArtifactKeeperLiveIntegrationTest.java)
- [KubernetesLiveIntegrationTest](../../pact-kubernetes/src/test/java/io/github/pactproject/kubernetes/KubernetesLiveIntegrationTest.java)
- [KubernetesPeriodicReconciliationTest](../../pact-kubernetes/src/test/java/io/github/pactproject/kubernetes/KubernetesPeriodicReconciliationTest.java)
- [KubernetesStateProviderTest](../../pact-kubernetes/src/test/java/io/github/pactproject/kubernetes/KubernetesStateProviderTest.java)

### pact-postgresql

- [JdbcOwnershipTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/client/JdbcOwnershipTest.java)
- [JdbcPostgreSqlClientTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/client/JdbcPostgreSqlClientTest.java)
- [JdbcReferencesTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/client/JdbcReferencesTest.java)
- [PostgreSqlPolicyTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/compile/PostgreSqlPolicyTest.java)
- [PostgreSqlConfigTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlConfigTest.java)
- [PostgreSqlDblinkLiveIntegrationTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlDblinkLiveIntegrationTest.java)
- [PostgreSqlLiveIntegrationTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlLiveIntegrationTest.java)
- [PostgreSqlOwnershipLiveIntegrationTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlOwnershipLiveIntegrationTest.java)
- [PostgreSqlRandomizedAclLiveIntegrationTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlRandomizedAclLiveIntegrationTest.java)
- [PostgreSqlSixDataAccessLiveIntegrationTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlSixDataAccessLiveIntegrationTest.java)
- [PostgreSqlUnitProviderLiveIntegrationTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlUnitProviderLiveIntegrationTest.java)
- [PostgreSqlUnitsTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/PostgreSqlUnitsTest.java)
- [RoleMembershipDiffTest](../../pact-postgresql/src/test/java/io/github/pactproject/postgresql/sync/RoleMembershipDiffTest.java)

### pact-postgresql-policy

- [AclPolicyTest](../../pact-postgresql-policy/src/test/java/io/github/pactproject/postgresql/policy/AclPolicyTest.java)

### pact-ranger

- [RangerCatalogTest](../../pact-ranger/src/test/java/io/github/pactproject/ranger/client/RangerCatalogTest.java)
- [RangerHttpClientTest](../../pact-ranger/src/test/java/io/github/pactproject/ranger/client/RangerHttpClientTest.java)
- [RangerPolicyCompilerTest](../../pact-ranger/src/test/java/io/github/pactproject/ranger/compile/RangerPolicyCompilerTest.java)
- [RangerBackendTest](../../pact-ranger/src/test/java/io/github/pactproject/ranger/RangerBackendTest.java)
- [RangerConfigTest](../../pact-ranger/src/test/java/io/github/pactproject/ranger/RangerConfigTest.java)
- [RangerLiveIntegrationTest](../../pact-ranger/src/test/java/io/github/pactproject/ranger/RangerLiveIntegrationTest.java)
- [RangerPolicySyncTest](../../pact-ranger/src/test/java/io/github/pactproject/ranger/sync/RangerPolicySyncTest.java)

### pact-store

- [PostgreSqlUnitStoreLiveIntegrationTest](../../pact-store/src/test/java/io/github/pactproject/store/PostgreSqlUnitStoreLiveIntegrationTest.java)
- [PostgreSqlUnitStoreTest](../../pact-store/src/test/java/io/github/pactproject/store/PostgreSqlUnitStoreTest.java)

## Other test entry points and execution

- [PactE2E.java](../../integration/e2e/PactE2E.java) and
  [run-e2e.sh](../../integration/scripts/run-e2e.sh) apply desired then empty state
  through the same application and inspect actual cleanup. The PostgreSQL
  scenario revokes while its database remains referenced, then removes the
  final reference and verifies the grant is revoked.
  Current filesystem E2E covers Ranger, Artifact Keeper, PostgreSQL and
  Elasticsearch. Elasticsearch asserts real read/write enforcement, a privilege
  update, another-index denial, revocation and generated-role removal; fixture
  user/index cleanup is separate.
- [check-helm.py](../../integration/scripts/check-helm.py) validates Helm renders,
  private-CA mounts, init containers and hardened filesystem settings. It is
  separate from Maven and needs Helm/PyYAML.
- [artifact-keeper-compatibility.yml](../../.github/workflows/artifact-keeper-compatibility.yml)
  and [elasticsearch-integration.yml](../../.github/workflows/elasticsearch-integration.yml)
  run focused live environments. They do not establish PostgreSQL/Ranger live
  results; the complete Compose runner has separate scenarios for those.
- [test-documentation.yml](../../.github/workflows/test-documentation.yml) checks the
  test inventory and file/method references on pull requests and master pushes.
- [filesystem-e2e.yml](../../.github/workflows/filesystem-e2e.yml) runs the application
  E2E for all four backends, including real Elasticsearch authorization checks.

Run with JDK 21 (preview is enabled in Maven):

```text
mvn -B -pl <changed-modules> -am test
mvn -B test
python integration/scripts/check-test-contract.py
```

The documentation checker checks file/method references and test-class inventory;
it cannot decide whether assertions actually satisfy a requirement. Review both
when changing semantics. Maven's default run skips opt-in live suites; local
HTTP/HTTPS unit tests still need loopback networking. Use the integration guide
for live commands and report the exact profile/service versions executed.

Keep tests at distinct boundaries: provider parsing, compiler, adapter, backend,
and enforcement are complementary. Mock restart and two-JVM restart are also
different guarantees. Keep these scenarios; parameterize repeated input shapes
where useful. Large PostgreSQL live fixtures can be extracted for readability
without removing native ACL scenarios.
