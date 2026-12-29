# Develop a backend

Start with the permissions the service should own. Document how it handles
the first declaration, final removal and a lost response. Then choose a
delivery model.

- [Build an external plugin](#build-an-external-plugin) in your own repository.
- [Include a plugin in the PACT image](#include-a-backend-in-the-pact-distribution)
  when contributing to the bundled distribution.
- [Review a change](#human-review-checklist) against a disposable service.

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
- Use [UnitEngine](../../pact-core/README.md) for the checkpoint lifecycle and
  [installation](../operations/installation.md) for deployment requirements.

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
  identity writes. PostgreSQL object selectors can match zero objects in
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
  scopes when their documented write boundary permits it. PostgreSQL cleans up the last reference in the confirmed database before
  releasing its checkpoint. A missing or replaced database blocks cleanup.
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
that exposed them. The required lifecycle matrix is B12 in [test inventory](testing.md).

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
A failed read cannot establish absence. See [the engine contract](../../pact-core/README.md).

## Build an external plugin

You can keep your backend in a separate Maven project. PACT loads ordinary
JARs through [PluginLoader](../../pact-app/src/main/java/io/github/pactproject/app/plugin/PluginLoader.java).
The following steps target PACT 14, JDK 21 and Maven. Use the same release
for development and deployment. Rebuild and test when upgrading.

### Compile against the release

From a checkout of the `image-v14` tag, install the parent POM, SPI and API
into your local Maven repository. Run this step in CI too if the build uses
a fresh repository.

```sh
mvn -B -pl pact-api -am install
```

In your plugin project, target Java 21 and enable preview for compilation
and tests. Add this dependency to your POM. It brings in `pact-spi`
transitively. The released image supplies both libraries at runtime.

```xml
<dependency>
  <groupId>io.github.pactproject</groupId>
  <artifactId>pact-api</artifactId>
  <version>14</version>
  <scope>provided</scope>
</dependency>
```

### Register a factory

1. Implement [BackendFactory](../../pact-api/src/main/java/io/github/pactproject/api/BackendFactory.java).
   Give `type()` a unique value such as `compute`. Validate configuration in
   `create(id, config)`. Each call creates an independent instance.
2. Implement [Backend](../../pact-spi/src/main/java/io/github/pactproject/spi/Backend.java)
   for [PactState](../../pact-api/src/main/java/io/github/pactproject/api/PactState.java).
   Start with [SimpleUnit](../../pact-spi/src/main/java/io/github/pactproject/spi/SimpleUnit.java)
   if a fresh read and a stable key suffice to recover from any interrupted
   write. Otherwise choose a [typed checkpoint](../../pact-core/README.md#choosing-the-checkpoint).
3. Create `src/main/resources/META-INF/services/io.github.pactproject.api.BackendFactory`.
   Put the fully qualified class name, for example `org.example.compute.ComputeFactory`,
   on its own line. Check that the descriptor is in the packaged JAR.
4. Document the deletion boundary, configuration keys and a working example
   for each provider you support. Test two different instance IDs of the same
   type. Declarations reference the configured ID, such as `compute-east`.

### Load the JAR in the released image

Build your project with `mvn -B package`. For a plugin with no additional
runtime dependencies, a Dockerfile in the plugin project can be this small.
Replace the example JAR name with your build output.

```dockerfile
FROM ghcr.io/pactproject/pact:14
COPY --chown=10001:10001 target/compute-1.0.jar /opt/pact/plugins/
```

The loader scans only top-level JARs. All plugins share a class loader
whose parent provides the application libraries. Supply extra runtime
dependencies alongside your JAR and check for conflicting versions.
Mounting a whole directory over `/opt/pact/plugins` hides the bundled
providers and backends.

Prepare a [checkpoint database](../../pact-store/README.md#install) and an
[application configuration](../operations/installation.md#configuration-and-execution).
Use the [filesystem provider](../../pact-filesystem/README.md). Configure a
backend with type `compute`, ID `compute-east` and a declaration for that ID. Put the
files in `lab/`, use an absolute snapshot path under `/etc/pact/` and
make them readable by UID 10001. Use disposable services reachable from
the container. Forward any additional credentials required by your plugin.

```sh
docker build -t compute-pact:local .
docker run --rm -v "$PWD/lab:/etc/pact:ro" -e PACT_STORE_PASSWORD \
  compute-pact:local pact-preview /etc/pact/config.yaml /opt/pact/plugins compute-east
```

Check that preview reports the expected changes without writes. On the
disposable target, apply the same input twice, restart with the same store
and remove the final declaration. Verify real access and cleanup at the service.

## Include a backend in the PACT distribution

Follow the same factory and registration steps. Add the module to the root
[POM](../../pom.xml). In the [Dockerfile](../../Dockerfile), include the module in the
runtime dependency loop **and** copy its plugin JAR into `/dist/plugins`.
Add a test configuration to [CheckUnitFactories.java](../../integration/scripts/CheckUnitFactories.java).
The script checks only the types listed there. From the repository root,
with JDK 21 and the build stage's distribution at `/dist`, run

```sh
java --enable-preview --source 21 -cp '/dist/lib/*' integration/scripts/CheckUnitFactories.java /dist/plugins
```

This checks discovery and unused instances without connecting to a target.
For local checks of module boundaries, run
`python integration/scripts/check-module-isolation.py` with JDK 21.
The [PostgreSQL ACL module](../../pact-postgresql-policy/README.md) is an example of an
independently testable policy implementation. Run
`mvn -pl pact-postgresql-policy test` and include its JAR on the runtime
classpath when assembling the PostgreSQL backend manually.

## Testing requirements

Use the [test contract](testing.md#required-backend-scenarios) for B01–B12
and applicable C01–C05. Update the module README, tests and coverage map
together. Run `python integration/scripts/check-test-contract.py`.

Use [disposable live services](integration-tests.md) to verify inheritance,
ownership and effective access. Permission CRUD alone cannot establish
enforcement.

## Human review checklist

Compare the documented scope with actual writes, including the first
adoption, last removal and retry after a lost response. Check preservation
modes only where supported. Verify service credentials have the minimum
required privileges and that [diagnostics](diagnostics.md) mask secrets.
Record any behavior that still needs a real-service test.
