# Filesystem provider

[Documentation](../docs/README.md)

Run one complete snapshot and exit. Use this provider for local examples,
integration tests and one-shot runs. The application still requires the
[checkpoint store](../pact-store/README.md) across invocations.

```yaml
stateProvider:
  type: filesystem
  config:
    path: /etc/pact/desired.yaml
```

Each entry represents one principal and one concrete target. Put the backend
instance ID under `resource.backendId`. The plugin interprets `target` and
`attributes`. Kubernetes target lists and `spec.identities` are unavailable.

**Use a disposable target.** The following grant puts all direct ACLs of
the database in scope, including undeclared grants to `PUBLIC`.

```yaml
accesses:
  - principal: analyst
    resource:
      backendId: reporting
      target: {database: warehouse, schema: reports, table: sales}
    attributes:
      permissions:
        database: [CONNECT]
        schema: [USAGE]
        table: [SELECT]
```

Publish complete files atomically. Keep the file stable during a run.
`accesses: []` can trigger cleanup for every previously managed instance in
the installation. A partial export can have the same effect for omitted
entries. Never substitute an empty file for a failed read.

Try the [quickstart](../examples/quickstart/README.md) for a complete
configuration and the difference between preview and apply.
