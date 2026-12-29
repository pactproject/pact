# PACT backend development guide

This guide describes how to design, implement, review, and operate a PACT
backend plugin. It is intended for PACT operators, maintainers, and coding
agents. A backend changes authorization in an external system: its ownership
boundary and failure behavior must be designed before implementation.

## PACT 14 plugin contract

Register `io.github.pactproject.api.BackendFactory` through ServiceLoader.
Its `create(id, config)` returns `io.github.pactproject.spi.Backend<PactState>`.
Rebuild all plugins when upgrading. The old factory method has a different
binary signature.

- Resolve `scopeId()` without writing. Use stable physical scope identifiers.
- In `reconcile`, validate the complete instance input and register typed units.
  Include every key from `previousUnits()` for cleanup, including final removal.
- Keep desired inputs on the unit for this pass. Read live permissions on every
  pass. Use the checkpoint to retain bindings and cleanup scope across crashes.
- Keep preview read-only. Report failures with safe diagnostics for the
  contributing origins. Successful peers remain applied on failure.
- Use [UnitEngine](pact-core/README.md) for the checkpoint lifecycle and
  [the migration guide](docs/run-14.ru.md) for deployment requirements.

## Common baseline and backend-specific decisions

The shared PACT baseline is that desired state is authoritative within the
explicitly configured backend scope. By default, an object in that scope which
is absent from desired state is removed, even if it was originally created
outside PACT. Preserving unmanaged objects is an opt-in behavior, not the
implicit default. The scope must be explicit and visible in configuration and documentation; the
default does not authorize changes outside it.

The following properties should be consistent across backends:

| Shared baseline | Backend-specific decisions |
| --- | --- |
| Authoritative reconciliation and deletion of stale in-scope objects by default; any preservation mode is explicit opt-in. | How the external scope is selected and whether it is a service, database set, repository set, namespace, or other boundary. |
| Validate the complete desired model before writes; reject unsupported input rather than silently ignore it. | Native resource hierarchy, permission names, inheritance, wildcards, default privileges, deny semantics, and aggregation. |
| Idempotent retries; explicit behavior after partial failure; no claim of atomicity where the service cannot provide it. | Which binding to checkpoint, how to retry and which operations are irreversible. |
| No secret or credential leakage through logs, errors, status, or durable snapshots; least-privilege backend credentials. | Principal types, ensure/create behavior, password support, group membership, and cleanup constraints. |
| Document configuration defaults, scope, destructive effects, external version support, and required service permissions. | API pagination, consistency, concurrency controls, quotas, name limits, and version-specific capabilities. |

For each backend, answer the design questions below before adding code. Record
the answers in that backend's README and tests; don't silently import another
backend's behavior.

1. **What is the configured scope?** Clarify whether reconciliation covers
   one database, service, account, repository, cluster, or the whole backend.
   Identify how an operator narrows it. State what an empty desired set and
   deletion of the final declaration do. Default reconciliation deletes all
   stale objects in this scope.
2. **Is there a preserve-unmanaged opt-in?** State how it identifies managed
   objects and what happens on name collisions.
3. **What does a principal mean?** Decide whether principals must pre-exist,
   can be ensured, or are created as a side effect. Specify whether PACT
   manages credentials and whether that action is reversible. Keep credentials
   used by PACT to connect to the service separate from target principals'
   credentials.
4. **What is the permission model?** Specify hierarchy, inheritance, wildcard
   expansion, deny behavior, default privileges, and interactions with access
   granted outside PACT. Reject unsupported or ambiguous inputs explicitly.
5. **What can fail partway through?** List remote operations and their ordering.
   Decide what is atomic, what needs a checkpoint, and what must be retried as
   an irreversible side effect.
6. **How does the service behave under concurrent writers?** Identify races,
   conditional update support, pagination, eventual consistency, rate limits,
   and server-side limits. Document any single-writer requirement.
7. **What authorization does PACT itself need?** Request the least privilege
   that supports reads, writes, and cleanup. Document it alongside
   configuration.

Ownership markers (for example labels or grantor identities) are useful for
opt-in preservation and for reliable diffs, but the default still treats the
configured scope as the source of truth. Explain destructive consequences
prominently and test both default full-scope behavior and any
preserve-unmanaged opt-in.

## External deletion, recreation and reference lifetime

