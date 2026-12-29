package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.ScopedServiceSettingsProfile;
import io.floci.aws.testing.TestImages;
import io.floci.core.docker.ContainerExec;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A container that only keeps running for the commands Floci runs in it. */
@QuarkusTest
@TestProfile(ScopedServiceSettingsProfile.class)
class IdleContainerDockerIntegrationTest {

    /** Starts a process whose parent ends before it, and waits for it to be gone from the process table. */
    private static final String LEAVE_ONE_BEHIND = """
            left=$(sh -c 'sleep 0.1 >/dev/null & echo $!')
            tries=0
            while [ -d "/proc/$left" ]; do
              tries=$((tries + 1))
              [ "$tries" -lt 50 ] || { cat "/proc/$left/stat"; exit 1; }
              sleep 0.1
            done
            """;

    @Inject
    DockerClient docker;
    @Inject
    ContainerBuilder builder;
    @Inject
    ContainerLifecycleManager lifecycle;

    @Test
    void itWaitsForWhatACommandLeavesBehindAndEndsAtTheDeadlineOfAStop() throws Exception {
        assumeTrue(DockerAvailability.isAvailable(), "Docker is required to see what stays in a container");
        String container = lifecycle.createAndStart(builder.newContainer(TestImages.BUSYBOX)
                .withName("floci-idle-test-" + UUID.randomUUID()).withNetworkMode("none").withIdleProcess().build())
                .containerId();
        try {
            ContainerExec.Result left = ContainerExec.run(docker, container,
                    new String[] {"sh", "-c", LEAVE_ONE_BEHIND}, 30);
            assertEquals(0, left.exitCode(), () -> "a dead process stays: " + left);

            docker.stopContainerCmd(container).withTimeout(1).exec();
            assertEquals(137, docker.inspectContainerCmd(container).exec().getState().getExitCodeLong(),
                    "Docker had to end it, at the deadline of the stop");
        } finally {
            lifecycle.removeIfExistsStrict(container);
        }
    }
}
