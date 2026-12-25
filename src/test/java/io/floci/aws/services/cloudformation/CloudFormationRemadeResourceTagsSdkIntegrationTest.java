package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.applicationautoscaling.ApplicationAutoScalingClient;
import software.amazon.awssdk.services.applicationautoscaling.model.ScalableTarget;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update that makes a resource anew gives it the tags of the template, though they did not change: as the
 * replacement under a new name, and under the same name after the resource was deleted outside the stack.
 */
@QuarkusTest
class CloudFormationRemadeResourceTagsSdkIntegrationTest {

    private static final String TAGS = "\"Tags\": [{\"Key\": \"team\", \"Value\": \"kept\"}]";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-remade-tags");

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aScalableTargetMadeAnewHasItsTags(boolean moved) {
        String resourceId = "service/" + stack.name() + "/web";
        String next = moved ? resourceId + "-next" : resourceId;
        ApplicationAutoScalingClient scaling = stack.client(ApplicationAutoScalingClient.builder());
        stack.create(scalableTarget(resourceId, 4));
        if (!moved) {
            scaling.deregisterScalableTarget(request -> request.serviceNamespace("ecs").resourceId(resourceId)
                    .scalableDimension("ecs:service:DesiredCount"));
        }

        stack.update(scalableTarget(next, 5), "UPDATE_COMPLETE");

        ScalableTarget made = scaling.describeScalableTargets(request -> request.serviceNamespace("ecs")
                .resourceIds(next)).scalableTargets().getFirst();
        assertEquals(5, made.maxCapacity());
        assertEquals(Map.of("team", "kept"), scaling.listTagsForResource(
                request -> request.resourceARN(made.scalableTargetARN())).tags());
    }

    private static String scalableTarget(String resourceId, int max) {
        return """
                {"Resources": {"R": {"Type": "AWS::ApplicationAutoScaling::ScalableTarget", "Properties": {
                  "ServiceNamespace": "ecs", "ResourceId": "%s", "ScalableDimension": "ecs:service:DesiredCount",
                  "MinCapacity": 1, "MaxCapacity": %d, %s}}}}
                """.formatted(resourceId, max, TAGS);
    }
}