Objects and principals can be renamed, moved, deleted or recreated between
reconciliations and between preparation and apply. Reusing a name does not
establish the same identity. Document selectors that follow names versus those
bound to native IDs, retaining target type, parent scope, version/signature and
backend instance. Re-resolve current desired references on each application and
compare canonical native identities where the service exposes them. An ID-looking
name must not adopt another object's grants. Services whose identity is a native
name need an explicit contract rather than an invented durable ID.

Distinguish the following cases:

- Missing required or ambiguous desired references fail before permission and
  identity writes. PostgreSQL vNext object selectors can match zero objects in
  a confirmed database, including selectors with exact names. Missing required
  databases or roles still fail. Create external targets or principals only
  where the backend explicitly supports it and the declaration authorizes it.
- Actual permissions may outlive their target or principal. When native IDs and
  ownership/scope metadata allow precise in-scope revocation, retain every
  physical permission ID, including duplicates, and reconcile without a missing
  display-name lookup. Never transfer grants merely because a name is reused.
  Native cascade removal is already converged. If safe scope/type cannot be
  established, return a checked, actionable error rather than guess.
- Missing previous targets must not block cleanup in authorized scope when
  the native API supports it. Backends can retain recoverable old/attempted
  scopes when their documented write boundary permits it. PostgreSQL vNext
  never writes to a database released by the current source.
- Failed, filtered, incomplete or malformed catalogs do not prove deletion.
  Require complete authoritative reads and service-account privileges; errors
  stop writes. Distinguish exact not-found responses from authorization and
  transport errors.

Recheck references before writes. Protect replacement targets from cleanup
through stale names. A retry resolves the latest source and uses persisted
bindings to identify outstanding cleanup.

Every pass checks live state. Kubernetes can schedule additional passes via
`reconciliation-interval-millis` and reads current declarations and Secrets.
Log backend ID, native object/permission IDs, target
type and phase so aggregated-state failures are distinguishable from the event
that exposed them. The required lifecycle matrix is B12 in [TESTING.md](TESTING.md).

## Recommended module structure

Follow the repository's Java/Maven plugin conventions and use only the layers
needed by the backend:

```text
pact-example/
  src/main/java/io/github/pactproject/example/
    ExampleBackend.java
    ExampleBackendFactory.java
    ExampleConfig.java
    api/       # narrow client interface and client exceptions
    client/    # HTTP/JDBC/protocol implementation
    compile/   # pure validation and PactState -> desired model conversion
    model/     # immutable backend-domain values
    sync/      # diff, ownership selection, and synchronization
  src/main/resources/META-INF/services/
    io.github.pactproject.api.BackendFactory
  src/test/java/...
  README.md
```

Use `compile`, `model`, `api`, `client`, and `sync` consistently where they
help clarify responsibility. Do not add empty wrappers or mirror this tree
mechanically. The backend class should coordinate the layers, not also contain
HTTP parsing, SQL construction, permission validation, and a bespoke diff.

Keep the compiler deterministic and side-effect free. It should validate the
backend id, target shape, supported attributes and privilege names before
remote mutations begin. Represent validated desired state with immutable
domain types rather than passing raw YAML/Jackson maps throughout the plugin.

Keep the client focused on service protocol operations and translate protocol
failures into a backend-specific checked exception. Keep reconciliation logic
in a synchronizer that works against explicit actual and desired state. Keep
configuration parsing in a small config type that validates required values
at plugin creation.

## Reconciliation and recovery

Register units in dependency order. Keep read-only preview independent of
execution. Before the first external mutation, call `context.begin(binding)`
with enough information to verify scope on a later pass. A lost response can
leave either the old or the new external state. Re-read it on retry and apply
the latest declaration. Keep passwords out of persisted bindings.

Return secret-free operator text from preview. Include warnings and limits
alongside known changes. Return an empty string when there is nothing to report.
Throw `BackendException` if observation fails. The application displays the text
without parsing it.

Return `Optional.of(checkpoint)` from apply. Return `Optional.empty()` only after
confirming cleanup or establishing that the target has left managed scope.
A failed read cannot establish absence. See [the engine contract](pact-core/README.md).
## Plugin wiring

For a new backend:

1. Add its Maven module to the root aggregator and configure its dependency on
   `pact-api`.
2. Implement `BackendFactory.type()` and `create(id, config)`. Validate
   required configuration there; do not create connections until needed unless
   startup validation requires it.
3. Register the factory in
   `src/main/resources/META-INF/services/io.github.pactproject.api.BackendFactory`
   with its fully qualified class name.
