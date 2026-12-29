# Backend diagnostic contract

Log readers are trusted as administrators of every configured backend. Names,
IDs, principals, declarations, ACLs/policies, native permission details and SQL
may be logged. Passwords, API tokens/keys and Authorization values must be masked,
including new/generated passwords, JSON-escaped reflections and nested errors.
Do not attach a raw transport/SDK/parser exception that bypasses masking.

The engine logs the redacted top-level message of SPI `BackendException`
and `StoreException` as `reason`. Keep these messages safe for operators.
It logs only the exception type for unexpected runtime failures. Nested
causes and suppressed exceptions are never forwarded by the engine.
Only explicitly attributed backend diagnostics belong in source status.
For configuration parser failures, report the path and available line and
column numbers without reproducing the input or the parser exception.

## Required events and levels

| Boundary | Level | Required information |
| --- | --- | --- |
| Backend pass | INFO, ERROR on failure | `reconciliation`, configured `backend`, `phase=reconcile`, `result`, declaration count at start and elapsed `duration_ms` at completion. |
| Unit execution | DEBUG, ERROR on failure | Same reconciliation ID, backend, unit key, `phase=apply`, outcome and duration. |
| Scope conflict | ERROR | Affected backend ID and safe reason before execution. |
| Plan and scope | DEBUG, or a compact INFO summary | Native scope, previous/desired object counts, retained recovery scope and planned create/update/delete counts where known. |
| Native mutation | DEBUG | Action, principal/object and native scope/ID, start and result. Include privilege sets, safe role/policy definitions or permission SQL when useful. Identity actions report role/user and action only, never password-bearing SQL/bodies. |
| Failure | WARN/ERROR | Failed operation, safe native error details and confirmed completed operations where known. |

The engine checks every participating unit, including unchanged declarations.
A superseded pass stops at the next cancellation boundary. Completed peers
remain applied. The next pass reads current declarations and live state.
Plugin synchronizers/adapters provide native action detail. SQL adapter events
can identify database/role while their enclosing backend/core events identify
the configured backend instance. Direct standalone client calls do not have a
core reconciliation ID.

`completed` means that the invoked operation returned successfully. It is not a
claim of authorization enforcement or an atomic cross-service commit. Distinguish
planned actions, confirmed successful API calls, executed SQL and committed
database transactions. A lost response can hide a successful remote write; never
count it as a confirmed failure to mutate. Do not fabricate counts that a plugin
does not track, and do not make extra external reads solely to fill log fields.

Examples:

```text
reconciliation=<id> backend=search phase=reconcile result=started declarations=1
backend=search action=assign_roles result=started principal=alice roles=[readers]
reconciliation=<id> backend=search unit=user/alice phase=apply result=FAILED duration_ms=40 reason=Lost response
reconciliation=<id> backend=search phase=reconcile result=failed duration_ms=55
```

## Validation and tests

- Capture lifecycle logs and assert correlation, backend IDs, phases, outcomes
  and durations. Failed apply must not emit an apply-completed event.
- Reflect configured credentials and a password being set in synthetic server
  errors. Assert both that credentials are absent and useful user/resource/error
  details remain. Include nested causes and diagnostic configuration strings.
- Keep identity password values out of retained state/recovery declarations.
- Log level changes must not change external reads, mutation ordering or scope.
- Use DEBUG for complete object definitions; do not flood INFO with every
  catalog object. Routine no-op/idempotent behavior should remain distinguishable
  from a failed operation or lost response.

See [test inventory](testing.md) for concrete tests and the backend test contract.

## Blocked Kubernetes snapshot

`phase=unit_source result=blocked scope=all_backends dataAccess=<namespace/name>`
identifies an unrouteable declaration. Correct that resource and check the
next pass. No backend received this snapshot. The log omits spec and Secret
contents. Probe success describes the controller lifecycle only.
