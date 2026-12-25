package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.LifecycleHook;
import software.amazon.awssdk.services.autoscaling.model.ScalingPolicy;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A lifecycle hook with another name or group, and a scaling policy with another group, is replaced. */
@QuarkusTest
class CloudFormationAutoScalingReplacementIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-asg-replace");

    @Test
    void anotherNameReplacesTheHook() {
        String group = CfnStackWaits.output(stack.create(template("Left", "drain", "")), "LeftName");

        stack.update(template("Left", "drain-2", CfnStackWaits.failingResourceAfter("Hook")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of("drain"), hooks(group));

        Stack updated = stack.update(template("Left", "drain-2", ""), "UPDATE_COMPLETE");
        assertEquals(List.of("drain-2"), hooks(group));
        assertEquals("drain-2", CfnStackWaits.output(updated, "Hook"));
    }

    @Test
    void anotherGroupReplacesTheHookAndThePolicy() {
        Stack created = stack.create(template("Left", "drain", ""));
        String left = CfnStackWaits.output(created, "LeftName");
        String right = CfnStackWaits.output(created, "RightName");
        String arn = CfnStackWaits.output(created, "Policy");
        assertEquals(List.of(arn), policies(left));

        stack.update(template("Right", "drain-2", CfnStackWaits.failingResourceAfter("Policy")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(arn), policies(left));
        assertEquals(List.of(), policies(right));
        assertEquals(List.of("drain"), hooks(left));
        assertEquals(List.of(), hooks(right));

        Stack updated = stack.update(template("Right", "drain-2", ""), "UPDATE_COMPLETE");
        String moved = CfnStackWaits.output(updated, "Policy");
        assertNotEquals(arn, moved);
        assertEquals(List.of(moved), policies(right));
        assertEquals(List.of(), policies(left));
        assertEquals(List.of("drain-2"), hooks(right));
        assertEquals(List.of(), hooks(left));
    }

    private List<String> hooks(String group) {
        return stack.client(AutoScalingClient.builder())
                .describeLifecycleHooks(request -> request.autoScalingGroupName(group)).lifecycleHooks().stream()
                .map(LifecycleHook::lifecycleHookName).toList();
    }

    private List<String> policies(String group) {
        return stack.client(AutoScalingClient.builder())
                .describePolicies(request -> request.autoScalingGroupName(group)).scalingPolicies().stream()
                .map(ScalingPolicy::policyARN).toList();
    }

    private static String template(String group, String hook, String later) {
        String asg = """
                {"Type": "AWS::AutoScaling::AutoScalingGroup", "Properties": {"MinSize": "0", "MaxSize": "0",
                    "AvailabilityZones": ["us-east-1a"], "LaunchConfigurationName": {"Ref": "Lc"}}}""";
        return """
                {"Resources": {
                    "Lc": {"Type": "AWS::AutoScaling::LaunchConfiguration",
                        "Properties": {"ImageId": "ami-11111111", "InstanceType": "t3.micro"}},
                    "Left": %1$s, "Right": %1$s,
                    "Hook": {"Type": "AWS::AutoScaling::LifecycleHook", "Properties": {
                        "AutoScalingGroupName": {"Ref": "%2$s"}, "LifecycleHookName": "%3$s",
                        "LifecycleTransition": "autoscaling:EC2_INSTANCE_TERMINATING"}},
                    "Policy": {"Type": "AWS::AutoScaling::ScalingPolicy", "Properties": {
                        "AutoScalingGroupName": {"Ref": "%2$s"}, "AdjustmentType": "ChangeInCapacity",
                        "ScalingAdjustment": 1}}%4$s},
                 "Outputs": {"LeftName": {"Value": {"Ref": "Left"}}, "RightName": {"Value": {"Ref": "Right"}},
                    "Hook": {"Value": {"Ref": "Hook"}}, "Policy": {"Value": {"Ref": "Policy"}}}}
                """.formatted(asg, group, hook, later);
    }
}
