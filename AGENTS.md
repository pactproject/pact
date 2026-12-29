# Working on PACT

For infrastructure changes, start with the [access review guide](docs/operations/access-review.md)
and the [backend index](docs/README.md#find-a-service). A review is read-only.

PACT is a Java 21 / Maven plugin project for declarative access reconciliation.
These instructions cover both new backends and changes to existing plugins.

## Before making changes

- Read `README.md`, `docs/development/backend-development.md`, the affected backend README,
  its factory/config, compiler/resolver, synchronizer, client, and tests.
  Read `docs/development/testing.md` for the shared test contract and current coverage map.
  Read `docs/development/integration-tests.md` before running live tests. For Elasticsearch,
  also consult `pact-elasticsearch/docs/recipes.md`.
- Inspect `git status` and existing diffs first. Work may already be in progress,
  including in this file; preserve unrelated staged and unstaged changes.
- Trace the public declaration through its state provider, `pact-api`, core,
  backend and protocol adapter. A working direct client call alone does not
  establish that a DataAccess or filesystem declaration works end to end.
- Distinguish required behavior, current implementation, and known gaps. When
  docs, code, and tests disagree, report the concrete discrepancy. Ask the user
  about unresolved authorization semantics; continue independent work without
  guessing destructive behavior. Do not treat an existing bug as a template.

## Architecture

- In PACT 14, `pact-api` contains the shared declarations and factories.
  Backend plugins use `pact-spi`. Storage implements `pact-core-api`.
  `pact-core` routes by configured ID and runs independent units.
- `pact-app` validates configuration, loads plugins, creates clients, and runs
  either a snapshot provider or a long-running managed provider. Backend and
  provider factories are discovered through Java `ServiceLoader`.
- Keep backend-specific behavior inside its plugin. A backend ID is an arbitrary
  configured instance name, not a plugin type or a hard-coded service name.
  Support several instances of the same plugin; keep their state, credentials,
  ownership markers and caches separate. Do not add a core dispatch branch for
  a new service. The Kubernetes compiler's existing `registry` special case is
  a compatibility path, not a pattern for new backend IDs.
- Follow the existing backend layers: pure compiler/validation, immutable model,
  read-only reference resolution, diff/synchronization, narrow client interface,
  and HTTP/JDBC implementation. The backend coordinates these responsibilities.
- Resolve and validate the complete desired state before deleting or creating
  permissions. Reject missing required names and ambiguous references. Treat
  zero matches as valid only where the documented selector contract permits
  them. Preserve target type and scope when converting names to IDs.
- Desired state is authoritative within the documented backend scope. Do not
  silently introduce preserve-unmanaged behavior or broaden that scope.
  The required default for all backends is `authoritative`; read the module README for the exact boundary. Changes to defaults
  require documented migration, not an incidental documentation/refactor fix.
- Registration and preview are read-only. Validate before mutating each unit.
  A failed unit can leave other units applied. Recover from the latest source
  and live service state using the durable checkpoint described below.

## Shared state and provider contracts

- `PactState` contains immutable sets of accesses, identities and resource scopes. An `Access`
  has one principal, a `Resource(backendId, target)` with string-valued target
  fields, and typed attributes from `api.value.Value`. Preserve backend-native
  hierarchies instead of flattening them into one resource string. Arrays of
  attributes become sets; never depend on declaration iteration order.
- `Identity` is separate from grants and keyed by backend ID/principal.
  Conflicting identities fail. Define whether the plugin supports identity-only
  state, ensure/create, passwords and removal; unsupported requests must not be
  silently accepted. An access principal and the credential PACT connects with
  have different responsibilities.
- Plugins validate supported identity features. Ranger, Grafana and Artifact
  Keeper reject explicit identities. Preserve documented access-driven ensure.
- Identity equality uses ensure, password source and version, not password
  plaintext. Preserve `withoutSecrets()` / `withoutPassword()` behavior.
  Use `SecretValue`, reveal it only at the client boundary, and do not retain
  plaintext in applied state, status, logs or durable snapshots. Password
  changes cannot be compensated when the service cannot reveal the old value.
- Filesystem input is `accesses[].principal`, `resource.backendId`,
  `resource.target`, and `attributes`. Its current provider loads accesses only;
  it has no identity parser, target-list expansion or durable applied-state
  store. Do not advertise those capabilities without implementing them.
- Kubernetes input is `spec.resources[]` with exactly one backend-ID location
  plus `access`; `users` expands into individual accesses. Generic access fields
  other than `users` pass through as typed attributes. Target lists expand to
  a Cartesian product of concrete targets. New plugins should work through
  this generic path with arbitrary IDs.
- Kubernetes `spec.identities` is independent of grants. Secret references default
  to the DataAccess namespace. A cross-namespace lookup requires an explicit
  `passwordSecretRef.namespace` and the target Secret's
  `<group>/password-secret-from` annotation allowing the source namespace.
  Resource-version changes trigger rotation on resync. Secret RBAC should use named `get` with `resourceNames`,
  not cluster-wide Secret listing/watching. Identity ownership is exclusive
  across DataAccess resources for each backend/principal.
- Explicit identities default to `ensure: true`; `ensure: false` requires an
  existing account. Select exactly one `backend: id` or non-empty
  `backends: [id1, id2]`. The list expands to separate backend/principal
  identities with the same options and Secret reference; conflicts and
  ownership are checked after expansion. Preserve legacy singular input.
- The controller builds the aggregate from a complete current LIST. Never
  translate read failures into an empty aggregate. Preserve blocked instances.
  Source changes supersede the pass at unit boundaries. Retry failures even
  after the last declaration is gone. Check `pact-kubernetes/README.md` for
  Secret polling, periodic reconciliation and finalizer handling.
- Only publish localized errors in `status.errors`, guarded by UID and generation.
  Preserve legacy snapshot fields without using them as input. Use opaque
  origins in the SPI. Keep Kubernetes types out of core and backend plugins.
- For preview, overlay deletes and upserts before compiling the proposed
  aggregate. Return secret-free display text with known changes and warnings.
  Keep SQL formatting inside PostgreSQL. Never execute preview text.

## Implement a backend

Read [the design and review checklist](docs/development/backend-development.md).
Document scope, selector semantics, destructive effects, membership and password
behavior, required privileges, supported server versions and failure recovery
in the module README and tests before implementation.

- Validate all inputs for a unit before mutations, including identity changes.
  Reject unsupported keys and ambiguous references. Load every page and
  verify completeness. Never turn read failure into absence.
- Resolve names to typed IDs in the correct parent. Guard against external
  rename, deletion, recreation, stale names, duplicate grants and collisions.
  Verify ownership before removing anything. Preserve unrelated scopes.
- Keep service-specific code in the plugin. Separate deterministic policy
  decisions from network and database calls. Use immutable values and
  narrow clients. Avoid unused layers, global caches and shared credentials.
- Bind SQL values, quote identifiers and encode URL components safely.
  Expose checked, sanitized failures and map attributable diagnostics to
  opaque origins. Close clients on factory failure and shutdown. Closing a
  plugin must never revoke grants or remove users.
- Never delete accounts on grant removal. Preserve existing defaults, aliases,
  generated names and persisted formats unless migration is explicitly in scope.

## Unit execution and recovery

- Read `pact-core/README.md`, `pact-store/README.md` and `docs/operations/installation.md`.
  Use one writer per physical scope. Check backend type, physical binding and
  format before interpreting a checkpoint. Do not silently adopt replacements.
- Register every previous unit key exactly once, including cleanup. Only
  active or previously participating backends may receive empty-state cleanup.
  A complete input with no declarations differs from an unavailable source.
- Use `SimpleUnit` when participation alone suffices for recovery. Otherwise
  use a typed, versioned, secret-free `Unit<S>` checkpoint. Resolve references,
  then call `context.begin(state)` once before the first mutation, including
  for a no-op adoption. Retain every binding needed after a partial write.
- Verify the outcome before returning the checkpoint or Optional.empty(). Release only after
  cleanup. Recover after restart or a lost response by reconciling the latest
  declarations. Never replay a checkpoint as desired grants. Do not compensate
  successful peers. A detected shared store failure stops the pass.
- Recheck live state on every participating pass, even for equal declarations.
  Equal checkpoints can skip persistence. Preview cannot begin writes.
  Both snapshot and managed application modes require the PostgreSQL store.

## Adding a plugin to the distribution

Follow the [distribution checklist](docs/development/backend-development.md#include-a-backend-in-the-pact-distribution).
Use `${pact.api.version}` for the API dependency. Keep module versions
independent. Verify both Dockerfile lists, shared classloader compatibility
and packaged ServiceLoader discovery. Update provider examples, the service
index and applicable Compose, runner and CI fixtures.

## Updating an existing backend

- Preserve accepted declarations, aliases, generated names, ownership metadata,
  configuration defaults and snapshot formats unless the requested change
  explicitly includes a migration. Add regression cases for the old contract.
- Separate structural cleanup from changes to deletion scope, default mode,
  identity creation, effective permissions or API compatibility. Describe the
  before/after behavior, upgrade steps and retained irreversible effects.
- For a server/SDK upgrade, verify protocol shapes and real authorization
  behavior for the supported version; keep compatibility logic in its adapter.
  Do not change shared providers to compensate for one plugin's wire format.
- Keep module docs, provider examples, fixtures and version references aligned.
  Test final-declaration removal and restart recovery from accepted checkpoints.

## Service contracts

The module README owns the service contract. Read its linked details before
changing implementation or examples. Check these boundaries in particular.

- [Ranger](pact-ranger/README.md) derives policy fields from the actual
  ServiceDef and owns the whole configured service. Verify deny, masking,
  filtering, schedules and override behavior with the compiler tests.
- [PostgreSQL](pact-postgresql/README.md) covers database-wide direct ACLs,
  PUBLIC, selected default categories and explicit ownership. Preserve exact
  selector exceptions, creator bindings, membership scope and final cleanup.
  See [the scenarios](pact-postgresql/docs/scenarios.md).
- [Artifact Keeper](pact-artifact-keeper/README.md) owns the full collection.
  Preserve native IDs, principal types, service-account compatibility and
  flat CIDR declarations. Test content access independently of permission CRUD.
- [Elasticsearch](pact-elasticsearch/README.md) owns adopted users' complete
  role assignments. Preserve profile fields, shared role definitions, generated
  role ownership and client-local CA trust with hostname verification.
- [Grafana](pact-grafana/README.md) owns direct permissions on selected
  objects. Verify organization, object UID, user ID and inherited access.

## Verification

- Follow the [diagnostic contract](docs/development/diagnostics.md) and
  [test matrix](docs/development/testing.md) including B01–B12 and applicable
  C01–C05. Update test references and module docs together.
- Verify complete catalogs and zero writes on incomplete reads. Exercise
  lost responses, partial writes, restart with changed source, final cleanup
  and independent peer outcomes. Check effective access separately from CRUD.
- Use JDK 21 with a real JDK `JAVA_HOME`. Run `mvn -B -pl <changed-modules> -am test`
  for focused changes and `mvn -B test` for shared changes.
- Run `python integration/scripts/check-test-contract.py` to catch missing
  test classes and stale references. Review assertion semantics separately.
- Live tests are opt-in (`-Dpact.integration=true`). Use only disposable services
  and separate Compose project names for server versions; never downgrade a test
  database or run destructive fixture cleanup against a shared/production system.
- Follow the [live test guide](docs/development/integration-tests.md) for
  fixture versions, isolation, credentials and cleanup. Use only a dedicated,
  empty integration CRD. Never substitute a user's Kubernetes cluster.
- Distinguish focused checks, the backend suite, filesystem E2E and Kubernetes
  tests. Ranger API tests do not establish target application enforcement.
  Preserve the Artifact Keeper 1.11.1 artifact-only download limitation.
- For documentation-only changes, verify paths, examples and consistency with
  source/tests; a full Maven/live run is unnecessary. For code changes, report
  exact commands, outcomes, skipped live scenarios and remaining limitations.

## Documentation

- Start at [the documentation index](docs/README.md). Keep shared guides in
  `docs/` and each plugin contract in its module README. Put supporting
  examples in that module's `docs/` directory and link them from the README.
- Use English and neutral examples. Verify all examples that change grants
  on disposable services. Run `python integration/scripts/check-docs.py`
  and the test inventory check when moving pages.

## Workspace and releases

- Treat readers of PACT logs as administrators of every configured backend.
  Users/principals, resource names and IDs, ACLs/policies, declarations, SQL,
  request/response details and operational errors may be logged for diagnosis;
  do not hide them merely because they describe backend state. Choose useful
  log levels and retain actionable error details.
- Passwords (including generated/new identity passwords), API tokens/keys and
  Authorization header values are the exceptions: mask them in messages,
  bodies, nested errors and snapshots. Sanitize diagnostic details rather than
  dropping whole responses; never attach a raw cause that reintroduces secrets.
  `DiagnosticSanitizer` masks known credential values and named secret fields;
  adapters must pass connection credentials and passwords from the current write.
- Preserve unrelated working-tree and staged changes. Stage/commit explicit
  owned paths; do not reset or include another change accidentally.
- Never log credentials, tokens, password values, or secret-bearing snapshots.
- Docker images are published by `.github/workflows/publish-image.yml` from a
  new `image-vN` Git tag, where N is the positive integer PACT release number.
  Starting with 8 (after historical image 1.0.7), keep the root Maven version,
  `pact.api.version`, image tag, Helm `appVersion` and default `image.tag` aligned.
  Run `python integration/scripts/check-release.py N` before tagging.
  Publish when requested, after the required checks pass. Never move an already
  published tag; verify the Actions result
  and registry manifest before reporting publication complete.
- Plugins retain their independent module versions; the Helm chart package
  version remains independent SemVer. Plugin JARs are not independently
  published. A new image contains plugins from its source revision; align Helm `appVersion` and
  default `image.tag` with the intended image when updating deployment defaults.
