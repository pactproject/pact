# Follow one declaration through PACT

Use the [sales reader example](../user-guide/declarations.md) to trace a
request for `reporting`. These are runtime responsibilities. See each
module's POM for its compile-time dependencies.

| Step | Where to look | Result |
| --- | --- | --- |
| Load the configured instance | [Application](../../pact-app/src/main/java/io/github/pactproject/app) | ServiceLoader resolves a plugin type. Its factory creates an instance with an arbitrary ID. |
| Read input | [Kubernetes](../../pact-kubernetes/README.md) or [filesystem](../../pact-filesystem/README.md) | A complete current snapshot, including source ownership and blocked instances |
| Represent access | [PactState](../../pact-api/src/main/java/io/github/pactproject/api/PactState.java) | Individual accesses, identities and explicit resource scopes |
| Check participation | [UnitEngine](../../pact-core/README.md) | A binding check for active instances and retained cleanup scopes |
| Register work | [Backend](../../pact-spi/src/main/java/io/github/pactproject/spi/Backend.java) | One or more typed units with inputs for this pass |
| Read and reconcile | [PostgreSQL example](../../pact-postgresql/docs/execution.md) | The plugin resolves references, compares live state and verifies writes |
| Retain recovery state | [UnitStore](../../pact-core-api/src/main/java/io/github/pactproject/core/api/UnitStore.java) and [PostgreSQL implementation](../../pact-store/README.md) | A versioned checkpoint per unit and a persistent physical binding |

## Which module should change?

- A different interpretation of a table wildcard belongs in PostgreSQL.
  Keep native SQL, HTTP clients and service ownership rules in the plugin.
- Expansion of a list of Kubernetes targets belongs in the provider.
  The same backend can accept concrete accesses from a file.
- A change to when work can begin or when a checkpoint is released belongs
  in the engine. Plugin authors use the [SPI](../../pact-spi/src/main/java/io/github/pactproject/spi).
  Storage adapters implement the separate core API.
- Instance selection, configuration and packaging belong in the application
  and distribution. The engine does not dispatch on service names.

## Failure boundaries

The [engine contract](../../pact-core/README.md) defines when a unit accepts
cleanup responsibility and how retries work. The provider maps opaque
origins back to declarations. For an incident, follow the
[recovery guide](../operations/recovery.md).

[Build a backend](backend-development.md) · [Test contracts](testing.md) · [Diagnostic events](diagnostics.md)
