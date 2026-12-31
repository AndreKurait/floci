package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingGroup;
import software.amazon.awssdk.services.autoscaling.model.SuspendedProcess;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** The sizes and processes of a group that AWS's evaluation suite records as refused, each with AWS's words. */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AutoScalingGroupSizesIntegrationTest {

    private static final String VALID_PROCESSES = ".Valid names are :[AZRebalance, AddToLoadBalancer, "
            + "AlarmNotification, HealthCheck, InstanceRefresh, Launch, ReplaceUnhealthy, ScheduledActions, "
            + "Terminate].";

    private final String name = "sizes-" + UUID.randomUUID().toString().substring(0, 12);
    private AutoScalingClient scaling;

    @BeforeAll
    void createGroup() {
        scaling = AwsTestClients.create(AutoScalingClient.builder(), "000000000000", Region.US_EAST_1);
        scaling.createLaunchConfiguration(request -> request.launchConfigurationName(name)
                .imageId("ami-12345678").instanceType("t3.micro"));
        create(name, 0, 2, 0);
    }

    @AfterAll
    void deleteGroup() {
        scaling.deleteAutoScalingGroup(request -> request.autoScalingGroupName(name).forceDelete(true));
        DeletedGroups.onceGone(() ->
                scaling.deleteLaunchConfiguration(request -> request.launchConfigurationName(name)));
        scaling.close();
    }

    @Test
    void aGroupIsNotCreatedWithSizesThatExcludeEachOther() {
        String other = name + "-other";
        refused("Max bound, 1, must be greater than or equal to min bound, 3", () -> create(other, 3, 1, null));
        refused("Min bound, -1, must be non-negative", () -> create(other, -1, 1, null));
        refused("Desired capacity:2 must be between the specified min size:0 and max size:1",
                () -> create(other, 0, 1, 2));
        refused("Desired capacity:0 must be between the specified min size:1 and max size:2",
                () -> create(other, 1, 2, 0));
        assertEquals(List.of(), scaling.describeAutoScalingGroups(request -> request.autoScalingGroupNames(other))
                .autoScalingGroups());
    }

    @Test
    void anUpdateIsMeasuredAgainstTheSizesTheGroupWouldHave() {
        refused("Max bound, 2, must be greater than or equal to min bound, 3", () -> scaling.updateAutoScalingGroup(
                request -> request.autoScalingGroupName(name).minSize(3)));
        refused("Min bound, -1, must be non-negative", () -> scaling.updateAutoScalingGroup(
                request -> request.autoScalingGroupName(name).minSize(-1)));
        refused("Desired capacity:3 must be between the specified min size:0 and max size:2",
                () -> scaling.updateAutoScalingGroup(
                        request -> request.autoScalingGroupName(name).desiredCapacity(3).defaultCooldown(7)));
        assertSizes(0, 2, 0);
        assertEquals(300, group().defaultCooldown());
    }

    @Test
    void aDesiredCapacityOutsideTheLimitsNamesTheOneItBreaks() {
        refused("New SetDesiredCapacity value 3 is above max value 2 for the AutoScalingGroup.",
                () -> scaling.setDesiredCapacity(request -> request.autoScalingGroupName(name).desiredCapacity(3)));
        refused("New SetDesiredCapacity value -1 is below min value 0 for the AutoScalingGroup.",
                () -> scaling.setDesiredCapacity(request -> request.autoScalingGroupName(name).desiredCapacity(-1)));
        assertSizes(0, 2, 0);
    }

    @Test
    void aProcessThatIsNoneIsNeitherSuspendedNorResumed() {
        refused("Request contained illegal suspendable process names: [launch]" + VALID_PROCESSES,
                () -> scaling.suspendProcesses(request -> request.autoScalingGroupName(name)
                        .scalingProcesses("launch", "Terminate")));
        refused("Request contained illegal suspendable process names: [Lunch, Dinner]" + VALID_PROCESSES,
                () -> scaling.resumeProcesses(request -> request.autoScalingGroupName(name)
                        .scalingProcesses("Lunch", "Dinner")));
        assertEquals(List.of(), group().suspendedProcesses());

        scaling.suspendProcesses(request -> request.autoScalingGroupName(name).scalingProcesses("InstanceRefresh"));
        assertEquals(List.of("InstanceRefresh"),
                group().suspendedProcesses().stream().map(SuspendedProcess::processName).toList());
        scaling.resumeProcesses(request -> request.autoScalingGroupName(name));
        assertEquals(List.of(), group().suspendedProcesses());
    }

    private void create(String group, int min, int max, Integer desired) {
        scaling.createAutoScalingGroup(request -> request.autoScalingGroupName(group).launchConfigurationName(name)
                .minSize(min).maxSize(max).desiredCapacity(desired).availabilityZones("us-east-1a"));
    }

    private AutoScalingGroup group() {
        return scaling.describeAutoScalingGroups(request -> request.autoScalingGroupNames(name))
                .autoScalingGroups().getFirst();
    }

    private void assertSizes(int min, int max, int desired) {
        AutoScalingGroup group = group();
        assertEquals(List.of(min, max, desired), List.of(group.minSize(), group.maxSize(), group.desiredCapacity()));
    }

    private static void refused(String message, Runnable call) {
        assertAwsError("ValidationError", 400, message, call::run);
    }
}
