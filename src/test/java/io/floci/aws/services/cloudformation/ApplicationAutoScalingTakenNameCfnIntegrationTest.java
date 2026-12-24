package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.applicationautoscaling.model.ObjectNotFoundException;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableTarget;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingPolicy;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A scalable target or a scaling policy that is already there is not the stack's to take: a create, or
 * a move that names it, is refused and the one that was there is left as it was, whether the stack
 * rolls back or is deleted afterwards.
 */
@QuarkusTest
class ApplicationAutoScalingTakenNameCfnIntegrationTest {

    private static final String DIMENSION = "ecs:service:DesiredCount";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-aas-taken");

    private static final String TARGET_TEMPLATE = """
            {"Resources": {"Target": {"Type": "AWS::ApplicationAutoScaling::ScalableTarget", "Properties": {
              "ServiceNamespace": "ecs", "ResourceId": "%s", "ScalableDimension": "ecs:service:DesiredCount",
              "MinCapacity": 1, "MaxCapacity": 4}}}}
            """;

    private static final String POLICY_TEMPLATE = """
            {"Resources": {"Policy": {"Type": "AWS::ApplicationAutoScaling::ScalingPolicy", "Properties": {
              "PolicyName": "%s", "PolicyType": "TargetTrackingScaling", "ServiceNamespace": "ecs",
              "ResourceId": "%s", "ScalableDimension": "ecs:service:DesiredCount",
              "TargetTrackingScalingPolicyConfiguration": {"TargetValue": 60,
                "PredefinedMetricSpecification": {"PredefinedMetricType": "ECSServiceAverageCPUUtilization"}}}}}}
            """;

    private ApplicationAutoScalingClient scaling() {
        return stack.client(ApplicationAutoScalingClient.builder());
    }

    private CloudFormationClient cloudFormation() {
        return stack.client(CloudFormationClient.builder());
    }

    private void register(String resourceId) {
        scaling().registerScalableTarget(request -> request.serviceNamespace("ecs").resourceId(resourceId)
                .scalableDimension(DIMENSION).minCapacity(2).maxCapacity(9));
    }

    private List<ScalableTarget> targets(String resourceId) {
        return scaling().describeScalableTargets(request -> request.serviceNamespace("ecs")
                .resourceIds(resourceId).scalableDimension(DIMENSION)).scalableTargets();
    }

    private void deregister(String resourceId) {
        try {
            scaling().deregisterScalableTarget(request -> request.serviceNamespace("ecs").resourceId(resourceId)
                    .scalableDimension(DIMENSION));
        } catch (ObjectNotFoundException ignored) {
            // Already gone: the test has nothing left to clean up on this target.
        }
    }

    private String putPolicy(String resourceId, String policyName, double targetValue) {
        return scaling().putScalingPolicy(request -> request.policyName(policyName)
                .policyType("TargetTrackingScaling").serviceNamespace("ecs").resourceId(resourceId)
                .scalableDimension(DIMENSION).targetTrackingScalingPolicyConfiguration(config -> config
                        .targetValue(targetValue).predefinedMetricSpecification(metric -> metric
                                .predefinedMetricType("ECSServiceAverageCPUUtilization")))).policyARN();
    }

    private List<ScalingPolicy> policies(String resourceId, String policyName) {
        return scaling().describeScalingPolicies(request -> request.serviceNamespace("ecs")
                .resourceId(resourceId).scalableDimension(DIMENSION).policyNames(policyName)).scalingPolicies();
    }

    private void assertTargetUntouched(String resourceId) {
        List<ScalableTarget> found = targets(resourceId);
        assertEquals(1, found.size());
        assertEquals(2, found.getFirst().minCapacity());
        assertEquals(9, found.getFirst().maxCapacity());
    }

    private void assertPolicyUntouched(String resourceId, String policyName, String arn) {
        List<ScalingPolicy> found = policies(resourceId, policyName);
        assertEquals(1, found.size());
        assertEquals(arn, found.getFirst().policyARN());
        assertEquals(50.0, found.getFirst().targetTrackingScalingPolicyConfiguration().targetValue());
    }

