package io.floci.aws.services.cloudformation;

import io.floci.aws.services.autoscaling.DeletedGroups;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.LifecycleHook;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A lifecycle hook that is already on a group is not the stack's to take: a create that names it is refused
 * and the hook is left as it was, whether the stack rolls back or is deleted afterwards. The same name on
 * another group is another hook.
 */
@QuarkusTest
class AutoScalingLifecycleHookTakenNameCfnIntegrationTest {

    private static final String HOOK = "taken-hook";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-lch-taken");

    private static final String TEMPLATE = """
            {"Resources": {"Hook": {"Type": "AWS::AutoScaling::LifecycleHook", "Properties": {
              "AutoScalingGroupName": "%s", "LifecycleHookName": "taken-hook",
              "LifecycleTransition": "autoscaling:EC2_INSTANCE_TERMINATING",
              "HeartbeatTimeout": 300, "DefaultResult": "ABANDON"}}}}
            """;

    private AutoScalingClient groups() {
        return stack.client(AutoScalingClient.builder());
    }

    private CloudFormationClient cloudFormation() {
        return stack.client(CloudFormationClient.builder());
    }

    private String createGroup(String suffix) {
        String name = "lch-" + suffix + "-" + stack.name();
        groups().createLaunchConfiguration(request -> request.launchConfigurationName(name)
                .imageId("ami-11111111").instanceType("t3.micro"));
        groups().createAutoScalingGroup(request -> request.autoScalingGroupName(name)
                .launchConfigurationName(name).minSize(0).maxSize(0).desiredCapacity(0)
                .availabilityZones("us-east-1a"));
        return name;
    }

    private void dropGroup(String name) {
        groups().deleteAutoScalingGroup(request -> request.autoScalingGroupName(name).forceDelete(true));
        DeletedGroups.onceGone(() ->
                groups().deleteLaunchConfiguration(request -> request.launchConfigurationName(name)));
    }

    private void putHook(String group) {
        groups().putLifecycleHook(request -> request.autoScalingGroupName(group).lifecycleHookName(HOOK)
                .lifecycleTransition("autoscaling:EC2_INSTANCE_LAUNCHING").heartbeatTimeout(120)
                .defaultResult("CONTINUE"));
    }

    private void assertHookUntouched(String group) {
        List<LifecycleHook> found = groups().describeLifecycleHooks(request -> request
                .autoScalingGroupName(group).lifecycleHookNames(HOOK)).lifecycleHooks();
        assertEquals(1, found.size());
        assertEquals("autoscaling:EC2_INSTANCE_LAUNCHING", found.getFirst().lifecycleTransition());
        assertEquals(120, found.getFirst().heartbeatTimeout());
        assertEquals("CONTINUE", found.getFirst().defaultResult());
    }

    // Catches: a stack create that puts over a hook that was there and counts it as its own.
    @Test
    void aCreateNamingAHookOnTheGroupIsRefusedAndTheHookIsLeftAsItWas() {
        String group = createGroup("a");
        try {
            putHook(group);

            CfnStackWaits.createStack(cloudFormation(), stack.name(), TEMPLATE.formatted(group),
                    "ROLLBACK_COMPLETE");

            assertTrue(CfnStackWaits.failedResourceReason(stack.name()).contains("already exists"));
            assertHookUntouched(group);
            CfnStackWaits.deleteStack(cloudFormation(), stack.name());
            assertHookUntouched(group);
        } finally {
            dropGroup(group);
        }
    }

    // Catches: a refusal keyed on the name alone, which would also refuse the same name on another group.
    @Test
    void theSameNameOnAnotherGroupIsCreatedAndTheOtherGroupsHookIsLeftAlone() {
        String taken = createGroup("t");
        String free = createGroup("f");
        try {
            putHook(taken);

            stack.create(TEMPLATE.formatted(free));
            assertEquals(1, groups().describeLifecycleHooks(request -> request.autoScalingGroupName(free)
                    .lifecycleHookNames(HOOK)).lifecycleHooks().size());

            CfnStackWaits.deleteStack(cloudFormation(), stack.name());
            assertEquals(0, groups().describeLifecycleHooks(request -> request.autoScalingGroupName(free)
                    .lifecycleHookNames(HOOK)).lifecycleHooks().size());
            assertHookUntouched(taken);
        } finally {
            dropGroup(taken);
            dropGroup(free);
        }
    }
}
