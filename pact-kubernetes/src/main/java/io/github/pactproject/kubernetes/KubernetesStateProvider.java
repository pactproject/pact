package io.github.pactproject.kubernetes;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.github.pactproject.api.PactState;
import io.github.pactproject.api.UnitStateProvider;
import io.github.pactproject.api.exception.StateProviderException;
import io.github.pactproject.kubernetes.compile.DataAccessCompiler;
import io.github.pactproject.kubernetes.config.KubernetesConfig;
import io.github.pactproject.kubernetes.controller.DataAccessController;

public final class KubernetesStateProvider
        implements UnitStateProvider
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

    @Override public PreviewStates previewUnits(java.util.List<java.nio.file.Path> upserts, java.util.List<String> deletes,
            java.util.Set<String> backendIds, java.util.Set<String> scopes) throws StateProviderException {
        return controller.preview(upserts, deletes, backendIds, scopes);
    }

    @Override
    public void startUnits(UnitStateProvider.Reconciler reconciler) throws StateProviderException
    {
        controller.startUnits(reconciler);
    }

    @Override
    public void close()
    {
        controller.close();
    }
}
