# DataAccess reference

DataAccess is namespaced. The [Helm CRD](../../charts/pact/README.md#install)
preserves unknown fields under `spec` and `status`. Kubernetes admission alone
cannot validate a plugin's resource model. Use [preview](../user-guide/preview.md)
to check a proposed aggregate.

## Manifest

| Field | Shape | Meaning |
| --- | --- | --- |
| `apiVersion` | string | Installed group and version. The default chart uses `pactproject.github.io/v1`. |
| `kind` | string | `DataAccess` |
| `metadata.name`, `metadata.namespace` | strings | Identify the source object. Supply both in preview overlays. |
| `spec.resources` | required array | Complete list of resource rules for this object. Use `[]` for an identity-only declaration. |
| `spec.identities` | optional array | Explicit account requests on supported backends |

## Resource entry

Each object in `resources` has exactly one configured backend ID as a key
alongside `access`. For example, `reporting` in the
[sales declaration](../user-guide/declarations.md) selects the backend.
The value under that key is a service-specific target. A nonempty scalar
list in a target field expands into individual targets. Lists on multiple
fields expand in all combinations.

`access` is a required array of objects. In the generic path `users`
supplies the principals. The remaining fields become typed attributes
interpreted by the backend. Arrays in attributes are sets. Check the
[service contract](../README.md#find-a-service) for accepted shapes.
The special `registry` mapping has additional
[Artifact Keeper aliases](../../pact-kubernetes/README.md#backend-specific-inputs).

## Identity entry

| Field | Shape | Meaning |
| --- | --- | --- |
| `name` | nonempty string | Principal name |
| `backend` | string | One instance ID. Use exactly one of `backend` or `backends`. |
| `backends` | nonempty array of strings | Expand the same request to several instances |
| `ensure` | boolean, default true | Create a missing account if supported. False requires an existing account. |
| `passwordSecretRef` | optional object | Required `name` and `key`, optional `namespace` defaulting to the declaration namespace |
| `roleMemberships` | optional array | [PostgreSQL direct memberships](../../pact-postgresql/README.md#role-memberships). Omission preserves them. An empty array requests cleanup within scope. |

Ownership of each backend/principal identity must be unique across objects.
See [identity examples](../user-guide/identities.md) before provisioning users.

## Controller output

The controller writes `status.errors` when it can associate failures with
an object. Entries have a `message`, `observedGeneration` and an optional
`backend` ID. Compare the generation with `metadata.generation`. A missing
error list does not prove convergence. Infrastructure and final-cleanup
failures may appear only in [operator diagnostics](../operations/recovery.md).

[Compiler](../../pact-kubernetes/src/main/java/io/github/pactproject/kubernetes/compile/DataAccessCompiler.java) ·
[Controller](../../pact-kubernetes/src/main/java/io/github/pactproject/kubernetes/controller/DataAccessController.java)
