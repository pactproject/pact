package io.github.pactproject.kubernetes;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.github.pactproject.api.ManagedStateProvider;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.PreviewStateProvider;
import io.github.pactproject.api.StateReconciler;
import io.github.pactproject.api.exception.StateProviderException;
import io.github.pactproject.kubernetes.compile.DataAccessCompiler;
import io.github.pactproject.kubernetes.config.KubernetesConfig;
import io.github.pactproject.kubernetes.controller.DataAccessController;

public final class KubernetesStateProvider
        implements ManagedStateProvider, PreviewStateProvider
{
    private final io.github.pactproject.kubernetes.controller.DataAccessController controller;

    public KubernetesStateProvider(
            KubernetesClient client)
    {
        this(client, KubernetesConfig.from(java.util.Map.of()));
    }

    public KubernetesStateProvider(
            KubernetesClient client,
            KubernetesConfig config)
    {
        this.controller = DataAccessController.create(
                client,
                config,
                new DataAccessCompiler()
        );
    }

    @Override
    public PactState load()
            throws StateProviderException
    {
        return controller.load();
    }

    @Override
    public PreviewStates preview(java.util.List<java.nio.file.Path> upserts,
            java.util.List<String> deletes) throws StateProviderException
    {
        var result = controller.preview(upserts, deletes);
        return new PreviewStates(result.current(), result.proposed(), result.currentResources().stream()
                .map(source -> new PreviewStateProvider.SourceResource(
                        source.namespace(), source.name(), source.resourceVersion()))
                .toList());
    }

    @Override
    public void start(StateReconciler reconciler)
            throws StateProviderException
    {
        controller.start(reconciler);
    }

    @Override
    public void close()
    {
        controller.close();
    }
}
