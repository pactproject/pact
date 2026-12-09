package io.github.pactproject.postgresql.model;

/** Database declaration scope for direct USAGE on a supported foreign-data wrapper. */
public record ForeignDataWrapperScope(String database, String foreignDataWrapper, String role) {
    public ForeignDataWrapperScope {
        if (database == null || database.isBlank()
                || foreignDataWrapper == null || foreignDataWrapper.isBlank()
                || role == null || role.isBlank()) {
            throw new IllegalArgumentException("PostgreSQL foreignDataWrapper scope names must not be blank");
        }
    }
}
