package io.github.pactproject.kubernetes;

import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.github.pactproject.artifactkeeper.ArtifactKeeperApiProfile;
import io.github.pactproject.artifactkeeper.ArtifactKeeperConfig;
import io.github.pactproject.artifactkeeper.ArtifactKeeperUnits;
import io.github.pactproject.artifactkeeper.client.ArtifactKeeperHttpClient;
import io.github.pactproject.core.InMemoryUnitStore;
import io.github.pactproject.core.UnitEngine;
import io.github.pactproject.kubernetes.config.KubernetesConfig;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/** Exercise fresh source reconciliation in an independent JVM. */
public final class ArtifactKeeperControllerProcess {
    public static void main(String[] args) throws Exception {
        var config = new ArtifactKeeperConfig(URI.create(System.getenv("PACT_IT_ARTIFACT_KEEPER_URL")),
                System.getenv("PACT_IT_ARTIFACT_KEEPER_TOKEN"), 100, ArtifactKeeperApiProfile.CURRENT);
        var store = new InMemoryUnitStore();
        try (var backend = new ArtifactKeeperUnits("packages", config, new ArtifactKeeperHttpClient(config));
             var provider = new KubernetesStateProvider(new KubernetesClientBuilder().build(), kubernetesConfig())) {
            var engine = new UnitEngine("live", store, List.of(backend), Set.of());
            provider.startUnits(engine);
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
            while (store.load("live", "packages").isEmpty()) {
                if (System.nanoTime() >= deadline) throw new AssertionError("No checkpoint from controller");
                Thread.sleep(50);
            }
            Files.writeString(Path.of(args[0]), "started");
            System.in.read();
        }
    }

    static KubernetesConfig kubernetesConfig() {
        return new KubernetesConfig(System.getenv("PACT_IT_K8S_GROUP"),
                System.getenv().getOrDefault("PACT_IT_K8S_VERSION", "v1"),
                System.getenv().getOrDefault("PACT_IT_K8S_PLURAL", "dataaccesses"));
    }

}
