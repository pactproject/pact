package io.github.pactproject.spi;

import java.util.List;

/** Validate the full input read-only and register units. Account for all previously
 * participating unit IDs, including explicit cleanup of removed declarations. */
public interface Backend<D> extends AutoCloseable {
    String id();
    String type();

    /** Stable physical owner within this backend type. Resolve without mutations. */
    String scopeId() throws BackendException;
    void reconcile(List<Declaration<D>> declarations, Reconciliation reconciliation) throws BackendException;

    @Override default void close() throws BackendException {}
}
