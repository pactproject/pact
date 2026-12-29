package io.github.pactproject.postgresql.api;

public class PostgreSqlClientException extends Exception {
    public static final class MissingRole extends PostgreSqlClientException {
        private final String role;

        public MissingRole(String role) {
            super("PostgreSQL role does not exist: " + role);
            this.role = role;
        }

        public String role() { return role; }
    }

    public PostgreSqlClientException(String message, Throwable cause) {
        super(message, cause);
    }

    public PostgreSqlClientException(String message) {
        super(message);
    }
}
