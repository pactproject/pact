package io.github.pactproject.postgresql.model;

/** The exact database, foreign server and role pair PACT may reconcile. */
public record ForeignServerScope(String database, String foreignServer, String role) {
    public ForeignServerScope {
        if (database == null || database.isBlank() || foreignServer == null || foreignServer.isBlank()
                || role == null || role.isBlank()) {
            throw new IllegalArgumentException("PostgreSQL foreignServer scope names must not be blank");
        }
    }

    public static ForeignServerScope of(ForeignServerMapping mapping) {
        return new ForeignServerScope(mapping.database(), mapping.foreignServer(), mapping.role());
    }

}
