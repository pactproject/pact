package io.github.pactproject.postgresql.api;

public final class PostgreSqlDatabaseDependencyException extends PostgreSqlClientException {
    private final String database;

    public PostgreSqlDatabaseDependencyException(String database, String message, Throwable cause) {
        super(message, cause);
        this.database = database;
    }

    public String database() {
        return database;
    }
}
