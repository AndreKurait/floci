package io.floci.aws.services.autoscaling;

import io.floci.aws.services.ec2.Ec2InstanceStatusChecks;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.Activity;
import software.amazon.awssdk.services.autoscaling.model.Instance;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.InstanceStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

/**
 * An instance whose EC2 status checks fail is replaced, under the conditions of the user guide. The instances have no
 * containers here, so what Docker says of them when they are to be replaced is made up.
 */
@QuarkusTest
class AutoScalingStatusCheckIntegrationTest {

    private final String name = "status-checks-" + UUID.randomUUID().toString().substring(0, 8);
    /** The instances that no longer fail when they are to be replaced; each other one does. */
    private final Set<String> working = ConcurrentHashMap.newKeySet();
    /** Those whose answer is the service's own. */
    private final Set<String> asked = ConcurrentHashMap.newKeySet();
    private AutoScalingClient client;
    private Instant since;

    @Inject
    Clock clock;

    @Inject
    AutoScalingReconciler reconciler;

    @Inject
    Ec2InstanceStatusChecks checks;

    @InjectSpy
    Ec2Service ec2Service;

    @BeforeEach
    void launchConfiguration() {
        since = clock.instant();
        ec2Service = StubbedMocks.installSpy(Ec2Service.class, ec2Service, spy -> doAnswer(call -> {
            String instanceId = call.getArgument(0);
            return asked.contains(instanceId) ? call.callRealMethod() : !working.contains(instanceId);
        }).when(spy).failsStatusCheckNow(anyString()));
        client = AwsTestClients.create(AutoScalingClient.builder(), "000000000000", Region.US_EAST_1);
        client.createLaunchConfiguration(request -> request.launchConfigurationName(name)
                .imageId("ami-amazonlinux2023").instanceType("t3.micro"));
    }

    @AfterEach
    void delete() {
        checks.checked(Set.of(), false, since);
        try (AutoScalingClient client = this.client) {
            client.deleteAutoScalingGroup(request -> request.autoScalingGroupName(name).forceDelete(true));
            await().atMost(Duration.ofSeconds(30)).until(() -> client.describeAutoScalingGroups(
                    request -> request.autoScalingGroupNames(name)).autoScalingGroups().isEmpty());
            client.deleteLaunchConfiguration(request -> request.launchConfigurationName(name));
        }
    }

