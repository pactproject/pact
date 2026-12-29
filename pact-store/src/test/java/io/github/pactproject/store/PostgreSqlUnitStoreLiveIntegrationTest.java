package io.github.pactproject.store;

import io.github.pactproject.core.api.StoreException;
import io.github.pactproject.core.api.UnitStore.Binding;
import io.github.pactproject.core.api.StoredState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.postgresql.ds.PGSimpleDataSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "pact.integration", matches = "true")
@EnabledIfEnvironmentVariable(named = "PACT_STORE_IT_URL", matches = ".+")
class PostgreSqlUnitStoreLiveIntegrationTest {
    private static final PGSimpleDataSource DB = new PGSimpleDataSource();
    private static final StoredState A = new StoredState("plugin", 1, "{ \"binding\": 101 }");
    private static final StoredState B = new StoredState("plugin", 1, "[101,102]");
    private final PostgreSqlUnitStore store = new PostgreSqlUnitStore(DB);

    @BeforeAll
    static void install() throws Exception {
        DB.setURL(System.getenv("PACT_STORE_IT_URL"));
        DB.setUser(System.getenv("PACT_STORE_IT_USER"));
        DB.setPassword(System.getenv("PACT_STORE_IT_PASSWORD"));
        try (var stream = PostgreSqlUnitStore.class.getResourceAsStream("schema.sql");
             var connection = DB.getConnection();
             var statement = connection.createStatement()) {
            statement.execute(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void preservesStateAcrossRestartAndRejectsStaleOrIncompatibleWrites() throws Exception {
        String unit = "db/it's 🐘";
        var binding = new Binding("plugin", "cluster");
        store.bind("i", "b", binding);
        store.bind("i", "b", binding);
        assertThrows(StoreException.class, () -> store.bind("i", "other", binding));
        assertThrows(StoreException.class, () -> store.bind("i", "b", new Binding("plugin", "other")));
        long first = store.put("i", "b", unit, 0, A);
        assertThrows(StoreException.class, () -> store.put("i", "b", unit, 0, A));
        long clean = store.put("i", "b", unit, first, A);
        assertNotEquals(first, clean);
        assertThrows(StoreException.class, () -> store.release("i", "b", unit, first));
        assertThrows(StoreException.class, () -> store.put("i", "b", unit, first, B));
        long dirty = store.put("i", "b", unit, clean, B);
        for (var invalid : new StoredState[]{new StoredState("plugin", 2, "{}"),
                new StoredState("other", 1, "{}"), new StoredState("plugin", 1, "invalid secret")}) {
            assertThrows(StoreException.class, () -> store.put("i", "b", unit, dirty, invalid));
        }
        var restarted = new PostgreSqlUnitStore(DB);
        var checkpoint = restarted.load("i", "b").get(unit);
        assertEquals(dirty, checkpoint.revision());
        assertEquals(B, checkpoint.state());
        long retry = restarted.put("i", "b", unit, dirty, B);
        assertThrows(StoreException.class, () -> store.put("i", "b", unit, dirty, A));
        restarted.release("i", "b", unit, retry);
        assertTrue(store.load("i", "b").isEmpty());
        long recreated = store.put("i", "b", unit, 0, B);
        assertNotEquals(retry, recreated);
        assertThrows(StoreException.class, () -> store.release("i", "b", unit, retry));
    }

    @Test
    void isolatesAllThreeKeyComponents() throws Exception {
        store.bind("one", "first", new Binding("plugin", "x"));
        store.bind("one", "second", new Binding("plugin", "y"));
        store.bind("two", "first", new Binding("plugin", "x"));
        long revision = store.put("one", "first", "a", 0, A);
        store.put("two", "first", "a", 0, B);
        store.put("one", "second", "a", 0, B);
        store.put("one", "first", "b", 0, B);
        store.release("one", "first", "a", revision);
        assertEquals(B, store.load("two", "first").get("a").state());
        assertEquals(B, store.load("one", "second").get("a").state());
        var remaining = store.load("one", "first");
        assertEquals(1, remaining.size());
        assertEquals(B, remaining.get("b").state());
    }

    @Test
    void lostAcknowledgementRequiresReloadForEveryMutation() throws Exception {
        store.bind("lost", "b", new Binding("plugin", "lost"));
        var uncertain = new PostgreSqlUnitStore(new PGSimpleDataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                var delegate = DB.getConnection();
                return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                            try {
                                var result = method.invoke(delegate, args);
                                if (method.getName().equals("close")) {
                                    throw new SQLException("Lost acknowledgement after commit");
                                }
                                return result;
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            }
        });
        assertThrows(StoreException.class, () -> uncertain.put("lost", "b", "u", 0, A));
        var pending = store.load("lost", "b").get("u");
        assertEquals(A, pending.state());
        assertThrows(StoreException.class, () -> uncertain.put("lost", "b", "u", pending.revision(), B));
        var confirmed = store.load("lost", "b").get("u");
        assertEquals(B, confirmed.state());
        long cleanup = store.put("lost", "b", "u", confirmed.revision(), B);
        assertThrows(StoreException.class, () -> uncertain.release("lost", "b", "u", cleanup));
        assertTrue(store.load("lost", "b").isEmpty());
    }
}
