package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.WarmPoolConfiguration;
import software.amazon.awssdk.services.autoscaling.model.WarmPoolState;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An {@code AWS::AutoScaling::WarmPool} through the AWS SDK. */
@QuarkusTest
class CloudFormationAutoScalingWarmPoolIntegrationTest {

    private static final String FULL = "\"MaxGroupPreparedCapacity\": 4, \"MinSize\": \"1\","
            + "\"PoolState\": \"Running\", \"InstanceReusePolicy\": {\"ReuseOnScaleIn\": true}";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-warm-pool");

    @Test
    void aPoolIsMadeChangedMovedAndRemovedWithTheStack() {
        String first = stack.name() + "-First";
        assertEquals(first, output(stack.create(template(pool("Pool", "First", FULL))), "Name"));
        assertFull(pool(first));

        stack.update(template(pool("Pool", "First", "\"MinSize\": 2") + CfnStackWaits.failingResourceAfter("Pool")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertFull(pool(first));

        stack.update(template(pool("Pool", "First", "\"MinSize\": 2")), "UPDATE_COMPLETE");
        WarmPoolConfiguration updated = pool(first);
        assertEquals(2, updated.minSize());
        assertNull(updated.maxGroupPreparedCapacity(), "a dropped setting goes back to its default");
        assertEquals(WarmPoolState.STOPPED, updated.poolState());
        assertFalse(updated.instanceReusePolicy().reuseOnScaleIn());

        stack.update(template(pool("Pool", "Second", FULL)), "UPDATE_COMPLETE");
        assertNull(pool(first));
        assertFull(pool(stack.name() + "-Second"));
    }

    @Test
    void aPoolOfAnotherResourceIsNotTakenOver() {
        stack.create(template(pool("Pool", "First", FULL)));

        stack.update(template(pool("Pool", "First", FULL) + "," + pool("Other", "First", "\"MinSize\": 0")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("already exists"));
        assertFull(pool(stack.name() + "-First"));
    }

    private static void assertFull(WarmPoolConfiguration pool) {
        assertEquals(4, pool.maxGroupPreparedCapacity());
        assertEquals(1, pool.minSize());
        assertEquals(WarmPoolState.RUNNING, pool.poolState());
        assertTrue(pool.instanceReusePolicy().reuseOnScaleIn());
    }

    private static String pool(String logicalId, String group, String properties) {
        return """
                "%s": {"Type": "AWS::AutoScaling::WarmPool", "Properties": {
                  "AutoScalingGroupName": {"Ref": "%s"}, %s}}""".formatted(logicalId, group, properties);
    }

    private String template(String pools) {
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
                    %2$s},
                 "Outputs": {"Name": {"Value": {"Ref": "Pool"}}}}
                """.formatted(stack.name(), pools);
    }

    private WarmPoolConfiguration pool(String group) {
        return stack.client(AutoScalingClient.builder())
                .describeWarmPool(request -> request.autoScalingGroupName(group)).warmPoolConfiguration();
    }
}
