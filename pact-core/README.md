# Reconciliation engine

[Documentation](../docs/README.md)

`UnitEngine` runs all PACT 14 backends. `UnitSession` is a test-only
fixture for driving one backend through preview and successive passes.
The caller supplies one installation ID, a shared UnitStore, a stable backend
instance and the complete current list of declarations for that backend.
Include instances with previous checkpoints even after their last declaration
disappears. Use one writer per physical scope. The caller owns client lifecycle,
cross-instance scope checks, source freshness and scheduling.

The provider calls `UnitEngine.reconcile(snapshot, check)` once per pass.
The snapshot groups declarations by instance ID, and identifies blocked instances. Missing input plus persisted checkpoints
requests cleanup. A blocked instance still participates in conflict checks
and never authorizes cleanup. Preview shares the same scope checks.

The report contains failed instance IDs for retry and safe diagnostics for
declared origins. Use `BackendException.invalid(origin, message)` or supply
the exact set of affected origins. Only use text safe for every recipient.
Ordinary exceptions stay out of source status. The engine filters unknown
origins and never interprets them as Kubernetes object names.

In `Backend.reconcile`, register one `Unit<S>` per target. The unit holds its
own input for this pass. Only the versioned checkpoint of type `S` survives.
Every pass checks actual state for all participating units, including those
with unchanged declarations. Services can share catalog reads within a pass.

```java
for (var database : targets) {
    reconciliation.unit("database/" + database.name(), new DatabaseUnit(client, database));
}
```

Rebuild all plugins against the new SPI. The checkpoint format is unchanged.

Registration is read-only. Account for each key from `previousUnits()`
exactly once, including removed targets. Core decodes the complete set of
checkpoints before execution. Each unit validates its input locally in
`apply(context)`. A checked unit failure leaves independent peers
eligible. A source verification failure stops that backend pass.

A detected failure of the shared State Store stops the entire pass. The
report marks the affected backend and every remaining participant for retry,
including instances awaiting cleanup. Completed units keep their changes.
The next pass reloads checkpoints and reconciles the latest source. Equal
checkpoints require no extra write or store health check.

Read `context.previous()`, resolve references, then call `context.begin(state)`
once before any mutation, including a no-op adoption. Include all previously
accepted bindings requiring cleanup. This checkpoint grants cleanup authority
even if execution stops before the first external write. Recheck mutable
native references in the backend. Core checks snapshot freshness before
each unit and around checkpoint creation in begin. Once begin returns,
finish the unit and verify its result. Superseding a pass preserves the
checkpoints of completed units.
Return `Optional.of(state)` with the reduced state after verifying the external outcome,
or `Optional.empty()` after verified cleanup. Equal state skips the database update.
Preview receives the previous state, returns plugin text and cannot begin an operation.

State values must be secret-free Jackson-compatible values
with a stable version. Changing backend type or state schema requires explicit
migration. Never reuse an installation or backend ID for another target.

## Choosing the checkpoint

Use [SimpleUnit](../pact-spi/src/main/java/io/github/pactproject/spi/SimpleUnit.java)
when the stable key, current declarations and live service suffice to recover
from *any* interrupted write. A plugin implements `removing()`,
`preview()` and `synchronize(context)`. Return from
apply only after verification. A stable `removing() == true` requires prior
accepted participation and releases the checkpoint after cleanup. Throw
`BackendException` on uncertainty. The engine tracks participation with an
empty JSON object, using the same revision checks.
The backend still has to account for every previous key on an empty input.

Use `Unit<S>` when the same name can identify a replacement target or a
retry needs previous assignments, ownership information or Secret versions.
Do not switch an existing key between formats without an explicit migration.
