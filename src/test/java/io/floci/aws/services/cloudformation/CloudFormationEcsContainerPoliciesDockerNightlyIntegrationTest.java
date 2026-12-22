package io.floci.aws.services.cloudformation;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.ScopedServiceSettingsProfile;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.FilteredLogEvent;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.Resource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.CfnRequests.cfn;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What a stack's {@code AWS::ECS::TaskDefinition} says about when its containers start holds for the real containers: one
 * starts behind the container it depends on, and one that exits is started again by its restart policy.
 */
@QuarkusTest
@TestProfile(ScopedServiceSettingsProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class CloudFormationEcsContainerPoliciesDockerNightlyIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String TEMPLATE = """
            {"Resources": {
              "TaskDef": {"Type": "AWS::ECS::TaskDefinition", "Properties": {
                "Family": "%1$s", "NetworkMode": "bridge", "RequiresCompatibilities": ["EC2"],
                "ContainerDefinitions": [%2$s]
              }},
              "Service": {"Type": "AWS::ECS::Service", "Properties": {
                "ServiceName": "%1$s", "Cluster": "%1$s", "LaunchType": "EC2", "DesiredCount": 1,
                "TaskDefinition": {"Ref": "TaskDef"}
              }}
            }}
            """;

    @Inject
    DockerClient docker;

    @Inject
    EcsService ecsService;

    /** Undone in reverse order: the stack before the cluster it runs on. */
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = "container-policies-" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createClusterWithAnInstance() {
        assumeTrue(DockerAvailability.answers(docker), "Docker must be available for the ECS container test");
        EcsClient ecs = AwsTestClients.create(EcsClient.builder(), "test", Region.US_EAST_1);
        cleanup.register(ecs::close);
        ecs.createCluster(request -> request.clusterName(name));
        cleanup.register(() -> ecs.deleteCluster(request -> request.cluster(name)));
        String instance = ecs.registerContainerInstance(request -> request.cluster(name).totalResources(
                Resource.builder().name("CPU").type("INTEGER").integerValue(2048).build(),
                Resource.builder().name("MEMORY").type("INTEGER").integerValue(4096).build()))
                .containerInstance().containerInstanceArn();
        cleanup.register(() -> ecs.deregisterContainerInstance(request -> request.cluster(name)
                .containerInstance(instance).force(true)));
    }

    @Test
    void aContainerStartsOnceTheOneItDependsOnIsHealthy() {
        createStack("""
                {"Name": "sidecar", "Image": "%1$s", "Memory": 64, "StopTimeout": 2,
                 "Command": ["sh", "-c", "sleep 4; touch /tmp/ready; sleep 300"],
                 "HealthCheck": {"Command": ["CMD-SHELL", "test -f /tmp/ready"], "Interval": 5, "StartPeriod": 10}},
                {"Name": "app", "Image": "%1$s", "Memory": 64, "StopTimeout": 2, "Command": ["sleep", "300"],
                 "DependsOn": [{"ContainerName": "sidecar", "Condition": "HEALTHY"}]}
                """.formatted(TestImages.BUSYBOX));

        Duration behind = Duration.between(startedAt(container("sidecar")), startedAt(container("app")));
        assertTrue(behind.compareTo(Duration.ofSeconds(4)) >= 0,
                "the sidecar gets healthy after 4 s, but the app started " + behind + " behind it");
    }

    @Test
    void anEssentialContainerIsStartedAgainWhileItsTaskKeepsRunning() {
        createStack("""
                {"Name": "app", "Image": "%1$s", "Memory": 64, "StopTimeout": 2,
                 "Command": ["sh", "-c", "echo start >> /tmp/starts; echo starts: $(wc -l < /tmp/starts); sleep 61; exit 3"],
                 "RestartPolicy": {"Enabled": true, "RestartAttemptPeriod": 60},
                 "LogConfiguration": {"LogDriver": "awslogs", "Options": {
                   "awslogs-group": "/ecs/%2$s", "awslogs-region": "us-east-1", "awslogs-stream-prefix": "run"}}}
                """.formatted(TestImages.BUSYBOX, name));
        EcsTask task = task();
        String container = container("app").getRuntimeId();
        Instant firstStart = startedAt(container("app"));

        await("the container to be started again").atMost(Duration.ofSeconds(100)).pollInterval(Duration.ofSeconds(1))
                .until(() -> startedAt(container("app")).isAfter(firstStart));

        assertEquals(task.getTaskArn(), task().getTaskArn());
        assertEquals("RUNNING", task().getLastStatus());
        assertEquals(container, container("app").getRuntimeId(), "the same container is started again");
        // The second line counts the first start too, so the container kept its files, and its log is still followed.
        await("the second start's log").atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertEquals(List.of("starts: 1", "starts: 2"), logged()));
    }

    private void createStack(String containerDefinitions) {
        cleanup.register(() -> CfnStackWaits.deleteStack(name, null, Duration.ofSeconds(60)));
        cfn("CreateStack", name)
            .formParam("TemplateBody", TEMPLATE.formatted(name, containerDefinitions))
        .when()
            .post("/")
        .then()
            .statusCode(200);
        CfnStackWaits.awaitStatusWithin(name, "CREATE_COMPLETE", Duration.ofSeconds(60));
    }

    private EcsTask task() {
        List<String> running = ecsService.listTasks(name, null, "RUNNING", name, REGION);
        assertEquals(1, running.size(), running.toString());
        return ecsService.describeTasks(name, running, REGION).getFirst();
    }

    private Container container(String containerName) {
        return task().getContainers().stream().filter(container -> containerName.equals(container.getName()))
                .findFirst().orElseThrow();
    }

    private Instant startedAt(Container container) {
        return Instant.parse(docker.inspectContainerCmd(container.getRuntimeId()).exec().getState().getStartedAt());
    }

    private List<String> logged() {
        try (CloudWatchLogsClient logs = AwsTestClients.create(CloudWatchLogsClient.builder(), "test", Region.US_EAST_1)) {
            return logs.filterLogEvents(request -> request.logGroupName("/ecs/" + name)).events().stream()
                    .map(FilteredLogEvent::message).toList();
        }
    }
}
