package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Frame;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.IndependentServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The status check of real containers: a paused one fails, and it can still be terminated, as a group does with it. */
@QuarkusTest
@TestProfile(IndependentServiceSettingsProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class Ec2StatusCheckDockerNightlyIntegrationTest {

    private static final String REGION = "us-east-1";

    @Inject
    Ec2Service ec2Service;

    @Inject
    Ec2StatusCheckPublisher publisher;

    @Inject
    Ec2ContainerManager containerManager;

    @Inject
    DockerClient dockerClient;

    @BeforeEach
    void requireDocker() {
        assumeTrue(DockerAvailability.answers(dockerClient), "Docker must be available for EC2 status check tests");
    }

    @Test
    void aPausedInstanceFailsUntilItGoesOnAndCanBeTerminated() {
        List<Instance> launched = ec2Service.runInstances(REGION, "ami-alpine", "t3.micro", 2, 2, null, List.of(),
                null, null, List.of(), null, null).getInstances();
        List<String> ids = launched.stream().map(Instance::getInstanceId).toList();
        // Later than any minute the schedule checks while this runs, so that only these checks are made.
        Instant later = Instant.now().plusSeconds(3600);
        try {
            launched.forEach(ec2Service::awaitContainerLaunch);
            await().atMost(Duration.ofSeconds(60)).until(() -> ids.stream().allMatch(id -> "running".equals(stateOf(id))));
            String container = current(ids.getFirst()).getDockerContainerId();

            publisher.publish(later);
            assertEquals(List.of(), impaired());

            dockerClient.pauseContainerCmd(container).exec();
            publisher.publish(later.plusSeconds(60));
            assertEquals(List.of(ids.getFirst()), impaired());
            assertTrue(ec2Service.failsStatusCheckNow(ids.getFirst()));

            dockerClient.unpauseContainerCmd(container).exec();
            assertFalse(ec2Service.failsStatusCheckNow(ids.getFirst()));
            publisher.publish(later.plusSeconds(120));
            assertEquals(List.of(), impaired());

            captureIsNoFailure(current(ids.getFirst()), later.plusSeconds(180));

            dockerClient.pauseContainerCmd(container).exec();
        } finally {
            ec2Service.terminateInstances(REGION, ids);
            await().atMost(Duration.ofSeconds(120))
                    .until(() -> ids.stream().allMatch(id -> "terminated".equals(stateOf(id))));
        }
    }

    /** The files make the capture take long enough to look at it. */
    private void captureIsNoFailure(Instance instance, Instant when) {
        String container = instance.getDockerContainerId();
        String write = dockerClient.execCreateCmd(container).withAttachStdout(true)
                .withCmd("dd", "if=/dev/urandom", "of=/large", "bs=1M", "count=2000").exec().getId();
        try {
            dockerClient.execStartCmd(write).exec(new ResultCallback.Adapter<Frame>()).awaitCompletion();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        String tag = "floci-status-check-test:" + instance.getInstanceId();
        CompletableFuture<String> capture = CompletableFuture.supplyAsync(() -> containerManager.commitInstance(instance, tag));
        try {
            await().pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(60)).until(() -> paused(container));
            publisher.publish(when);
            assertFalse(ec2Service.failsStatusCheckNow(instance.getInstanceId()));
            assertTrue(paused(container), "the capture ended before it was looked at");
            assertEquals(List.of(), impaired());
        } finally {
            capture.join();
            dockerClient.removeImageCmd(tag).withForce(true).exec();
        }
    }

    private boolean paused(String container) {
        return Boolean.TRUE.equals(dockerClient.inspectContainerCmd(container).exec().getState().getPaused());
    }

    private List<String> impaired() {
        return ec2Service.describeInstanceStatus(REGION, List.of(), false,
                        List.of(Map.entry("instance-status.status", List.of("impaired"))))
                .stream().map(Instance::getInstanceId).toList();
    }

    private String stateOf(String instanceId) {
        return current(instanceId).getState().getName();
    }

    private Instance current(String instanceId) {
        return ec2Service.describeInstances(REGION, List.of(instanceId), Map.of()).getFirst()
                .getInstances().getFirst();
    }
}
