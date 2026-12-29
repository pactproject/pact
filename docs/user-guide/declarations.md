# Write a DataAccess

A Kubernetes DataAccess names backend **instances** from the controller
configuration. Ask the operator which IDs and API group are installed.
The [sales readers example](../../README.md#example) uses the Helm group
and the instance ID `reporting`. It targets `reports.sales` in the
`warehouse` database. [PostgreSQL](../../pact-postgresql/README.md) interprets the
`permissions` map. Both roles must exist or be [declared separately](identities.md).

**A single table rule puts the entire database in scope**, including grants
to `PUBLIC`. Inventory existing grants first. The DataAccess namespace
does not restrict which database a user can name.

See the [field reference](../reference/data-access.md) for all shared keys.

## Compose rules

- Give each resource one backend ID and its target. Add entries to `access`
  for different sets of users. Each user contributes an individual access.
- A target list expands to individual targets. Multiple lists produce every
  combination. Two schemas and three tables can therefore select six paths.
- Permissions from different objects may overlap. Review the aggregate
  before removing a rule. The backend decides how exceptions and conflicts work.
- Check each backend's contract before using an empty list. PostgreSQL keeps
  an explicitly referenced database under management even with `access: []`.
  Other plugins may reject empty declarations or lose their last access.

## Review a change

[Compare the current and proposed policy](../operations/access-review.md)
for every affected backend ID. Deleting the Kubernetes object can finish
before cleanup.

For the same grant in a one-shot filesystem snapshot, see
[read.yaml](../../examples/quickstart/read.yaml).
