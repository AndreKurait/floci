package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;

import java.time.Duration;
import java.util.List;

import static org.awaitility.Awaitility.await;

/** Stops a container behind Floci's back. */
public final class DockerStop {

    private DockerStop() {
    }

    /**
     * Returns once Docker no longer lists the container as running. The stop itself returns before that, and the passes
     * over the routes and the security groups' policies ask for the list.
     */
    public static void stopAndAwaitListed(DockerClient docker, String container) {
        docker.stopContainerCmd(container).withTimeout(0).exec();
        await("Docker's list without " + container).atMost(Duration.ofSeconds(30)).until(() ->
                docker.listContainersCmd().withIdFilter(List.of(container)).exec().isEmpty());
    }
}
