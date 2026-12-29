package io.github.pactproject.store;

import io.github.pactproject.core.api.StoreException;
import io.github.pactproject.core.api.StoredState;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

class PostgreSqlUnitStoreTest {
    @Test
    void neverTreatsUnavailableStoreAsEmptyOrExposesDriverDiagnostics() {
        var store = new PostgreSqlUnitStore(new PGSimpleDataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                throw new SQLException("password=secret", "08001", new Exception("sensitive payload"));
            }
        });
        var state = new StoredState("test", 1, "{}");
        var failure = assertThrows(StoreException.class, () -> store.load("i", "b"));
        assertTrue(failure.getMessage().contains("08001"));
        assertFalse(failure.getMessage().contains("secret"));
        assertNull(failure.getCause());
        assertThrows(StoreException.class, () -> store.put("i", "b", "u", 0, state));
        assertThrows(StoreException.class, () -> store.put("i", "b", "u", 1, state));
        assertThrows(StoreException.class, () -> store.release("i", "b", "u", 1));
    }
}
