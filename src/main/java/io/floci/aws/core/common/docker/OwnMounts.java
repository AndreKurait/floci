package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import io.floci.core.docker.ContainerDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Where a directory that Floci sees is on the Docker host, so that another container can mount it: a Docker volume or a
 * host directory that Floci's own container has mounted, or a directory of the host itself when Floci runs there.
 */
@ApplicationScoped
public class OwnMounts {

    private static final Logger LOG = Logger.getLogger(OwnMounts.class);

    private final DockerClient dockerClient;
    private final ContainerDetector containerDetector;
    private final CurrentContainerNetworkResolver networkResolver;
    /** They are fixed when the container is made. Null until Docker has answered. */
    private volatile List<InspectContainerResponse.Mount> mounts;

    @Inject
    public OwnMounts(DockerClient dockerClient, ContainerDetector containerDetector,
                     CurrentContainerNetworkResolver networkResolver) {
        this.dockerClient = dockerClient;
        this.containerDetector = containerDetector;
        this.networkResolver = networkResolver;
    }

    /** The host's path of {@code directory}. Empty when it is in Floci's container alone, or Docker did not say. */
    public Optional<String> onHost(Path directory) {
        if (!containerDetector.isRunningInContainer()) {
            return Optional.of(directory.toString());
        }
        return mounts().stream().filter(mount -> mount.getSource() != null && mount.getDestination() != null
                        && directory.startsWith(mount.getDestination().getPath()))
                .max(Comparator.comparingInt(mount -> mount.getDestination().getPath().length()))
                .map(mount -> Path.of(mount.getSource())
                        .resolve(Path.of(mount.getDestination().getPath()).relativize(directory)).toString());
    }

    private List<InspectContainerResponse.Mount> mounts() {
        List<InspectContainerResponse.Mount> known = mounts;
        if (known == null) {
            try {
                known = networkResolver.resolveContainerId()
                        .map(id -> dockerClient.inspectContainerCmd(id).exec().getMounts()).orElse(null);
            } catch (RuntimeException e) {
                LOG.warnv("Could not read what Floci''s own container has mounted: {0}", e.getMessage());
            }
            mounts = known;
        }
        return known == null ? List.of() : known;
    }
}
