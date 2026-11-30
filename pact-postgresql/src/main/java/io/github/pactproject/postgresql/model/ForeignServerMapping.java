package io.github.pactproject.postgresql.model;

/** A user mapping declared for one role and foreign server in one database. */
public record ForeignServerMapping(String database, String foreignServer, String role, String remoteUser) {
    public ForeignServerMapping {
        require(database, "database");
        require(foreignServer, "foreignServer");
        require(role, "principal");
        require(remoteUser, "userMapping.remoteUser");
    }

    private static void require(String value, String label) {
        if (value == null || value.isBlank() || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("PostgreSQL " + label + " must be a non-blank string");
        }
    }
}
