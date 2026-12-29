# Diagnose and recover a reconciliation

First identify the installation, backend ID, declaration generation and
affected physical service. Restrict logs to administrators of all configured
backends. They can contain principal names, grants, SQL and resource paths.

## Find the failing layer

| Symptom | Check | Action |
| --- | --- | --- |
| Startup fails | Configuration substitution, store credentials, schema and runtime grants | Verify [installation](installation.md) with the same deployment identity. |
| Controller ready but permissions stale | Logs, `status.errors`, service catalog and effective access | Readiness confirms controller health. Test the operation as the affected user. |
| All instances blocked | `phase=unit_source result=blocked scope=all_backends` | Resolve invalid input or unknown IDs. A failed LIST cannot authorize deletion. |
| One instance blocked | Duplicate identity ownership or failed Secret lookup | Check backend/principal ownership, named RBAC and namespace annotations. |
| Several instances of one type stop | Physical identity lookup or binding conflict | Restore access to each endpoint and verify IDs before retry. |
| Permission remains after deletion | Checkpoint, retry errors, other declarations and inherited access | Keep the backend configured. Verify direct grants and effective access separately. |
| Drift persists without edits | Periodic reconciliation interval | Enable a positive interval for Kubernetes or run another complete filesystem snapshot. |

For the default Helm API group, inspect one resource with
`kubectl get dataaccesses.pactproject.github.io sales-readers -n analytics -o yaml`.
Read errors with their observed generation. The absence of a status error
does not certify success. After deletion there may be no object to annotate.
Use [controller logs and probes](../../pact-kubernetes/README.md#controller-health)
and [diagnostic events](../development/diagnostics.md).

## Retry safely

A checkpoint can authorize cleanup even if PACT stopped before the first
external write. A timeout may follow a successful commit. Inspect current
source and the live service. Correct the cause and let the next pass reconcile
current declarations. Avoid replaying an old preview or deleting a checkpoint
to silence an error. Successful sibling changes and passwords can remain.

When retiring an instance, remove declarations first, wait for verified
cleanup and only then retire the connection. The permanent backend binding
survives cleanup. Never reuse its ID for a different service.

## Lost or incompatible store

Stop all writers before restoring. Preserve the current database for
investigation. Restore a consistent backup including the sequence and
bindings. Compare its targets with live catalogs and the history of source
changes since the backup. A fresh store cannot discover all removed targets.
Legacy status snapshots cannot reconstruct them either. Check for cloned
services with identical physical IDs. Reconcile missing history manually
from trusted records before starting a single writer.

Use [preview](../user-guide/preview.md) on the complete intended state.
Resolve unexpected revocations first. Verify access at the service after
restart. The store holds recovery metadata, not a reversible ACL history.
