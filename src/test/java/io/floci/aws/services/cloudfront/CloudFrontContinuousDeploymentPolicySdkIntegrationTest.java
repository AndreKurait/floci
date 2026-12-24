package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.ContinuousDeploymentPolicyConfig;
import software.amazon.awssdk.services.cloudfront.model.CreateContinuousDeploymentPolicyResponse;
import software.amazon.awssdk.services.cloudfront.model.InvalidArgumentException;

import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A continuous deployment policy returns which requests it sends to the staging distribution. */
@QuarkusTest
class CloudFrontContinuousDeploymentPolicySdkIntegrationTest {

    private static final ContinuousDeploymentPolicyConfig WEIGHT = config(policy -> policy
            .trafficConfig(traffic -> traffic.type("SingleWeight").singleWeightConfig(weight -> weight.weight(0.15f)
                    .sessionStickinessConfig(sticky -> sticky.idleTTL(300).maximumTTL(600)))));
    private static final ContinuousDeploymentPolicyConfig HEADER = config(policy -> policy
            .trafficConfig(traffic -> traffic.type("SingleHeader")
                    .singleHeaderConfig(header -> header.header("aws-cf-cd-stage").value("a <&> b"))));

    @Test
    void theTrafficConfigurationIsKeptAndHeldToItsType() {
        try (CloudFrontClient client = AwsTestClients.create(CloudFrontClient.builder(), "test", Region.US_EAST_1)) {
            CreateContinuousDeploymentPolicyResponse created = client.createContinuousDeploymentPolicy(request ->
                    request.continuousDeploymentPolicyConfig(WEIGHT));
            String id = created.continuousDeploymentPolicy().id();
            assertEquals(WEIGHT, created.continuousDeploymentPolicy().continuousDeploymentPolicyConfig());
            assertEquals(WEIGHT, stored(client, id));
            String changed = client.updateContinuousDeploymentPolicy(request -> request.id(id)
                    .ifMatch(created.eTag()).continuousDeploymentPolicyConfig(HEADER)).eTag();
            assertEquals(HEADER, stored(client, id));

            ContinuousDeploymentPolicyConfig incomplete = config(policy -> policy
                    .trafficConfig(traffic -> traffic.type("SingleWeight")));
            assertThrows(InvalidArgumentException.class, () -> client.createContinuousDeploymentPolicy(request ->
                    request.continuousDeploymentPolicyConfig(incomplete)));
            assertThrows(InvalidArgumentException.class, () -> client.updateContinuousDeploymentPolicy(request ->
                    request.id(id).ifMatch(changed).continuousDeploymentPolicyConfig(incomplete)));
            assertEquals(HEADER, stored(client, id));
            client.deleteContinuousDeploymentPolicy(request -> request.id(id).ifMatch(changed));
        }
    }

    private static ContinuousDeploymentPolicyConfig stored(CloudFrontClient client, String id) {
        return client.getContinuousDeploymentPolicy(request -> request.id(id)).continuousDeploymentPolicy()
                .continuousDeploymentPolicyConfig();
    }

    private static ContinuousDeploymentPolicyConfig config(
            Consumer<ContinuousDeploymentPolicyConfig.Builder> traffic) {
        ContinuousDeploymentPolicyConfig.Builder policy = ContinuousDeploymentPolicyConfig.builder().enabled(true)
                .stagingDistributionDnsNames(names -> names.quantity(1).items("staging.cloudfront.net"));
        traffic.accept(policy);
        return policy.build();
    }
}
