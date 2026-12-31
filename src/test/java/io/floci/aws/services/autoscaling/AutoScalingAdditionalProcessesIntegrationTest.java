package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.SuspendedProcess;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Processes beside the nine, which {@code floci.services.autoscaling.additional-scaling-processes} names. */
@QuarkusTest
@TestProfile(AutoScalingAdditionalProcessesIntegrationTest.Profile.class)
class AutoScalingAdditionalProcessesIntegrationTest {

    private final String name = "processes-" + UUID.randomUUID().toString().substring(0, 12);

    @Test
    void aNamedProcessIsSuspendedDescribedAndResumedLikeTheNine() {
        try (AutoScalingClient scaling =
                     AwsTestClients.create(AutoScalingClient.builder(), "000000000000", Region.US_EAST_1)) {
            scaling.createLaunchConfiguration(request -> request.launchConfigurationName(name)
                    .imageId("ami-12345678").instanceType("t3.micro"));
            scaling.createAutoScalingGroup(request -> request.autoScalingGroupName(name).launchConfigurationName(name)
                    .minSize(0).maxSize(1).desiredCapacity(0).availabilityZones("us-east-1a"));

            scaling.suspendProcesses(request -> request.autoScalingGroupName(name)
                    .scalingProcesses("Rehearse", "Launch", "Harvest"));
            assertEquals(List.of("Rehearse", "Launch", "Harvest"), suspended(scaling));
            scaling.resumeProcesses(request -> request.autoScalingGroupName(name)
                    .scalingProcesses("Rehearse", "Launch"));
            assertEquals(List.of("Harvest"), suspended(scaling));
            scaling.resumeProcesses(request -> request.autoScalingGroupName(name));
            assertEquals(List.of(), suspended(scaling));

            // No name means the nine alone, and any other name is refused as without the setting.
            scaling.suspendProcesses(request -> request.autoScalingGroupName(name));
            assertEquals(AutoScalingService.ALL_SCALING_PROCESSES, suspended(scaling));
            assertAwsError("ValidationError", 400, "Request contained illegal suspendable process names: [rehearse]"
                            + ".Valid names are :[AZRebalance, AddToLoadBalancer, AlarmNotification, HealthCheck, "
                            + "InstanceRefresh, Launch, ReplaceUnhealthy, ScheduledActions, Terminate].",
                    () -> scaling.suspendProcesses(request -> request.autoScalingGroupName(name)
                            .scalingProcesses("Rehearse", "rehearse")));
            // The setting's blank entry names nothing.
            assertAwsError("ValidationError", 400, "Request contained illegal suspendable process names: []"
                            + ".Valid names are :[AZRebalance, AddToLoadBalancer, AlarmNotification, HealthCheck, "
                            + "InstanceRefresh, Launch, ReplaceUnhealthy, ScheduledActions, Terminate].",
                    () -> scaling.suspendProcesses(request -> request.autoScalingGroupName(name)
                            .scalingProcesses("")));

            scaling.deleteAutoScalingGroup(request -> request.autoScalingGroupName(name).forceDelete(true));
            DeletedGroups.onceGone(() ->
                    scaling.deleteLaunchConfiguration(request -> request.launchConfigurationName(name)));
        }
    }

    private List<String> suspended(AutoScalingClient scaling) {
        return scaling.describeAutoScalingGroups(request -> request.autoScalingGroupNames(name)).autoScalingGroups()
                .getFirst().suspendedProcesses().stream().map(SuspendedProcess::processName).toList();
    }

    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.autoscaling.additional-scaling-processes", "Rehearse, , Harvest");
        }
    }
}
