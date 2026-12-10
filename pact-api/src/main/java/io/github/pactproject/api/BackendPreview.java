package io.github.pactproject.api;

import java.util.List;
import java.util.Map;

/** Secret-free catalog snapshots and the ordered statements of a read-only preview. */
public record BackendPreview(
        Map<String, ?> actual,
        Map<String, ?> desired,
        List<SqlStatement> sql,
        List<String> incompleteReasons
) {
    public BackendPreview {
        actual = Map.copyOf(actual);
        desired = Map.copyOf(desired);
        sql = List.copyOf(sql);
        incompleteReasons = List.copyOf(incompleteReasons);
    }

    public BackendPreview(Map<String, ?> actual, Map<String, ?> desired, List<SqlStatement> sql) {
        this(actual, desired, sql, List.of());
    }

    public record SqlStatement(String database, String statement) {}
}
