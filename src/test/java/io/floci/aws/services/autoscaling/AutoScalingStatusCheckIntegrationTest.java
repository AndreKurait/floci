package io.floci.aws.services.autoscaling;

import io.floci.aws.services.ec2.Ec2InstanceStatusChecks;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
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

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An instance whose EC2 status checks fail is replaced, under the conditions of the user guide. */
@QuarkusTest
class AutoScalingStatusCheckIntegrationTest {

    private static final Instant SINCE = Instant.parse("2026-12-28T08:01:01.123456Z");

    private final String name = "status-checks-" + UUID.randomUUID().toString().substring(0, 8);
    private AutoScalingClient client;

    @Inject
    AutoScalingReconciler reconciler;

    @Inject
    Ec2InstanceStatusChecks checks;

    @BeforeEach
    void launchConfiguration() {
        client = AwsTestClients.create(AutoScalingClient.builder(), "000000000000", Region.US_EAST_1);
        client.createLaunchConfiguration(request -> request.launchConfigurationName(name)
                .imageId("ami-amazonlinux2023").instanceType("t3.micro"));
    }

    @AfterEach
    void delete() {
        checks.checked(Set.of(), false, SINCE);
        try (AutoScalingClient client = this.client) {
            client.deleteAutoScalingGroup(request -> request.autoScalingGroupName(name).forceDelete(true));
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
            assertEquals(Instant.parse("2026-12-28T08:01:01.123Z"),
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

    @Test
    void failedChecksOfTheWholeHostReplaceNothing() {
        String impaired = group(3, 0).getFirst();
        for (int i = 0; i < 5; i++) {
            checks.checked(Set.of(impaired), true, SINCE);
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
            checks.checked(new HashSet<>(List.of(instanceIds)), false, SINCE);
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
