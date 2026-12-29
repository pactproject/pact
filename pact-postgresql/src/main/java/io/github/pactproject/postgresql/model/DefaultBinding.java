package io.github.pactproject.postgresql.model;

/** Physical identity of one schema-local default ACL category inside a bound database. */
public record DefaultBinding(DefaultPrivilegeScope scope, long schemaOid, long creatorOid) {
    public DefaultBinding {
        if (scope == null || schemaOid <= 0 || creatorOid <= 0) {
            throw new IllegalArgumentException("Invalid PostgreSQL default privilege binding");
        }
    }
}