4. Keep configuration keys and example YAML in the module README.
5. Keep the backend id (the instance selected by state) distinct from the
   plugin type (the implementation selected by configuration). Support
   multiple instances of the same type without hard-coded backend ids.

Use the existing Ranger or PostgreSQL factory and ServiceLoader registration
as working examples.

## Testing requirements

Follow [DIAGNOSTICS.md](DIAGNOSTICS.md) for the common logging contract. Require
partial-write and lost-response tests, including restart with changed source.
Catalog tests must establish complete results for every collection endpoint or
native catalog, plus zero writes after a failed/incomplete read. A successful
two-page example alone does not establish that contract.

The canonical checklist, concrete test references, complete suite inventory and
known coverage gaps are in [TESTING.md](TESTING.md). Meet B01–B12 and applicable
C01–C05 for a new backend; when updating an existing one, add missing scenarios
for the affected behavior and update its evidence/gap entries. Keep the module
README, implementation and assertions in the same change. Validate references
with `python integration/scripts/check-test-contract.py`.

Tests should prove behavior and ownership, not just that the compiler returns
an object:

- **Compiler/model tests:** valid inputs, every supported privilege, unknown
  fields and privileges, malformed targets, hierarchy and wildcard behavior,
  deterministic aggregation, and backend-id mismatch.
- **Diff/synchronizer tests:** create, update, delete, no-op, empty desired
  state, full-scope deletion by default, opt-in preservation of unmanaged
  objects, duplicate actual objects/name collisions, normalization, and stable
  ordering where order matters.
- **Unit and engine tests:** read-only preview, failure before and after begin,
  independent peer success, restart from a checkpoint, reuse of a name by a
  different physical target, final removal and irreversible side effects.
- **Client tests:** request/response mapping, pagination, authentication,
  timeouts, API errors, malformed responses, safe SQL/URL/identifier handling,
  and confirmation that sensitive values are not logged.
- **Plugin tests:** config validation, factory creation, and successful
  ServiceLoader discovery.
- **Live integration tests:** opt-in tests against a disposable isolated
  service. Prove actual permission outcomes and ownership preservation, not
  just API response shapes. Never run destructive tests against shared
  production-like principals or resources.

Use fakes for deterministic unit tests, but do not rely on a fake to establish
that the real service's transaction, privilege inheritance, API defaults, or
deletion semantics behave as expected. Keep live tests isolated and opt-in;
follow the repository's `INTEGRATION_TESTS.md` guidance.

## Coding-agent instructions

An AI coding agent can help implement a backend, but it must not decide
authorization semantics by guessing from API names or examples. Give it:

- the written ownership and permission contract;
- the exact scope and empty-state/deletion behavior;
- allowed service versions, APIs, and privileges;
- required transaction and irreversible-side-effect behavior;
- security and least-privilege requirements;
- the expected tests and any external integration environment.

Ask the agent to inspect existing modules first, state which backend pattern
it will follow, then implement a minimal end-to-end vertical slice. Require it
to identify assumptions, external API uncertainties, all destructive
operations, and any behavior it cannot test. Do not ask it to invent policy
semantics or expand scope silently.

Treat agent output as a proposed patch, not an approval. A human maintainer
must review the contract and diff before merging and must own the production
integration test.

## Human review checklist

The maintainer responsible for the backend should verify:

- default desired state mutates exactly the documented configured scope, and
  removing declarations deletes stale state there as specified;
- destructive default and any preserve-unmanaged opt-in are prominent in the
  module README, config validation, and tests; nothing outside the configured
  scope can be changed;
- unknown and malformed input fails before mutation;
- permission inheritance, wildcards, default grants, and principal existence
  match the real service semantics;
- partial failure, checkpoint recovery, retry and concurrent-writer behavior are
  accurate and tested;
- passwords, API tokens/keys and Authorization values are masked in logs,
  exceptions, status and snapshots; non-secret SQL, HTTP details, principals,
  resources and ACLs remain available for diagnosis (log readers are trusted as
  administrators of all configured backends);
- config and service-account permissions are least-privilege and documented;
- tests prove full-scope deletion by default and unmanaged-state preservation
  only when the opt-in is enabled, and run against the real service in an
  isolated environment where semantics cannot be established by unit tests
  alone;
- all code paths, including cleanup and restart recovery, are covered and the
  final diff contains no unrelated changes.

For authorization-changing code, AI review, unit tests, and a successful build
are useful evidence, but they do not replace an accountable human review of
ownership, destructive behavior, and real-service semantics.
