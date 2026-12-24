package io.floci.aws.services.ecs;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elbv2.ElbV2HealthChecker;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testing.TestImages;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.DesiredStatus;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealthDescription;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A container that needs 15 seconds before it serves, behind a target group that calls a target unhealthy after two
 * failed checks 30 seconds apart. AWS never replaces such a task. Here {@link ElbV2HealthChecker} probes every 200
 * milliseconds, so the target fails dozens of checks while the reconciler looks at the service several times.
 */
@QuarkusTest
@TestProfile(EcsSlowStartDockerNightlyIntegrationTest.FastHealthChecks.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EcsSlowStartDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final int CONTAINER_PORT = 8080;

    /** Docker-backed ECS behind a real load balancer whose probes run far more often than its target groups ask. */
    public static final class FastHealthChecks implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.ecs.mock", "false",
                    "floci.services.elbv2.mock", "false",
                    "floci.services.elbv2.max-health-check-interval-millis", "200",
                    "floci.services.ecs.publish-awsvpc-ports-to-host", "true",
                    "floci.services.ecs.dynamic-awsvpc-host-ports", "true",
                    "floci.services.ecs.reconcile-containers-on-startup", "false",
                    "floci.network.security-group-enforcement.enabled", "false",
                    "floci.docker.resource-namespace", SidecarContainersProfile.namespace());
        }
    }

    @Inject
    DockerClient docker;

    @Inject
    EcsService ecsService;

    private final String name = "slow-start-" + UUID.randomUUID().toString().substring(0, 8);
    private final List<Executable> cleanup = new ArrayList<>();
    private EcsClient ecs;
    private ElasticLoadBalancingV2Client elb;

    @BeforeEach
    void setUp() {
        assumeTrue(DockerAvailability.answers(docker), "Docker must be available for the slow start test");
        ecs = AwsTestClients.create(EcsClient.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.add(ecs::close);
        elb = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.add(elb::close);
    }

    @AfterEach
    void removeOwnedResources() {
        assertAll(cleanup.reversed());
    }

    @Test
    void aTaskThatStartsSlowlyOutlivesFastHealthChecks() throws IOException {
        String targetGroup = createTargetGroupBehindALoadBalancer();
        createServiceThatServesAfterFifteenSeconds(targetGroup);

        // Long enough for the image pull that comes first.
        await("the starting container to be a target").atMost(Duration.ofMinutes(2))
                .until(() -> List.of("initial").equals(targetStates(targetGroup)));
        String started = tasks(DesiredStatus.RUNNING).getFirst();
        await("the container to pass its health checks").atMost(Duration.ofSeconds(60)).until(() -> {
            assertEquals(List.of(), tasks(DesiredStatus.STOPPED), "a slow start is no reason to replace the task");
            List<String> states = targetStates(targetGroup);
            assertNotEquals(List.of("unhealthy"), states, "the target group's own two checks have not failed yet");
            return List.of("healthy").equals(states);
        });

        assertEquals(List.of(started), tasks(DesiredStatus.RUNNING));
    }

    private String createTargetGroupBehindALoadBalancer() throws IOException {
        List<String> subnets = List.of(Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT),
                Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT));
        String loadBalancer = elb.createLoadBalancer(request -> request.name(name).type("application")
                .scheme("internal").subnets(subnets)).loadBalancers().getFirst().loadBalancerArn();
        cleanup.add(() -> elb.deleteLoadBalancer(request -> request.loadBalancerArn(loadBalancer)));
        String targetGroup = elb.createTargetGroup(request -> request.name(name).targetType("ip")
                        .vpcId(Ec2Service.defaultVpcId("us-east-1", ACCOUNT)).protocol("HTTP").port(CONTAINER_PORT)
                        .healthCheckPath("/ready").healthCheckIntervalSeconds(30).unhealthyThresholdCount(2))
                .targetGroups().getFirst().targetGroupArn();
        // Removed after the listener that forwards to it, which the cleanup, running in reverse, deletes first.
        cleanup.add(() -> elb.deleteTargetGroup(request -> request.targetGroupArn(targetGroup)));
        elb.modifyTargetGroupAttributes(request -> request.targetGroupArn(targetGroup)
                .attributes(attribute -> attribute.key("deregistration_delay.timeout_seconds").value("0")));
        int port = FreePorts.anyInterfacePort();
        String listener = elb.createListener(request -> request.loadBalancerArn(loadBalancer).protocol("HTTP")
                .port(port).defaultActions(action -> action.type("forward").targetGroupArn(targetGroup)))
                .listeners().getFirst().listenerArn();
        cleanup.add(() -> elb.deleteListener(request -> request.listenerArn(listener)));
        return targetGroup;
    }

    private void createServiceThatServesAfterFifteenSeconds(String targetGroup) {
        ecs.createCluster(request -> request.clusterName(name));
        cleanup.add(() -> ecs.deleteCluster(request -> request.cluster(name)));
        String definition = ecs.registerTaskDefinition(request -> request.family(name)
                .requiresCompatibilitiesWithStrings("FARGATE").networkMode("awsvpc").cpu("256").memory("512")
                .containerDefinitions(container -> container.name("app").image(TestImages.BUSYBOX).stopTimeout(2)
                        .portMappings(mapping -> mapping.containerPort(CONTAINER_PORT))
                        .command("sh", "-c", "sleep 15; mkdir /www; touch /www/ready; exec httpd -f -p "
                                + CONTAINER_PORT + " -h /www")))
                .taskDefinition().taskDefinitionArn();
        cleanup.add(() -> ecs.deregisterTaskDefinition(request -> request.taskDefinition(definition)));
        ecs.createService(request -> request.cluster(name).serviceName(name).taskDefinition(definition)
                .launchType("FARGATE").desiredCount(1)
                .networkConfiguration(network -> network.awsvpcConfiguration(vpc -> vpc
                        .subnets(Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT))))
                .loadBalancers(balancer -> balancer.targetGroupArn(targetGroup).containerName("app")
                        .containerPort(CONTAINER_PORT)));
        cleanup.add(this::deleteServiceAndWaitForItsContainers);
    }

    private void deleteServiceAndWaitForItsContainers() throws Exception {
        ecs.updateService(request -> request.cluster(name).service(name).desiredCount(0));
        List<String> running = tasks(DesiredStatus.RUNNING);
        ecs.deleteService(request -> request.cluster(name).service(name).force(true));
        for (String task : running) {
            ecs.stopTask(request -> request.cluster(name).task(task).reason("test cleanup"));
            ecsService.awaitPendingStop(task);
        }
    }

    private List<String> tasks(DesiredStatus desiredStatus) {
        return ecs.listTasks(request -> request.cluster(name).family(name).desiredStatus(desiredStatus)).taskArns();
    }

    private List<String> targetStates(String targetGroup) {
        return elb.describeTargetHealth(request -> request.targetGroupArn(targetGroup)).targetHealthDescriptions()
                .stream().map(TargetHealthDescription::targetHealth).map(health -> health.stateAsString()).toList();
    }
}
