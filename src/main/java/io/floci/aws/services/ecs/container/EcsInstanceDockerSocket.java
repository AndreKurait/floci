package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.core.common.docker.SocatTcpRelay;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The Docker socket of an EC2 instance, for the tasks on it that mount one: a socket on which Floci itself answers, that
 * lists only the containers of tasks on the same instance, without their environment, and refuses everything else. It
 * must never become a mount of the Docker host's socket, which gives root on that host.
 *
 * <p>A small container listens on it, in a volume the tasks mount it from, and hands each request on to the server that
 * also answers for the credentials of tasks. There {@link EcsInstanceDockerView} answers.
 */
@ApplicationScoped
public class EcsInstanceDockerSocket {

    private static final String DIRECTORY = "/run/floci";
    private static final String SOCKET = "docker.sock";
    /**
     * Runs for each connection, on the client's own socket: puts the path of the view before the path the client asks
     * for, and joins the client to Floci. It serves one request, and Floci's answer closes the connection after it.
     */
    private static final String RELAY = """
            set -eu
            if [ "${1:-}" = answer ]; then
                printf '%s\\nConnection: close\\r\\n' "$FLOCI_REQUEST"
                exec socat -t 350 FD:3,shut-down FD:0,shut-down
            fi
            IFS= read -r request || exit 0
            export FLOCI_REQUEST="${request%% *} $FLOCI_VIEW${request#* }"
            exec socat "$FLOCI_SERVER" "EXEC:'sh $0 answer',nofork" 3<&0
            """;
    private static final String LISTEN = "printf %s \"$FLOCI_RELAY\" > /relay.sh && exec socat"
            + " UNIX-LISTEN:" + DIRECTORY + "/" + SOCKET + ",fork,mode=0666 \"EXEC:'sh /relay.sh',nofork\"";
    /** Asks through the socket until Floci answers, for up to six seconds. */
    private static final String CHECK = "i=0; until curl -sf --max-time 2 --unix-socket " + DIRECTORY + "/" + SOCKET
            + " http://docker/_ping; do i=$((i + 1)); [ $i -lt 30 ] || exit 1; sleep 0.2; done";
    private static final int CHECK_SECONDS = 90;

    private final DockerClient docker;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager containers;
    private final DockerHostResolver hostResolver;
    private final ContainerCredentialsEndpoint server;
    private final EcsInstanceDockerView view;
    private final EmulatorConfig config;

    /** A socket that is open: the volume it is in and what serves it. */
    record Open(String volume, String relayId, String viewId) {}

    @Inject
    public EcsInstanceDockerSocket(DockerClient docker, ContainerBuilder containerBuilder,
                                   ContainerLifecycleManager containers, DockerHostResolver hostResolver,
                                   ContainerCredentialsEndpoint server, EcsInstanceDockerView view,
                                   EmulatorConfig config) {
        this.docker = docker;
        this.containerBuilder = containerBuilder;
        this.containers = containers;
        this.hostResolver = hostResolver;
        this.server = server;
        this.view = view;
        this.config = config;
    }

    /** Opens the socket of {@code instanceId}, with {@code labels} on its volume and its container. */
    Open open(String instanceId, Map<String, String> labels) {
        server.startServer();
        String image = config.services().ecs().taskRoleCredentials().proxyImage();
        LocallyBuiltHelperImage.ensureBuilt(docker, containerBuilder, image, "floci/network-helper:local",
                "/docker/network-helper.Dockerfile");
        String viewId = UUID.randomUUID().toString();
        String name = ContainerStorageHelper.dockerName(config, "ecs-instance-docker-" + UUID.randomUUID());
        Optional<String> network = containerBuilder.resolveDockerNetwork(config.services().ecs().dockerNetwork());
        String host = hostResolver.resolveOn(network.orElse(null));
        ContainerSpec spec = containerBuilder.newContainer(image).withName(name)
                .withDockerNetwork(network).withHostDockerInternalOnLinux()
                .withNamedVolume(name, DIRECTORY)
                .withEntrypoint(List.of("sh", "-c", LISTEN))
                .withEnv("FLOCI_RELAY", RELAY)
                .withEnv("FLOCI_VIEW", EcsInstanceDockerView.PATH + viewId)
                .withEnv("FLOCI_SERVER", SocatTcpRelay.connect(host, config.services().ecs().taskRoleCredentials().port()))
                .withLabels(labels).build();
        containers.ensureOwnedVolume(name, labels);
        String relay = null;
        try {
            view.open(viewId, instanceId);
            relay = containers.createAndStart(spec).containerId();
            ContainerExec.Result answered = ContainerExec.run(docker, relay, new String[]{"sh", "-c", CHECK}, CHECK_SECONDS)
                    .throwIfTimedOut(relay);
            if (answered.exitCode() != 0) {
                throw new IllegalStateException("Floci does not answer on the Docker socket of container instance "
                        + instanceId + ": " + answered.summary());
            }
            return new Open(name, relay, viewId);
        } catch (RuntimeException e) {
            close(new Open(name, relay, viewId));
            throw e;
        }
    }

    /** Where the Docker daemon finds the socket, to mount it into a container. */
    String path(Open socket) {
        return docker.inspectVolumeCmd(socket.volume()).exec().getMountpoint() + "/" + SOCKET;
    }

    /** Ends the relay and its view, and removes the volume. Whether all of it is gone. */
    boolean close(Open socket) {
        view.close(socket.viewId());
        if (socket.relayId() != null) {
            containers.removeIfExists(socket.relayId());
        }
        return containers.removeOwnedVolumeOutcome(socket.volume()) != ContainerLifecycleManager.VolumeRemoval.FAILED;
    }
}
