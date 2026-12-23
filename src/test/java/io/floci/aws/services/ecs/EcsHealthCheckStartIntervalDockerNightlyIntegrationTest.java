package io.floci.aws.services.ecs;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.core.RemoteApiVersion;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.ContainerCondition;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EcsTaskWaits.awaitLastStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * With faster first checks, a container that depends on a healthy one does not wait for the end of that one's first
 * {@code interval}. {@link EcsHealthCheckDockerNightlyIntegrationTest} has the same task without the setting.
 */
@QuarkusTest
@TestProfile(EcsHealthCheckStartIntervalDockerNightlyIntegrationTest.FastFirstChecks.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EcsHealthCheckStartIntervalDockerNightlyIntegrationTest {

    private static final String REGION = "us-east-1";

    /** Docker-backed ECS that checks a starting container every five seconds. */
    public static final class FastFirstChecks implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.ecs.mock", "false",
                    "floci.services.ecs.max-health-check-start-interval-millis", "5000",
                    "floci.services.ecs.reconcile-containers-on-startup", "false",
                    "floci.network.security-group-enforcement.enabled", "false",
                    "floci.docker.resource-namespace", SidecarContainersProfile.namespace());
        }
    }

    @Inject
    DockerClient docker;

    @Inject
    EcsService ecsService;

    private final String name = "first-checks-" + UUID.randomUUID().toString().substring(0, 8);
    private String taskArn;

    @BeforeEach
    void requireDocker() {
        assumeTrue(DockerAvailability.answers(docker), "Docker must be available for the ECS container test");
        assumeTrue(RemoteApiVersion.parseConfig(docker.versionCmd().exec().getApiVersion())
                .isGreaterOrEqual(RemoteApiVersion.create(1, 44)), "Docker knows a start interval since version 25");
    }

    @AfterEach
    void stopTask() throws Exception {
        if (taskArn != null) {
            ecsService.stopTask(name, taskArn, "test cleanup", REGION);
            ecsService.awaitPendingStop(taskArn);
        }
    }

    @Test
    void aDependentContainerStartsSoonAfterTheOtherOneIsReady() {
        ecsService.createCluster(name, REGION);
        String definition;
        try (EcsClient ecs = AwsTestClients.create(EcsClient.builder(), "000000000000", Region.US_EAST_1)) {
            definition = ecs.registerTaskDefinition(request -> request.family(name).containerDefinitions(
                    db -> db.name("db").image(TestImages.BUSYBOX).memory(64).stopTimeout(2).command("sleep", "300")
                            .healthCheck(check -> check.command("CMD-SHELL", "true").interval(30)),
                    app -> app.name("app").image(TestImages.BUSYBOX).memory(64).stopTimeout(2).command("sleep", "300")
                            .dependsOn(on -> on.containerName("db").condition(ContainerCondition.HEALTHY))))
                    .taskDefinition().taskDefinitionArn();
        }
        taskArn = ecsService.runTask(name, definition, 1, LaunchType.FARGATE, null, null, null, null, REGION)
                .getFirst().getTaskArn();
        EcsTask task = awaitLastStatus(() -> ecsService.describeTasks(name, List.of(taskArn), REGION).getFirst(),
                EcsTask::getLastStatus, Duration.ofMinutes(2), "RUNNING", "STOPPED");
        assertEquals("RUNNING", task.getLastStatus(), task.getStoppedReason());

        InspectContainerResponse db = inspect(task, "db");
        Duration behind = Duration.between(startedAt(db), startedAt(inspect(task, "app")));
        // Five seconds to the first check, and a busy host may take its time. Without the setting it is 30 at least.
        assertTrue(behind.compareTo(Duration.ofSeconds(20)) < 0, "the app started " + behind + " behind the database");
        assertEquals(30_000_000_000L, db.getConfig().getHealthcheck().getInterval(), "the later checks keep their interval");
    }

    private InspectContainerResponse inspect(EcsTask task, String containerName) {
        return docker.inspectContainerCmd(task.getContainers().stream()
                .filter(container -> containerName.equals(container.getName())).findFirst().orElseThrow().getRuntimeId()).exec();
    }

    private static Instant startedAt(InspectContainerResponse container) {
        return Instant.parse(container.getState().getStartedAt());
    }
}
