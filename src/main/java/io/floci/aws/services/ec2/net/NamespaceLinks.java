package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerExec;
import org.jboss.logging.Logger;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Deletes a namespace container's network interfaces from inside it, just before the container is removed.
 *
 * <p>Docker deletes the interfaces of the containers it removes one after another, over one connection to the kernel,
 * and each deletion waits for the kernel to finish with the device. Removing a few hundred namespace containers then
 * takes minutes however many removals are asked for at once. Interfaces deleted inside their own namespaces do not wait
 * for one another, and Docker finds nothing left to delete. It also cuts the namespace off at once: nothing in it can
 * send or receive another packet.
 */
public final class NamespaceLinks {
    private static final Logger LOG = Logger.getLogger(NamespaceLinks.class);

    /** Every veth device, the kind Docker attaches a container to a bridge network with; the loopback stays. */
    static final String DELETE_ALL = """
            set -eu
            devices=$(ip -o link show type veth | awk -F': ' '{sub(/@.*/, "", $2); print $2}')
            for device in $devices; do ip link del "$device"; done
            """;
    private static final int TIMEOUT_SECONDS = 20;
    /** Whether the log says already that a helper cannot do this; it is the same for all, as they share an image. */
    private static final AtomicBoolean REPORTED = new AtomicBoolean();

    private NamespaceLinks() {
    }

    /** Whether every interface is gone. A container that is stopped, or cannot run the command, keeps its own. */
    public static boolean delete(DockerClient docker, String containerId) {
        try {
            ContainerExec.Result result = ContainerExec.run(docker, containerId,
                    new String[]{"sh", "-c", DELETE_ALL}, TIMEOUT_SECONDS);
            if (!result.timedOut() && result.exitCode() == 0) {
                return true;
            }
            if (REPORTED.compareAndSet(false, true)) {
                LOG.warnv("Could not delete the interfaces of namespace container {0} inside it: {1}. Docker deletes"
                        + " them one after another, and what starts meanwhile waits", containerId, result.summary());
            } else {
                LOG.debugv("Could not delete the interfaces of namespace container {0}: {1}", containerId,
                        result.summary());
            }
        } catch (RuntimeException failure) {
            LOG.debugv(failure, "Could not delete the interfaces of namespace container {0}", containerId);
        }
        return false;
    }
}
