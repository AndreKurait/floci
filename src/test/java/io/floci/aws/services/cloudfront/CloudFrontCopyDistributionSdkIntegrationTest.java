package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.DistributionConfig;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionConfigResponse;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CopyDistribution makes a staging distribution of its own and leaves the primary distribution as it was. */
@QuarkusTest
class CloudFrontCopyDistributionSdkIntegrationTest {

    @Test
    void thePrimaryKeepsItsConfigurationAndAChangeOfTheCopyStaysThere() {
        try (CloudFrontClient client = client()) {
            String primary = primary(client, true);
            GetDistributionConfigResponse before = read(client, primary);
            String reference = "copy-" + UUID.randomUUID();
            String copy = client.copyDistribution(request -> request.primaryDistributionId(primary)
                    .ifMatch(before.eTag()).staging(true).callerReference(reference).enabled(false))
                    .distribution().id();

            assertNotEquals(primary, copy);
            GetDistributionConfigResponse made = read(client, copy);
            assertEquals(before.distributionConfig().toBuilder().callerReference(reference).staging(true)
                    .enabled(false).build(), made.distributionConfig());
            assertEquals(before.distributionConfig(), read(client, primary).distributionConfig());

            client.updateDistribution(request -> request.id(copy).ifMatch(made.eTag()).distributionConfig(
                    made.distributionConfig().toBuilder().comment("of the copy").build()));
            assertEquals("of the copy", read(client, copy).distributionConfig().comment());
            assertEquals(before.distributionConfig(), read(client, primary).distributionConfig());
            assertEquals(before.eTag(), read(client, primary).eTag());
        }
    }

    @Test
    void onlyTheVersionTheRequestNamesIsCopied() {
        try (CloudFrontClient client = client()) {
            String primary = primary(client, false);
            GetDistributionConfigResponse read = read(client, primary);
            client.updateDistribution(request -> request.id(primary).ifMatch(read.eTag()).distributionConfig(
                    read.distributionConfig().toBuilder().comment("changed since").build()));
            String reference = "copy-" + UUID.randomUUID();

            for (String version : List.of(read.eTag(), "not-a-version")) {
                assertAwsError("InvalidIfMatchVersion", 400,
                        "The If-Match version is missing or not valid for the resource.",
                        () -> client.copyDistribution(request -> request.primaryDistributionId(primary)
                                .ifMatch(version).staging(true).callerReference(reference)));
            }
            assertTrue(client.listDistributionsPaginator().stream()
                    .flatMap(page -> page.distributionList().items().stream())
                    .map(summary -> read(client, summary.id()).distributionConfig().callerReference())
                    .noneMatch(reference::equals));

            String copy = client.copyDistribution(request -> request.primaryDistributionId(primary).staging(true)
                    .callerReference(reference)).distribution().id();
            assertEquals("changed since", read(client, copy).distributionConfig().comment());
        }
    }

    @Test
    void whatIsReadCanBeWrittenBackWithoutLosingTheContinuousDeployment() {
        try (CloudFrontClient client = client()) {
            String id = primary(client, false);
            GetDistributionConfigResponse plain = read(client, id);
            assertEquals("", plain.distributionConfig().continuousDeploymentPolicyId());
            assertEquals(false, plain.distributionConfig().staging());
            assertFalse(listedAsStaging(client, id));

            DistributionConfig wanted = plain.distributionConfig().toBuilder().staging(true)
                    .continuousDeploymentPolicyId("a-policy").build();
            client.updateDistribution(request -> request.id(id).ifMatch(plain.eTag()).distributionConfig(wanted));
            assertEquals(wanted, read(client, id).distributionConfig());
            assertTrue(listedAsStaging(client, id));
        }
    }

    private static boolean listedAsStaging(CloudFrontClient client, String id) {
        return client.listDistributionsPaginator().stream().flatMap(page -> page.distributionList().items().stream())
                .filter(summary -> id.equals(summary.id())).findFirst().orElseThrow().staging();
    }

    @Test
    void theCopyIsEnabledAsTheRequestSaysAndWithoutAWordOfItEnabled() {
        try (CloudFrontClient client = client()) {
            String enabled = primary(client, true);
            String disabled = primary(client, false);

            assertFalse(copy(client, enabled, false));
            assertTrue(copy(client, disabled, true));
            assertTrue(copy(client, disabled, null));
            assertTrue(read(client, enabled).distributionConfig().enabled());
            assertFalse(read(client, disabled).distributionConfig().enabled());
        }
    }

    private static boolean copy(CloudFrontClient client, String primary, Boolean enabled) {
        String id = client.copyDistribution(request -> request.primaryDistributionId(primary)
                .ifMatch(read(client, primary).eTag()).staging(true).callerReference("copy-" + UUID.randomUUID())
                .enabled(enabled)).distribution().id();
        return read(client, id).distributionConfig().enabled();
    }

    private static String primary(CloudFrontClient client, boolean enabled) {
        return client.createDistribution(request -> request.distributionConfig(DistributionConfig.builder()
                .callerReference("primary-" + UUID.randomUUID()).comment("of the primary").enabled(enabled)
                .origins(origins -> origins.quantity(1).items(origin -> origin.id("origin").domainName("example.com")
                        .customOriginConfig(custom -> custom.httpPort(80).httpsPort(443)
                                .originProtocolPolicy("https-only"))))
                .defaultCacheBehavior(behavior -> behavior.targetOriginId("origin")
                        .viewerProtocolPolicy("allow-all").cachePolicyId("658327ea-f89d-4fab-a63d-7e88639e58f6"))
                .build())).distribution().id();
    }

    private static GetDistributionConfigResponse read(CloudFrontClient client, String id) {
        return client.getDistributionConfig(request -> request.id(id));
    }

    private static CloudFrontClient client() {
        return AwsTestClients.create(CloudFrontClient.builder(), "test", Region.US_EAST_1);
    }
}
