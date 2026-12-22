package io.floci.aws.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Docker probe, driven with stand-in commands: what no Docker looks like still skips, and a daemon that answers
 * slowly but within the limit runs its tests.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class DockerAvailabilityTest {

    @Test
    void aMissingCliIsNoDocker() throws Exception {
        assertFalse(DockerAvailability.probe(List.of("floci-no-such-docker-cli"), Duration.ofSeconds(5)));
    }

    @Test
    void aDaemonThatIsNotRunningIsNoDocker() throws Exception {
        // The CLI answers at once, with a non-zero exit, when it cannot reach a daemon.
        assertFalse(DockerAvailability.probe(List.of("sh", "-c", "exit 1"), Duration.ofSeconds(5)));
    }

    @Test
    void aDaemonThatAnswersSlowlyWithinTheLimitIsDocker() throws Exception {
        assertTrue(DockerAvailability.probe(List.of("sh", "-c", "sleep 2"), Duration.ofSeconds(10)));
    }

    @Test
    void aDaemonThatDoesNotAnswerWithinTheLimitIsNoDocker() throws Exception {
        assertFalse(DockerAvailability.probe(List.of("sh", "-c", "sleep 30"), Duration.ofMillis(500)));
    }

    @Test
    void theLimitLeavesRoomForASlowRunner() {
        // A probe that took 10.02 s against a 10 s limit once skipped every test of a nightly class.
        assertTrue(DockerAvailability.PROBE_TIMEOUT.compareTo(Duration.ofSeconds(30)) >= 0,
                "limit " + DockerAvailability.PROBE_TIMEOUT);
    }
}
