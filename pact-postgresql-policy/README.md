# PostgreSQL direct ACL policy

[Documentation](../docs/README.md)

This Java 21 library has no runtime dependencies. The
[PostgreSQL plugin](../pact-postgresql/README.md) supplies resolved grants,
physical ACL entries and projected owner changes for one participating database.
Only the plugin determines which databases participate. An empty set of desired
grants revokes managed grants within that database.

`AclPolicy` compares direct grants across grantors, including `PUBLIC`. It
preserves owner entries, counts the table owner for requested column privileges
and removes grant options from non-owner grants. Revocation keeps each physical
grantor and visits columns before tables. Cascade checks group each table
with its columns and exclude unrelated objects. Effective access through role membership
is outside this comparison.

Projection returns an incomplete result without partial changes when ownership
or a native cascade makes the outcome uncertain. The plugin handles these cases
by reading the ACL again during reconciliation. Verification compares a fresh
catalog with the desired grants. No connection or mutable state is retained.