    // Catches: a stack create that registers over a target that was there and counts it as its own.
    @Test
    void aCreateNamingARegisteredTargetIsRefusedAndTheTargetIsLeftAsItWas() {
        String resourceId = "service/taken-" + stack.name() + "/svc";
        register(resourceId);
        try {
            CfnStackWaits.createStack(cloudFormation(), stack.name(), TARGET_TEMPLATE.formatted(resourceId),
                    "ROLLBACK_COMPLETE");

            assertTrue(CfnStackWaits.failedResourceReason(stack.name()).contains("already exists"));
            assertTargetUntouched(resourceId);
            CfnStackWaits.deleteStack(cloudFormation(), stack.name());
            assertTargetUntouched(resourceId);
        } finally {
            deregister(resourceId);
        }
    }

    // Catches: a stack update that moves the target onto one that was there and counts it as its own.
    @Test
    void aMoveOntoARegisteredTargetIsRefusedAndBothTargetsAreLeftAsTheyWere() {
        String own = "service/own-" + stack.name() + "/svc";
        String taken = "service/taken-" + stack.name() + "/svc";
        register(taken);
        try {
            stack.create(TARGET_TEMPLATE.formatted(own));

            stack.update(TARGET_TEMPLATE.formatted(taken), "UPDATE_ROLLBACK_COMPLETE");

            assertTrue(CfnStackWaits.failedResourceReason(stack.name()).contains("already exists"));
            assertTargetUntouched(taken);
            assertEquals(1, targets(own).size());
            CfnStackWaits.deleteStack(cloudFormation(), stack.name());
            assertEquals(0, targets(own).size());
            assertTargetUntouched(taken);
        } finally {
            deregister(taken);
            deregister(own);
        }
    }

    // Catches: a stack create that writes over a policy that was there and counts it as its own.
    @Test
    void aCreateNamingAPolicyThatExistsIsRefusedAndThePolicyIsLeftAsItWas() {
        String resourceId = "service/taken-" + stack.name() + "/svc";
        String policyName = "taken-policy-" + stack.name();
        register(resourceId);
        try {
            String arn = putPolicy(resourceId, policyName, 50.0);

            CfnStackWaits.createStack(cloudFormation(), stack.name(), POLICY_TEMPLATE.formatted(policyName, resourceId),
                    "ROLLBACK_COMPLETE");

            assertTrue(CfnStackWaits.failedResourceReason(stack.name()).contains("already exists"));
            assertPolicyUntouched(resourceId, policyName, arn);
            CfnStackWaits.deleteStack(cloudFormation(), stack.name());
            assertPolicyUntouched(resourceId, policyName, arn);
        } finally {
            deregister(resourceId);
        }
    }

    // Catches: a stack update that renames the policy onto one that was there and counts it as its own.
    @Test
    void aMoveOntoAPolicyThatExistsIsRefusedAndBothPoliciesAreLeftAsTheyWere() {
        String resourceId = "service/taken-" + stack.name() + "/svc";
        String own = "own-policy-" + stack.name();
        String taken = "taken-policy-" + stack.name();
        register(resourceId);
        try {
            String takenArn = putPolicy(resourceId, taken, 50.0);
            stack.create(POLICY_TEMPLATE.formatted(own, resourceId));

            stack.update(POLICY_TEMPLATE.formatted(taken, resourceId), "UPDATE_ROLLBACK_COMPLETE");

            assertTrue(CfnStackWaits.failedResourceReason(stack.name()).contains("already exists"));
            assertPolicyUntouched(resourceId, taken, takenArn);
            assertEquals(1, policies(resourceId, own).size());
            CfnStackWaits.deleteStack(cloudFormation(), stack.name());
            assertEquals(0, policies(resourceId, own).size());
            assertPolicyUntouched(resourceId, taken, takenArn);
        } finally {
            deregister(resourceId);
        }
    }
}
