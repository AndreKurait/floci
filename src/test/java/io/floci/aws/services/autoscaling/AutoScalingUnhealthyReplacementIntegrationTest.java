package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.Activity;
import software.amazon.awssdk.services.autoscaling.model.Instance;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An instance that its owner marks as unhealthy is replaced, under the conditions of the user guide. */
@QuarkusTest
class AutoScalingUnhealthyReplacementIntegrationTest {

    private final String name = "unhealthy-" + UUID.randomUUID().toString().substring(0, 8);
    private AutoScalingClient client;

    @Inject
    AutoScalingReconciler reconciler;

    @BeforeEach
    void launchConfiguration() {
        client = AwsTestClients.create(AutoScalingClient.builder(), "000000000000", Region.US_EAST_1);
        client.createLaunchConfiguration(request -> request.launchConfigurationName(name)
                .imageId("ami-amazonlinux2023").instanceType("t3.micro"));
    }

    @AfterEach
    void delete() {
        try (AutoScalingClient client = this.client) {
            client.deleteAutoScalingGroup(request -> request.autoScalingGroupName(name).forceDelete(true));
            DeletedGroups.onceGone(() ->
                    client.deleteLaunchConfiguration(request -> request.launchConfigurationName(name)));
        }
    }

    @Test
    void neitherProtectionNorASuspendedHealthCheckKeepsAnUnhealthyInstance() {
        String first = groupOfOne(0);
        client.setInstanceProtection(request -> request.autoScalingGroupName(name).instanceIds(first)
                .protectedFromScaleIn(true));
        client.suspendProcesses(request -> request.autoScalingGroupName(name).scalingProcesses("HealthCheck"));

        client.setInstanceHealth(request -> request.instanceId(first).healthStatus("Unhealthy"));

        assertReplaced(first);
        Activity termination = client.describeScalingActivities(request -> request.autoScalingGroupName(name))
                .activities().stream().filter(activity -> activity.description().contains(first)
                        && activity.description().startsWith("Terminating")).findFirst().orElseThrow();
        assertEquals("Successful", termination.statusCodeAsString());
        assertTrue(termination.cause().endsWith(
                " an instance was taken out of service in response to a user health-check."), termination.cause());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ReplaceUnhealthy", "Terminate"})
    void aSuspendedProcessKeepsAnUnhealthyInstanceUntilItIsResumed(String process) {
        String first = groupOfOne(0);
        client.suspendProcesses(request -> request.autoScalingGroupName(name).scalingProcesses(process));

        client.setInstanceHealth(request -> request.instanceId(first).healthStatus("Unhealthy"));

        Instance kept = onlyInstance();
        assertEquals(first, kept.instanceId());
        assertEquals("Unhealthy", kept.healthStatus());
        assertEquals("InService", kept.lifecycleStateAsString());

        client.resumeProcesses(request -> request.autoScalingGroupName(name).scalingProcesses(process));
        assertReplaced(first);
    }

    @Test
    void theGracePeriodProtectsANewInstanceUnlessTheCallIgnoresIt() {
        String first = groupOfOne(3600);

        client.setInstanceHealth(request -> request.instanceId(first).healthStatus("Unhealthy"));
        Instance kept = onlyInstance();
        assertEquals(first, kept.instanceId());
        assertEquals("Healthy", kept.healthStatus());

        client.setInstanceHealth(request -> request.instanceId(first).healthStatus("Unhealthy")
                .shouldRespectGracePeriod(false));
        assertReplaced(first);
    }

    /** The ID of the one instance of a new group, which is in service. */
    private String groupOfOne(int gracePeriod) {
        client.createAutoScalingGroup(request -> request.autoScalingGroupName(name).launchConfigurationName(name)
                .minSize(1).maxSize(1).desiredCapacity(1).healthCheckGracePeriod(gracePeriod)
                .availabilityZones("us-east-1a"));
        Instance first = onlyInstance();
        assertEquals("InService", first.lifecycleStateAsString());
        return first.instanceId();
    }

    private void assertReplaced(String first) {
        Instance replacement = onlyInstance();
        assertNotEquals(first, replacement.instanceId());
        assertEquals("Healthy", replacement.healthStatus());
        assertEquals("InService", replacement.lifecycleStateAsString());
    }

    /** What the group holds after it has looked at its instances twice: once to end them, once to see the new ones run. */
    private Instance onlyInstance() {
        reconciler.reconcileAll();
        reconciler.reconcileAll();
        List<Instance> instances = client.describeAutoScalingGroups(request -> request.autoScalingGroupNames(name))
                .autoScalingGroups().getFirst().instances();
        assertEquals(1, instances.size());
        return instances.getFirst();
    }
}
