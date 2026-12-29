package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.CloudFrontUtilities;
import software.amazon.awssdk.services.cloudfront.model.ActiveTrustedSigners;
import software.amazon.awssdk.services.cloudfront.model.CacheBehavior;
import software.amazon.awssdk.services.cloudfront.model.DefaultCacheBehavior;
import software.amazon.awssdk.services.cloudfront.model.Distribution;
import software.amazon.awssdk.services.cloudfront.model.DistributionConfig;
import software.amazon.awssdk.services.cloudfront.model.GetDistributionConfigResponse;
import software.amazon.awssdk.services.cloudfront.model.Signer;
import software.amazon.awssdk.services.cloudfront.model.TrustedSigners;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * AWS accounts as the signers of a cache behavior: "As soon as you add the signer to your distribution, CloudFront
 * starts to require that viewers use signed URLs or signed cookies to access your files."
 * (https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/private-content-trusted-signers.html)
 */
@QuarkusTest
class CloudFrontTrustedSignersIntegrationTest {

    private static final String CACHING_DISABLED = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad";
    private static final TrustedSigners SELF =
            TrustedSigners.builder().enabled(true).quantity(1).items("self").build();

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String bucket = "signers-" + UUID.randomUUID();
    private CloudFrontClient client;

    @BeforeEach
    void makeOrigin() {
        client = AwsTestClients.create(CloudFrontClient.builder(), "test", Region.US_EAST_1);
        cleanup.register(client::close);
        S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "test", Region.US_EAST_1);
        cleanup.register(s3::close);
        s3.createBucket(r -> r.bucket(bucket));
        cleanup.register(() -> s3.deleteBucket(r -> r.bucket(bucket)));
        for (String key : List.of("open.txt", "private/a.txt")) {
            s3.putObject(r -> r.bucket(bucket).key(key), RequestBody.fromString(key));
            cleanup.register(() -> s3.deleteObject(r -> r.bucket(bucket).key(key)));
        }
    }

    @Test
    void aBehaviorWithAccountsAsSignersServesNoUnsignedRequest() throws Exception {
        Distribution made = create(behavior -> behavior.trustedSigners(SELF));

        get(made, "/open.txt", 200);
        get(made, "/private/a.txt", 403);
        // A key of no signer: the account's own CloudFront key pairs are the only ones the behavior trusts.
        KeyPair keys = keyPair();
        String key = publicKey(keys);
        get(made, signed(made, keys, key), 403);

        String group = client.createKeyGroup(r -> r.keyGroupConfig(c -> c.name(bucket).items(key))).keyGroup().id();
        cleanup.register(() -> client.deleteKeyGroup(r -> r.id(group).ifMatch(
                client.getKeyGroup(g -> g.id(group)).eTag())));
        update(made, behavior -> behavior.trustedKeyGroups(t -> t.enabled(true).quantity(1).items(group)));
        get(made, signed(made, keys, key), 200);
        get(made, "/private/a.txt", 403);

        update(made, behavior -> behavior.trustedSigners(t -> t.enabled(false).quantity(0))
                .trustedKeyGroups(t -> t.enabled(false).quantity(0)));
        get(made, "/private/a.txt", 200);
    }

    @Test
    void theDefaultBehaviorsSignersCountToo() {
        Distribution made = create(behavior -> { });
        GetDistributionConfigResponse read = client.getDistributionConfig(r -> r.id(made.id()));
        DefaultCacheBehavior changed = read.distributionConfig().defaultCacheBehavior().copy(
                b -> b.trustedSigners(SELF));
        client.updateDistribution(r -> r.id(made.id()).ifMatch(read.eTag()).distributionConfig(
                read.distributionConfig().copy(c -> c.defaultCacheBehavior(changed))));

        get(made, "/open.txt", 403);
        get(made, "/private/a.txt", 200);
    }

    @Test
    void theSignersAreReturned() {
        Distribution made = create(behavior -> behavior.trustedSigners(t -> t.enabled(true).quantity(2)
                .items("self", "111122223333")));

        ActiveTrustedSigners active = client.getDistribution(r -> r.id(made.id())).distribution()
                .activeTrustedSigners();
        assertEquals(List.of(true, 2), List.of(active.enabled(), active.quantity()));
        assertEquals(List.of("self", "111122223333"),
                active.items().stream().map(Signer::awsAccountNumber).toList());
        assertEquals(0, active.items().getFirst().keyPairIds().quantity());
        DistributionConfig config = client.getDistributionConfig(r -> r.id(made.id())).distributionConfig();
        assertEquals(List.of("self", "111122223333"),
                config.cacheBehaviors().items().getFirst().trustedSigners().items());
        assertFalse(config.defaultCacheBehavior().trustedSigners().enabled());
    }

    @Test
    void aStacksSignersCount() {
        String stack = "trusted-signers-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test",
                Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, stack, """
                    {"Resources":{"Distribution":{"Type":"AWS::CloudFront::Distribution","Properties":{
                       "DistributionConfig":{"Enabled":true,
                         "Origins":[{"Id":"files","DomainName":"%s.s3.us-east-1.amazonaws.com","S3OriginConfig":{}}],
                         "CacheBehaviors":[{"PathPattern":"/private/*","TargetOriginId":"files",
                           "ViewerProtocolPolicy":"allow-all","CachePolicyId":"%s","TrustedSigners":["self"]}],
                         "DefaultCacheBehavior":{"TargetOriginId":"files","ViewerProtocolPolicy":"allow-all",
                           "CachePolicyId":"%s"}}}}}}""".formatted(bucket, CACHING_DISABLED, CACHING_DISABLED),
                    "CREATE_COMPLETE");
            cleanup.register(() -> deleteStack(stack));
            String id = cfn.describeStackResource(r -> r.stackName(stack).logicalResourceId("Distribution"))
                    .stackResourceDetail().physicalResourceId();
            Distribution made = client.getDistribution(r -> r.id(id)).distribution();

            get(made, "/open.txt", 200);
            get(made, "/private/a.txt", 403);
        }
    }

    private static void deleteStack(String stack) {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test",
                Region.US_EAST_1)) {
            CfnStackWaits.deleteStack(cfn, stack);
        }
    }

    private static void get(Distribution distribution, String path, int status) {
        ValidatableResponse answer = given().urlEncodingEnabled(false).header("Host", distribution.domainName()).get(path).then()
                .statusCode(status);
        if (status == 200) {
            answer.body(equalTo(path.substring(1).split("\\?")[0]));
        }
    }

    /** The path and query of a URL for the private file, signed with a canned policy. */
    private static String signed(Distribution distribution, KeyPair keys, String keyPairId) {
        URI url = URI.create(CloudFrontUtilities.create().getSignedUrlWithCannedPolicy(r -> r
                .resourceUrl("http://" + distribution.domainName() + "/private/a.txt").privateKey(keys.getPrivate())
                .keyPairId(keyPairId).expirationDate(Instant.now().plus(Duration.ofHours(1)))).url());
        return url.getRawPath() + "?" + url.getRawQuery();
    }

    private static KeyPair keyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private String publicKey(KeyPair keys) {
        String pem = "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, new byte[] {'\n'})
                .encodeToString(keys.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n";
        String id = client.createPublicKey(r -> r.publicKeyConfig(c -> c.name(bucket).callerReference(bucket)
                .encodedKey(pem))).publicKey().id();
        cleanup.register(() -> client.deletePublicKey(r -> r.id(id).ifMatch(
                client.getPublicKey(g -> g.id(id)).eTag())));
        return id;
    }

    private void update(Distribution distribution, Consumer<CacheBehavior.Builder> change) {
        GetDistributionConfigResponse read = client.getDistributionConfig(r -> r.id(distribution.id()));
        CacheBehavior changed = read.distributionConfig().cacheBehaviors().items().getFirst().copy(change);
        client.updateDistribution(r -> r.id(distribution.id()).ifMatch(read.eTag()).distributionConfig(
                read.distributionConfig().copy(c -> c.cacheBehaviors(b -> b.quantity(1).items(changed)))));
    }

    private Distribution create(Consumer<CacheBehavior.Builder> change) {
        CacheBehavior files = CacheBehavior.builder().pathPattern("/private/*").targetOriginId("files")
                .viewerProtocolPolicy("allow-all").cachePolicyId(CACHING_DISABLED).applyMutation(change).build();
        Distribution made = client.createDistribution(r -> r.distributionConfig(c -> c
                .callerReference(bucket).comment("files").enabled(true)
                .origins(o -> o.quantity(1).items(i -> i.id("files")
                        .domainName(bucket + ".s3.us-east-1.amazonaws.com").s3OriginConfig(s -> s
                                .originAccessIdentity(""))))
                .cacheBehaviors(b -> b.quantity(1).items(files))
                .defaultCacheBehavior(b -> b.targetOriginId("files").viewerProtocolPolicy("allow-all")
                        .cachePolicyId(CACHING_DISABLED)))).distribution();
        cleanup.register(() -> {
            GetDistributionConfigResponse read = client.getDistributionConfig(r -> r.id(made.id()));
            String tag = client.updateDistribution(r -> r.id(made.id()).ifMatch(read.eTag()).distributionConfig(
                    read.distributionConfig().copy(c -> c.enabled(false)))).eTag();
            client.deleteDistribution(r -> r.id(made.id()).ifMatch(tag));
        });
        return made;
    }
}
