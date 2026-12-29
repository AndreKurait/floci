package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.DistributionConfig;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionConfigResponse;
import software.amazon.awssdk.services.cloudfront.model.ViewerMtlsMode;

import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a distribution checks its viewers' certificates with, a trust store and a connection function, has to exist.
 * Both messages are recorded for the calls on the resources themselves; CreateDistribution and UpdateDistribution list
 * their code, {@code EntityNotFound} ("The entity was not found.").
 */
@QuarkusTest
class CloudFrontViewerMtlsIntegrationTest {

    private static final String NO_TRUST_STORE = "The specified trust store does not exist.";
    private static final String NO_FUNCTION = "The specified connection function does not exist.";
    private static final Consumer<DistributionConfig.Builder> TRUST_STORE = config -> config.viewerMtlsConfig(m -> m
            .mode(ViewerMtlsMode.REQUIRED).trustStoreConfig(t -> t.trustStoreId("ts_2ZxKcMbG0jYwQ4nEr8sVtLpHd1a")
                    .advertiseTrustStoreCaNames(false).ignoreCertificateExpiry(false)));
    private static final Consumer<DistributionConfig.Builder> FUNCTION = config -> config
            .connectionFunctionAssociation(f -> f.id("cf_2ZxKcMbG0jYwQ4nEr8sVtLpHd1a"));

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private CloudFrontClient client;

    @BeforeEach
    void openClient() {
        client = AwsTestClients.create(CloudFrontClient.builder(), "test", Region.US_EAST_1);
        cleanup.register(client::close);
    }

    @Test
    void aDistributionIsNotCreatedWithATrustStoreOrFunctionThatDoesNotExist() {
        assertAwsError("EntityNotFound", 404, NO_TRUST_STORE, () -> create(TRUST_STORE));
        assertAwsError("EntityNotFound", 404, NO_FUNCTION, () -> create(FUNCTION));
        assertAwsError("EntityNotFound", 404, NO_TRUST_STORE, () -> client.createDistributionWithTags(r -> r
                .distributionConfigWithTags(d -> d.distributionConfig(config(TRUST_STORE))
                        .tags(t -> t.items(tag -> tag.key("team").value("orders"))))));
    }

    @Test
    void anUpdateThatNamesOneChangesNothing() {
        String id = create(config -> { });
        GetDistributionConfigResponse before = client.getDistributionConfig(r -> r.id(id));

        assertAwsError("EntityNotFound", 404, NO_TRUST_STORE, () -> client.updateDistribution(r -> r.id(id)
                .ifMatch(before.eTag()).distributionConfig(before.distributionConfig().copy(c -> TRUST_STORE.accept(
                        c.comment("changed"))))));
        assertAwsError("EntityNotFound", 404, NO_FUNCTION, () -> client.updateDistribution(r -> r.id(id)
                .ifMatch(before.eTag()).distributionConfig(before.distributionConfig().copy(FUNCTION))));

        GetDistributionConfigResponse after = client.getDistributionConfig(r -> r.id(id));
        assertEquals(before.eTag(), after.eTag());
        assertEquals(before.distributionConfig(), after.distributionConfig());
    }

    @Test
    void aStacksDistributionFailsWithThem() {
        assertStackFails("""
                "ViewerMtlsConfig":{"TrustStoreConfig":{"TrustStoreId":{"Ref":"Id"}}}""", NO_TRUST_STORE);
        assertStackFails("""
                "ConnectionFunctionAssociation":{"Id":{"Ref":"Id"}}""", NO_FUNCTION);
    }

    private void assertStackFails(String member, String message) {
        String stack = "viewer-mtls-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test",
                Region.US_EAST_1)) {
            cfn.createStack(r -> r.stackName(stack).templateBody("""
                    {"Parameters":{"Id":{"Type":"String","Default":"missing"}},
                     "Resources":{"Distribution":{"Type":"AWS::CloudFront::Distribution","Properties":{
                       "DistributionConfig":{"Enabled":true,"Comment":"orders",
                         "Origins":[{"Id":"origin","DomainName":"origin.example.test",
                           "CustomOriginConfig":{"OriginProtocolPolicy":"https-only"}}],
                         "DefaultCacheBehavior":{"TargetOriginId":"origin","ViewerProtocolPolicy":"https-only"},
                         %s}}}}}""".formatted(member)));
            assertEquals("ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(cfn, stack).stackStatusAsString());
            String reason = CfnStackWaits.failedResourceReason(stack);
            assertTrue(reason.contains(message), reason);
            CfnStackWaits.deleteStack(cfn, stack);
        }
    }

    private String create(Consumer<DistributionConfig.Builder> change) {
        String id = client.createDistribution(r -> r.distributionConfig(config(change))).distribution().id();
        cleanup.register(() -> client.deleteDistribution(r -> r.id(id)
                .ifMatch(client.getDistributionConfig(g -> g.id(id)).eTag())));
        return id;
    }

    private static DistributionConfig config(Consumer<DistributionConfig.Builder> change) {
        return DistributionConfig.builder().callerReference(UUID.randomUUID().toString()).comment("orders")
                .enabled(false)
                .origins(o -> o.quantity(1).items(i -> i.id("origin").domainName("origin.example.test")
                        .customOriginConfig(c -> c.httpPort(80).httpsPort(443).originProtocolPolicy("https-only"))))
                .defaultCacheBehavior(b -> b.targetOriginId("origin").viewerProtocolPolicy("https-only")
                        .cachePolicyId("4135ea2d-6df8-44a3-9df3-4b5a84be39ad"))
                .applyMutation(change).build();
    }
}