    @Test
    void theThirdFailedCheckInARowReplacesTheInstance() {
        String impaired = group(3, 0).getFirst();
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "000000000000", Region.US_EAST_1)) {
            InstanceStatus before = ec2.describeInstanceStatus(request -> request.instanceIds(impaired))
                    .instanceStatuses().getFirst();
            assertEquals("ok", before.instanceStatus().statusAsString());
            assertNull(before.instanceStatus().details().getFirst().impairedSince());

            fail(2, impaired);

            InstanceStatus status = ec2.describeInstanceStatus(request -> request.instanceIds(impaired))
                    .instanceStatuses().getFirst();
            assertEquals("impaired", status.instanceStatus().statusAsString());
            assertEquals("failed", status.instanceStatus().details().getFirst().statusAsString());
            assertEquals(since.truncatedTo(ChronoUnit.MILLIS),
                    status.instanceStatus().details().getFirst().impairedSince());
            assertEquals("ok", status.systemStatus().statusAsString());
        }
        assertTrue(ids(settled()).contains(impaired));

        fail(1, impaired);

        List<Instance> instances = settled();
        assertEquals(3, instances.size());
        assertFalse(ids(instances).contains(impaired));
        Activity termination = client.describeScalingActivities(request -> request.autoScalingGroupName(name))
                .activities().stream().filter(activity -> activity.description().startsWith("Terminating"))
                .findFirst().orElseThrow();
        assertTrue(termination.description().contains(impaired), termination.description());
        assertTrue(termination.cause().endsWith(" an instance was taken out of service in response to an EC2 instance"
                + " status check failure."), termination.cause());
    }

    @Test
    void theOnlyInstanceOfAGroupIsReplaced() {
        String impaired = group(1, 0).getFirst();
        fail(3, impaired);
        assertFalse(ids(settled()).contains(impaired));
    }

    /** Between the last check and the replacement somebody may have repaired it, or Docker does not answer for it. */
    @Test
    void anInstanceThatDoesNotFailAnyLongerStaysAndAnotherIsReplaced() {
        List<String> members = group(3, 0);
        working.add(members.getFirst());

        fail(3, members.getFirst(), members.getLast());

        List<String> after = ids(settled());
        assertTrue(after.containsAll(members.subList(0, 2)), after.toString());
        assertFalse(after.contains(members.getLast()));
    }

    @Test
    void aMockInstanceWithoutAContainerIsNotReplaced() {
        String member = group(1, 0).getFirst();
        asked.add(member);
        fail(3, member);
        assertTrue(ids(settled()).contains(member));
    }

    @Test
    void failedChecksThatAreOverReplaceNothing() {
        String member = group(1, 0).getFirst();
        for (int i = 0; i < 3; i++) {
            checks.checked(Set.of(member), false, since.minusSeconds(120));
        }
        assertTrue(ids(settled()).contains(member));
    }

    @Test
    void anInstanceInStandbyIsNotReplacedAndOneProtectedFromScaleInIs() {
        List<String> members = group(2, 0);
        client.enterStandby(request -> request.autoScalingGroupName(name).instanceIds(members.getFirst())
                .shouldDecrementDesiredCapacity(false));
        assertEquals(3, settled().size());
        client.setInstanceProtection(request -> request.autoScalingGroupName(name).instanceIds(members.getLast())
                .protectedFromScaleIn(true));

        fail(3, members.getFirst(), members.getLast());

        List<String> after = ids(settled());
        assertTrue(after.contains(members.getFirst()), after.toString());
        assertFalse(after.contains(members.getLast()), after.toString());
    }

    /** The user guide: the group waits for the default instance warmup before it replaces the next one. */
    @Test
    void aGroupWhoseInstancesWarmUpReplacesNothing() {
        String member = group(2, 0).getFirst();
        client.updateAutoScalingGroup(request -> request.autoScalingGroupName(name).defaultInstanceWarmup(3600));
        fail(3, member);
        assertTrue(ids(settled()).contains(member));

        client.updateAutoScalingGroup(request -> request.autoScalingGroupName(name).defaultInstanceWarmup(0));
        assertFalse(ids(settled()).contains(member));
    }

    @Test
    void failedChecksOfTheWholeHostReplaceNothing() {
        String impaired = group(3, 0).getFirst();
        for (int i = 0; i < 5; i++) {
            checks.checked(Set.of(impaired), true, since);
        }
        assertTrue(ids(settled()).contains(impaired));
    }

    @Test
    void theGracePeriodAndASuspendedHealthCheckKeepTheInstance() {
        String impaired = group(3, 3600).getFirst();
        fail(3, impaired);
        assertTrue(ids(settled()).contains(impaired));

        client.suspendProcesses(request -> request.autoScalingGroupName(name).scalingProcesses("HealthCheck"));
        client.updateAutoScalingGroup(request -> request.autoScalingGroupName(name).healthCheckGracePeriod(0));
        assertEquals(List.of(), unhealthy());
        assertTrue(ids(settled()).contains(impaired));

        client.resumeProcesses(request -> request.autoScalingGroupName(name).scalingProcesses("HealthCheck"));
        assertFalse(ids(settled()).contains(impaired));
    }

    /** With ReplaceUnhealthy suspended the instances of the first step stay, so that the next one never comes. */
    @ParameterizedTest
    @CsvSource({"3, 2, 1", "20, 5, 2"})
    void aTenthOfTheGroupAndAtLeastOneIsReplacedAtATime(int size, int impaired, int atATime) {
        List<String> members = group(size, 0);
        client.suspendProcesses(request -> request.autoScalingGroupName(name).scalingProcesses("ReplaceUnhealthy"));

        fail(3, members.subList(0, impaired).toArray(String[]::new));

        assertEquals(atATime, unhealthy().size());
    }

    /** The IDs of the instances of a new group, all in service. */
    private List<String> group(int size, int gracePeriod) {
        client.createAutoScalingGroup(request -> request.autoScalingGroupName(name).launchConfigurationName(name)
                .minSize(size).maxSize(size).desiredCapacity(size).healthCheckGracePeriod(gracePeriod)
                .availabilityZones("us-east-1a"));
        return ids(settled());
    }

    private void fail(int times, String... instanceIds) {
        for (int i = 0; i < times; i++) {
            checks.checked(new HashSet<>(List.of(instanceIds)), false, since);
        }
    }

    private List<Instance> unhealthy() {
        return settled().stream().filter(instance -> "Unhealthy".equals(instance.healthStatus())).toList();
    }

    private static List<String> ids(List<Instance> instances) {
        return instances.stream().map(Instance::instanceId).toList();
    }

    /** What the group holds after it has looked at its instances twice: once to end them, once to see the new ones run. */
    private List<Instance> settled() {
        reconciler.reconcileAll();
        reconciler.reconcileAll();
        return client.describeAutoScalingGroups(request -> request.autoScalingGroupNames(name))
                .autoScalingGroups().getFirst().instances();
    }
}
