# How PACT reconciles access

Consider two teams that both grant Alice read access to a table. Removing
one declaration keeps the grant. Removing both lets PACT revoke it. Alice
might still have access through a group, an inherited role or ownership.
Test effective access with the identity that will use it.

## From a declaration to a service

1. A **state provider** reads a complete snapshot. Kubernetes watches namespaced
   DataAccess objects across the cluster. The filesystem provider runs once.
2. A **backend ID** selects a configured instance. A **type** selects the
   plugin implementation. Two IDs can use the same type for different systems.
3. An **access** associates one principal with a resource and attributes.
   A principal may be a user, group or service account where supported.
   The target identifies a resource using the service's own hierarchy.
4. The plugin evaluates all declarations for its instance together. It
   resolves names, combines grants using its own rules and compares the
   result with live state. Declaration order gives no precedence.
5. The plugin applies and verifies changes in its managed scope. A
   **checkpoint** records participation and any bindings needed for retry.
   The next pass reads current declarations and live state again.

An optional **identity** asks a supported backend to ensure an account or
set credentials. The account PACT connects as has a different purpose.
[Identity and Secret examples](../user-guide/identities.md)

## Why scope matters

A backend is authoritative for the permissions it owns. A manual grant
inside that boundary can disappear on the next pass. The boundary might
be a single dashboard, an entire database or every policy in a service.
Read the [scope table](../../README.md#supported-backends) before adoption.

A never-used instance receives no cleanup request just because it is
configured. After adoption, removing the final declaration triggers
backend-specific cleanup. Keep the configuration and store available until
the service confirms cleanup. Losing input to a read failure cannot authorize
an empty policy.

## Failure and drift

One declaration can involve several independent systems. A failure in one
can leave successful changes in others, including account creation and
password rotation. There is no cross-service rollback. When moving a grant,
order the changes explicitly if an overlap or interruption is unacceptable.

[Preview](../user-guide/preview.md) shows what the plugin expects now.
The plan can change before application. A later pass repairs drift even with
unchanged declarations. Enable periodic reconciliation for Kubernetes if
out-of-band changes must be detected without a new declaration event.
See [recovery](../operations/recovery.md) for what survives a restart.
