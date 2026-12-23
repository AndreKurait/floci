package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalingPolicy;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a failed update of an {@code AWS::ApplicationAutoScaling::ScalingPolicy} leaves behind, read
 * back through the AWS SDK: a later resource fails the update after the policy took another target
 * value and cooldown, and the rollback gives back what the previous template declared.
 */
@QuarkusTest
class ApplicationAutoScalingPolicyRollbackCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-aas-policy-rollback");

    // Catches: a target tracking policy whose update raised the target value and the scale-in cooldown kept
    // both after the rollback, so the service scaled to the failed update's thresholds.
    @Test
    void aLaterFailureGivesTheTargetTrackingPolicyItsPreviousTargetAndCooldown() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String resourceId = "service/cfn-rb-cluster-" + suffix + "/svc";
        stack.create(template(suffix, 60, 120, ""));

        stack.update(template(suffix, 85, 300, CfnStackWaits.failingResourceAfter("Policy")),
                "UPDATE_ROLLBACK_COMPLETE");

        ScalingPolicy restored = stack.client(ApplicationAutoScalingClient.builder())
                .describeScalingPolicies(request -> request.serviceNamespace("ecs").resourceId(resourceId))
                .scalingPolicies().getFirst();
        assertEquals(60.0, restored.targetTrackingScalingPolicyConfiguration().targetValue());
        assertEquals(120, restored.targetTrackingScalingPolicyConfiguration().scaleInCooldown());
    }

    private static String template(String suffix, int targetValue, int scaleInCooldown, String failing) {
        return """
                {
                  "Resources": {
                    "Target": {
                      "Type": "AWS::ApplicationAutoScaling::ScalableTarget",
                      "Properties": {
                        "ServiceNamespace": "ecs",
                        "ResourceId": "service/cfn-rb-cluster-%s/svc",
                        "ScalableDimension": "ecs:service:DesiredCount",
                        "MinCapacity": 1,
                        "MaxCapacity": 4
                      }
                    },
                    "Policy": {
                      "Type": "AWS::ApplicationAutoScaling::ScalingPolicy",
                      "Properties": {
                        "PolicyName": "cfn-rb-policy-%s",
                        "PolicyType": "TargetTrackingScaling",
                        "ScalingTargetId": {"Ref": "Target"},
                        "TargetTrackingScalingPolicyConfiguration": {
                          "TargetValue": %d,
                          "ScaleInCooldown": %d,
                          "PredefinedMetricSpecification": {
                            "PredefinedMetricType": "ECSServiceAverageCPUUtilization"
                          }
                        }
                      }
                    }%s
                  }
                }
                """.formatted(suffix, suffix, targetValue, scaleInCooldown, failing);
    }
}
