package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.ScheduledUpdateGroupAction;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** An {@code AWS::AutoScaling::ScheduledAction} through the AWS SDK. */
@QuarkusTest
class CloudFormationAutoScalingScheduledActionIntegrationTest {

    private static final String BEFORE = "\"MinSize\":\"5\",\"MaxSize\":\"10\",\"Recurrence\":\"0 7 * * *\","
            + "\"TimeZone\":\"Pacific/Tahiti\"";
    private static final String AFTER = "\"MinSize\":1,\"DesiredCapacity\":2,\"Recurrence\":\"0 19 * * *\","
            + "\"StartTime\":\"2031-06-01T00:00:00Z\"";

    private final String stackName = "cfn-scheduled-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private AutoScalingClient autoScaling;
    private boolean stackLive = true;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        autoScaling = AwsTestClients.create(AutoScalingClient.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void closeClients() {
        try {
            if (stackLive) {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
        } finally {
            autoScaling.close();
            cfn.close();
        }
    }

    @Test
    void anActionIsMadeChangedAndRemovedWithTheStack() {
        Stack stack = CfnStackWaits.createStack(cfn, stackName, template("First", BEFORE, ""), "CREATE_COMPLETE");
        String name = CfnStackWaits.output(stack, "Name");
        assertThat(name, startsWith(stackName + "-Action-"));
        assertEquals(name, CfnStackWaits.output(stack, "Attribute"));
        assertBefore(action(name));

        CfnStackWaits.updateStack(cfn, stackName, template("First", AFTER,
                CfnStackWaits.failingResourceAfter("Action")), "UPDATE_ROLLBACK_COMPLETE");
        assertBefore(action(name));

        CfnStackWaits.updateStack(cfn, stackName, template("First", AFTER, ""), "UPDATE_COMPLETE");
        ScheduledUpdateGroupAction updated = action(name);
        assertEquals(1, updated.minSize());
        assertEquals(10, updated.maxSize(), "a dropped size is kept");
        assertEquals(2, updated.desiredCapacity());
        assertEquals("0 19 * * *", updated.recurrence());
        assertEquals(Instant.parse("2031-06-01T00:00:00Z"), updated.startTime());
        assertNull(updated.timeZone(), "without a time zone it is UTC");

        CfnStackWaits.deleteStack(cfn, stackName);
        stackLive = false;
        assertEquals(List.of(), actions(name));
    }

    @Test
    void anotherGroupGetsItsOwnActionAndTheEarlierGoesWhenTheUpdateCommits() {
        String name = CfnStackWaits.output(CfnStackWaits.createStack(cfn, stackName, template("First", BEFORE, ""),
                "CREATE_COMPLETE"), "Name");

        CfnStackWaits.updateStack(cfn, stackName, template("Second", BEFORE,
                CfnStackWaits.failingResourceAfter("Action")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(stackName + "-First", action(name).autoScalingGroupName());
        assertEquals(List.of(), actionsOf(stackName + "-Second"));

        String replacement = CfnStackWaits.output(CfnStackWaits.updateStack(cfn, stackName,
                template("Second", BEFORE, ""), "UPDATE_COMPLETE"), "Name");
        assertNotEquals(name, replacement);
        assertEquals(stackName + "-Second", action(replacement).autoScalingGroupName());
        assertEquals(List.of(), actions(name));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "'\"Recurrence\":\"0 7 * * *\"' | At least one of MinSize, MaxSize and DesiredCapacity",
        "'\"MinSize\":1,\"StartTime\":\"tomorrow\"' | StartTime 'tomorrow' is not a valid"})
    void anActionThatSaysTooLittleIsNotMade(String properties, String reason) {
        CfnStackWaits.createStack(cfn, stackName, template("First", properties, ""), "ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stackName), containsString(reason));
        assertEquals(List.of(), actionsOf(stackName + "-First"));
    }

    private static void assertBefore(ScheduledUpdateGroupAction action) {
        assertEquals(5, action.minSize());
        assertEquals(10, action.maxSize());
        assertNull(action.desiredCapacity());
        assertEquals("0 7 * * *", action.recurrence());
        assertEquals("Pacific/Tahiti", action.timeZone());
        assertNull(action.startTime());
    }

    private String template(String group, String properties, String more) {
        return """
                {"Resources": {
                    "Launch": {"Type": "AWS::AutoScaling::LaunchConfiguration", "Properties": {
                        "ImageId": "ami-11111111", "InstanceType": "t3.micro"}},
                    "First": {"Type": "AWS::AutoScaling::AutoScalingGroup", "Properties": {
                        "AutoScalingGroupName": "%1$s-First", "LaunchConfigurationName": {"Ref": "Launch"},
                        "MinSize": "0", "MaxSize": "0", "AvailabilityZones": ["us-east-1a"]}},
                    "Second": {"Type": "AWS::AutoScaling::AutoScalingGroup", "Properties": {
                        "AutoScalingGroupName": "%1$s-Second", "LaunchConfigurationName": {"Ref": "Launch"},
                        "MinSize": "0", "MaxSize": "0", "AvailabilityZones": ["us-east-1a"]}},
                    "Action": {"Type": "AWS::AutoScaling::ScheduledAction", "Properties": {
                        "AutoScalingGroupName": {"Ref": "%2$s"}, %3$s}}%4$s},
                 "Outputs": {
                    "Name": {"Value": {"Ref": "Action"}},
                    "Attribute": {"Value": {"Fn::GetAtt": ["Action", "ScheduledActionName"]}}}}
                """.formatted(stackName, group, properties, more);
    }

    private ScheduledUpdateGroupAction action(String name) {
        return actions(name).getFirst();
    }

    private List<ScheduledUpdateGroupAction> actions(String name) {
        return autoScaling.describeScheduledActions(request -> request.scheduledActionNames(name))
                .scheduledUpdateGroupActions();
    }

    private List<ScheduledUpdateGroupAction> actionsOf(String group) {
        return autoScaling.describeScheduledActions(request -> request.autoScalingGroupName(group))
                .scheduledUpdateGroupActions();
    }
}
