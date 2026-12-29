# Upgrade to PACT 14

Read the [release changes](../../CHANGELOG.md) for every version crossed.
The PACT 14 runtime uses PostgreSQL checkpoints. Rebuild plugins against
the matching API. There is no automatic conversion from status snapshots
or the earlier two-payload pilot schema.

## Before switching writers

1. Inventory backend IDs, physical services, API group, CRD, declarations,
   Secret references and current permissions. Save independent service
   backups and the checkpoint database if one exists. Keep secret values
   out of review artifacts.
2. Resolve failed or pending changes under the old version. If migrating
   from PACT 12, compare current specs with the last successful declarations.
   Version 14 reads active specs. A fresh store cannot clean up targets
   visible only in historical status.
3. Prepare the [new store and runtime](installation.md). Keep backend IDs,
   CRD coordinates and the installation identity stable. Render the
   [Helm chart](../../charts/pact/README.md) and provision its store Secret.
4. Check each service below. Preview the full intended source using the
   new image without starting the new writer. Review unexpected removals
   with service owners. Rehearse on isolated copies first.

## Check service-specific changes

- [PostgreSQL](../../pact-postgresql/README.md) cleans up the last reference
  to an adopted database. Inventory `PUBLIC`, memberships, owners and native
  defaults. Use the [ACL tool](../../tools/postgresql/README.md) to compare
  existing grants. Review future wildcard and default grants separately.
  Manage foreign servers and user mappings outside PACT.
- [Elasticsearch](../../pact-elasticsearch/README.md#upgrade-from-pact-12)
  owns all adopted assignments. Declare shared roles, remove
  `reconciliation-mode` and allow the cluster identity check.
- [Ranger](../../pact-ranger/README.md#upgrading-to-full-service-reconciliation)
  owns every policy in the service. Remove `managed-only` and inventory
  policies previously outside management.
- [Artifact Keeper](../../pact-artifact-keeper/README.md#api-compatibility-and-configuration)
  requires the current API. Check the whole permission collection.
- [Grafana](../../pact-grafana/README.md) requires existing organization
  users. Check selected object ACLs and inherited access.

## Cut over

Stop the old controller and prevent overlapping writers. Freeze declaration
edits while changing the CRD or replacing resources. Ensure the entire
replacement set exists before starting PACT 14. Preview again, then start
one writer. Check logs, `status.errors` and real access. Update monitoring
that depends on old status fields. Remove obsolete `reconciliation-backends`
selection and review the periodic interval.

If the result is unsafe, stop the writer. Compare live state with the saved
inventory before choosing a recovery policy. Switching the image back cannot
undo committed grants, ownership changes or passwords. See [recovery](recovery.md).
