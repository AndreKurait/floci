package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.CloudFrontOriginAccessIdentity;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.cloudfront.model.OriginAccessControl;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3EnforceAuthProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.ALL_VIEWER_EXCEPT_HOST_HEADER;
import static io.floci.aws.services.cloudfront.CloudFrontPresignedS3Fixtures.CACHING_DISABLED;
import static io.floci.aws.testing.S3PublicAccessBlocks.configuration;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
@TestProfile(S3EnforceAuthProfile.class)
class CloudFrontS3AuthServingTest {

    @Inject
    CloudFrontService cloudFrontService;

    @Inject
    S3Service s3Service;

    @Inject
    IamService iamService;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void enforcesAnonymousS3OriginReadAccess() {
        String suffix = Long.toString(System.nanoTime(), 36);
        Distribution privateDistribution =
                distribution("cf-private-" + suffix, false, null, null);
        Distribution publicDistribution =
                distribution("cf-public-" + suffix, true, null, null);

        given().header("Host", privateDistribution.getDomainName()).when().get("/index.html")
                .then().statusCode(403);
        given().header("Host", publicDistribution.getDomainName()).when().get("/index.html")
                .then().statusCode(200).body(equalTo("PUBLIC-ORIGIN"));
    }

    /** A website endpoint takes no credentials, so neither the viewer's nor a grant to CloudFront open it. */
    @Test
    void aWebsiteEndpointOriginServesOnlyWhatEverybodyMayRead() {
        String bucket = "cf-website-" + Long.toString(System.nanoTime(), 36);
        Distribution distribution = websiteDistribution(bucket);

        String owner = EnforcementFixtures.auth("test", "s3");
        given().header("Authorization", owner).when().get("/" + bucket + "/index.html").then().statusCode(200);
        given().header("Host", distribution.getDomainName()).header("Authorization", owner)
                .when().get("/index.html").then().statusCode(403);
        assertWebsiteStatus(distribution, 403);
        s3Service.putBucketPolicy(bucket, oacReadPolicy(bucket, distribution.getArn()));
        assertWebsiteStatus(distribution, 403);

        s3Service.deletePublicAccessBlock(bucket);
        s3Service.putBucketPolicy(bucket, publicReadPolicy(bucket));
        assertWebsiteStatus(distribution, 200);
        s3Service.putPublicAccessBlock(bucket, configuration(false, false, false, true));
        assertWebsiteStatus(distribution, 403);

        s3Service.deletePublicAccessBlock(bucket);
        s3Service.deleteBucketPolicy(bucket);
        assertWebsiteStatus(distribution, 403);
        s3Service.putBucketOwnershipControls(bucket, "<OwnershipControls><Rule>"
                + "<ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>");
        s3Service.putObjectAcl(bucket, "index.html", null, null, "public-read", null, null, null, null, null);
        assertWebsiteStatus(distribution, 200);
        s3Service.putPublicAccessBlock(bucket, configuration(false, true, false, false));
        assertWebsiteStatus(distribution, 403);
    }

    /** A grant to whoever names a secret {@code Referer} serves the distribution that sends it, and nobody else. */
    @Test
    void aWebsiteEndpointOriginIsReadWithTheRefererOfTheOriginsCustomHeaders() {
        String bucket = "cf-referer-" + Long.toString(System.nanoTime(), 36);
        Distribution distribution = websiteDistribution(bucket);
        s3Service.deletePublicAccessBlock(bucket);
        s3Service.putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":{"Effect":"Allow","Principal":"*","Action":"s3:GetObject",
                 "Resource":"arn:aws:s3:::%s/*","Condition":{"StringEquals":{"aws:Referer":"secret"}}}}"""
                .formatted(bucket));
        assertWebsiteStatus(distribution, 403);

        distribution.getConfig().getOrigins().getFirst().setCustomHeaders(
                List.of(Map.of("HeaderName", "Referer", "HeaderValue", "secret")));
        cloudFrontService.updateDistribution(distribution.getId(), distribution.getEtag(), distribution);
        assertWebsiteStatus(distribution, 200);
        given().header("Host", distribution.getDomainName()).header("Referer", "https://example.com/")
                .when().get("/").then().statusCode(200);
    }

    private Distribution websiteDistribution(String bucket) {
        s3Service.createBucket(bucket, "us-east-1");
        s3Service.putObject(bucket, "index.html", "WEBSITE".getBytes(StandardCharsets.UTF_8), "text/html", Map.of());
        s3Service.putBucketWebsite(bucket, new WebsiteConfiguration("index.html", null));
        return new CustomOriginDistributions(cloudFrontService, cleanup).create(
                CustomOriginDistributions.origin(
                        bucket + ".s3-website-us-east-1.amazonaws.com", "", 80, 443, "http-only"),
                CloudFrontService.MANAGED_ALL_VIEWER_EXCEPT_HOST_HEADER_ORIGIN_REQUEST_POLICY_ID);
    }

    private static void assertWebsiteStatus(Distribution distribution, int status) {
        given().header("Host", distribution.getDomainName()).when().get("/").then().statusCode(status);
        given().header("Host", distribution.getDomainName()).when().head("/index.html").then().statusCode(status);
    }

    @Test
    void servesPrivateS3OriginThroughOacPolicyGrant() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-" + suffix;
        Distribution distribution = distribution(bucket, false, originAccessControl(suffix, "always").getId(), null);
        s3Service.putBucketPolicy(
                bucket, oacReadPolicy(bucket, distribution.getArn()));

        given().header("Host", distribution.getDomainName()).when().get("/index.html")
                .then().statusCode(200).body(equalTo("PRIVATE-ORIGIN"));
    }

    /**
     * An origin access control's read carries the tags of the object it reads, as any read of it does, so a grant to
     * CloudFront limited to objects carrying a tag covers the object while it carries the tag, and not once it changes.
     */
    @Test
    void anOacReadIsCheckedWithTheObjectsTags() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-tags-" + suffix;
        Distribution distribution = distribution(bucket, false, originAccessControl(suffix, "always").getId(), null);
        s3Service.putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":{"Effect":"Allow",
                 "Principal":{"Service":"cloudfront.amazonaws.com"},"Action":"s3:GetObject",
                 "Resource":"arn:aws:s3:::%s/*","Condition":{"StringEquals":{"AWS:SourceArn":"%s",
                 "s3:ExistingObjectTag/env":"public"}}}}""".formatted(bucket, distribution.getArn()));

        s3Service.putObjectTagging(bucket, "index.html", Map.of("env", "public"));
        given().header("Host", distribution.getDomainName()).when().get("/index.html")
                .then().statusCode(200).body(equalTo("PRIVATE-ORIGIN"));
        s3Service.putObjectTagging(bucket, "index.html", Map.of("env", "private"));
        given().header("Host", distribution.getDomainName()).when().get("/index.html")
                .then().statusCode(403);
    }

    @Test
    void servesPrivateS3OriginThroughOaiObjectAclGrant() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oai-" + suffix;
        CloudFrontOriginAccessIdentity oai = originAccessIdentity(suffix);
        Distribution distribution = distribution(
                bucket,
                false,
                null,
                "origin-access-identity/cloudfront/" + oai.getId());
        s3Service.putBucketOwnershipControls(bucket, "<OwnershipControls><Rule>"
                + "<ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>");
        s3Service.putObjectAcl(
                bucket,
                "index.html",
                null,
                canonicalReadAcl(oai.getS3CanonicalUserId()),
                null,
                null,
                null,
                null,
                null,
                null);

        given().header("Host", distribution.getDomainName()).when().get("/index.html")
                .then().statusCode(200).body(equalTo("PRIVATE-ORIGIN"));
    }

    @Test
    void anOaiGrantInAPublicObjectAclIsIgnoredWhileTheBucketIgnoresPublicAcls() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oai-ignored-" + suffix;
        CloudFrontOriginAccessIdentity oai = originAccessIdentity(suffix);
        Distribution distribution = distribution(
                bucket, false, null, "origin-access-identity/cloudfront/" + oai.getId());
        s3Service.putBucketOwnershipControls(bucket, "<OwnershipControls><Rule>"
                + "<ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>");
        s3Service.deletePublicAccessBlock(bucket);
        s3Service.putObjectAcl(bucket, "index.html", null, publicCanonicalReadAcl(oai.getS3CanonicalUserId()),
                null, null, null, null, null, null);

        s3Service.putPublicAccessBlock(bucket, configuration(false, true, false, false));
        given().header("Host", distribution.getDomainName()).when().get("/index.html")
                .then().statusCode(403);

        s3Service.putPublicAccessBlock(bucket, configuration(false, false, false, false));
        given().header("Host", distribution.getDomainName()).when().get("/index.html")
                .then().statusCode(200).body(equalTo("PRIVATE-ORIGIN"));
    }

    @Test
    void anOaiMissingObjectIsAccessDeniedWhileTheBucketIgnoresItsPublicBucketAcl() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oai-ignored-list-" + suffix;
        CloudFrontOriginAccessIdentity oai = originAccessIdentity(suffix);
        Distribution distribution = distribution(
                bucket, false, null, "origin-access-identity/cloudfront/" + oai.getId());
        s3Service.putBucketPolicy(bucket, oaiPolicy(bucket, oai.getId(), null));
        s3Service.putBucketOwnershipControls(bucket, "<OwnershipControls><Rule>"
                + "<ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>");
        s3Service.deletePublicAccessBlock(bucket);
        s3Service.putBucketAcl(bucket, publicCanonicalReadAcl(oai.getS3CanonicalUserId()),
                null, null, null, null, null, null);

        s3Service.putPublicAccessBlock(bucket, configuration(false, true, false, false));
        assertAccessDenied(distribution, "/missing.html");

        s3Service.putPublicAccessBlock(bucket, configuration(false, false, false, false));
        assertNoSuchKey(distribution, "/missing.html");
    }

    @Test
    void oacNeverSigningRequiresPublicS3Access() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-never-" + suffix;
        Distribution distribution = distribution(bucket, false, originAccessControl(suffix, "never").getId(), null);
        s3Service.putBucketPolicy(
                bucket, oacReadPolicy(bucket, distribution.getArn()));

        given().header("Host", distribution.getDomainName()).when().get("/index.html")
                .then().statusCode(403);
    }

    /** What S3 answers a viewer whose signature leaves out an x-amz- header of its request. */
    int statusOfAnUnsignedAmzHeader() {
        return 403;
    }

    @Test
    void oacNoOverridePreservesViewerAuthorization() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-viewer-auth-" + suffix;
        Distribution distribution =
                distribution(bucket, false, originAccessControl(suffix, "no-override").getId(), null);

        viewerSigned(distribution, "test", "test", "/index.html")
        .when()
                .get("/index.html")
        .then()
                .statusCode(200)
                .body(equalTo("PRIVATE-ORIGIN"));

        viewerSigned(distribution, "test", "test", "/index.html")
                .header("x-amz-request-payer", "requester")
                .when().get("/index.html").then().statusCode(statusOfAnUnsignedAmzHeader());

        viewerSigned(distribution, "unknown", "unknown", "/index.html")
        .when()
                .get("/index.html")
        .then()
                .statusCode(403);
    }

    /**
     * CloudFront removes a viewer's Authorization header from a GET unless the cache behavior forwards it, and does
     * not sign for a viewer that sent one, so S3 receives such a read unsigned.
     */
    @Test
    void oacNoOverrideReadsAsTheViewerOnlyWhenTheBehaviorForwardsItsAuthorization() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-viewer-forwarded-" + suffix;
        Distribution distribution =
                distribution(bucket, false, originAccessControl(suffix, "no-override").getId(), null);
        s3Service.putBucketPolicy(bucket, oacReadPolicy(bucket, distribution.getArn()));

        assertServedToASignedViewer(distribution, CACHING_DISABLED, ALL_VIEWER_EXCEPT_HOST_HEADER, null, true);
        assertServedToASignedViewer(distribution, CACHING_DISABLED, null, null, false);
        assertServedToASignedViewer(distribution, null, null, null, false);
        assertServedToASignedViewer(distribution, null, null, Map.of("Headers", List.of("Authorization")), true);
        given().header("Host", distribution.getDomainName()).when().get("/index.html")
                .then().statusCode(200).body(equalTo("PRIVATE-ORIGIN"));
    }

    private void assertServedToASignedViewer(Distribution distribution, String cachePolicyId,
                                             String originRequestPolicyId, Map<String, Object> forwardedValues,
                                             boolean served) throws Exception {
        DefaultCacheBehavior behavior = distribution.getConfig().getDefaultCacheBehavior();
        behavior.setCachePolicyId(cachePolicyId);
        behavior.setOriginRequestPolicyId(originRequestPolicyId);
        behavior.setForwardedValues(forwardedValues);
        String etag = cloudFrontService.getDistribution(distribution.getId()).getEtag();
        cloudFrontService.updateDistribution(distribution.getId(), etag, distribution);

        viewerSigned(distribution, "test", "test", "/index.html")
                .when().get("/index.html").then().statusCode(served ? 200 : 403);
    }

    /**
     * A viewer signature whose credential names no key S3 can read is refused as malformed, never read as anonymous,
     * which a public bucket would serve.
     */
    @Test
    void oacNoOverrideRefusesAViewerCredentialItCannotRead() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-viewer-unreadable-" + suffix;
        Distribution distribution =
                distribution(bucket, true, originAccessControl(suffix, "no-override").getId(), null);

        given()
                .header("Host", distribution.getDomainName())
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=not-a-credential, "
                        + "SignedHeaders=host;x-amz-date, Signature=abc123")
        .when()
                .get("/index.html")
        .then()
                .statusCode(400);
    }

    @Test
    void oacNoOverrideSignedViewerIsDeniedAMissingObjectItsBucketPolicyKeepsItFromListing() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-viewer-missing-" + suffix;
        Distribution distribution =
                distribution(bucket, false, originAccessControl(suffix, "no-override").getId(), null);
        IamUser user = iamService.createUser("cf-viewer-" + suffix, "/");
        AccessKey key = iamService.createAccessKey(user.getUserName());
        s3Service.putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":{"AWS":"%s"},
                 "Action":"s3:ListBucket","Resource":"arn:aws:s3:::%s"}]}""".formatted(user.getArn(), bucket));

        viewerSigned(distribution, key.getAccessKeyId(), key.getSecretAccessKey(), "/index.html")
                .when().get("/index.html").then().statusCode(200);
        viewerSigned(distribution, key.getAccessKeyId(), key.getSecretAccessKey(), "/missing.html")
                .when().get("/missing.html").then().statusCode(403);
    }

    @Test
    void oacMissingObjectIsAccessDeniedWithoutListBucket() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-missing-" + suffix;
        Distribution distribution = distribution(bucket, false, originAccessControl(suffix, "always").getId(), null);
        s3Service.putBucketPolicy(bucket, oacReadPolicy(bucket, distribution.getArn()));
        s3Service.putBucketVersioning(bucket, "Enabled");
        s3Service.putObject(bucket, "deleted.html", "GONE".getBytes(StandardCharsets.UTF_8),
                "text/html", Map.of());
        s3Service.deleteObject(bucket, "deleted.html");

        assertAccessDenied(distribution, "/missing.html");
        assertAccessDenied(distribution, "/deleted.html");
    }

    // Passes on main too: it pins that a requester allowed to list the bucket still gets 404.
    @Test
    void oacMissingObjectIsNoSuchKeyWithListBucket() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-listable-" + suffix;
        Distribution distribution = distribution(bucket, false, originAccessControl(suffix, "always").getId(), null);
        s3Service.putBucketPolicy(bucket, oacReadAndListPolicy(bucket, distribution.getArn()));

        assertNoSuchKey(distribution, "/missing.html");
    }

    @Test
    void oacMissingObjectIsNoSuchKeyOnlyUnderThePrefixItMayList() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-prefix-" + suffix;
        Distribution distribution = distribution(bucket, false, originAccessControl(suffix, "always").getId(), null);
        s3Service.putBucketPolicy(bucket, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"Service":"cloudfront.amazonaws.com"},"Action":"s3:GetObject",
                   "Resource":"arn:aws:s3:::%1$s/*","Condition":{"StringEquals":{"AWS:SourceArn":"%2$s"}}},
                  {"Effect":"Allow","Principal":{"Service":"cloudfront.amazonaws.com"},"Action":"s3:ListBucket",
                   "Resource":"arn:aws:s3:::%1$s","Condition":{"StringEquals":{"AWS:SourceArn":"%2$s"},
                                                              "StringLike":{"s3:prefix":"listed/*"}}}]}"""
                .formatted(bucket, distribution.getArn()));

        assertNoSuchKey(distribution, "/listed/missing.html");
        assertAccessDenied(distribution, "/missing.html");
    }

    // Passes on main too, which answers 404 for every missing key.
    @Test
    void oacMissingObjectIsNoSuchKeyWhenTheBucketAclLetsEveryoneList() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oac-public-list-" + suffix;
        Distribution distribution = distribution(bucket, false, originAccessControl(suffix, "always").getId(), null);
        s3Service.putBucketPolicy(bucket, oacReadPolicy(bucket, distribution.getArn()));
        s3Service.deletePublicAccessBlock(bucket);
        s3Service.putBucketOwnershipControls(bucket, "<OwnershipControls><Rule>"
                + "<ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>");
        s3Service.putBucketAcl(bucket, null, "public-read", null, null, null, null, null);

        assertNoSuchKey(distribution, "/missing.html");
    }

    @Test
    void oaiMissingObjectIsAccessDeniedWithoutListBucket() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oai-missing-" + suffix;
        CloudFrontOriginAccessIdentity oai = originAccessIdentity(suffix);
        Distribution distribution = distribution(
                bucket, false, null, "origin-access-identity/cloudfront/" + oai.getId());
        s3Service.putBucketPolicy(bucket, oaiPolicy(bucket, oai.getId(), null));

        given().header("Host", distribution.getDomainName()).when().get("/index.html")
                .then().statusCode(200).body(equalTo("PRIVATE-ORIGIN"));
        assertAccessDenied(distribution, "/missing.html");
    }

    // Passes on main too: it pins that a requester allowed to list the bucket still gets 404.
    @Test
    void oaiMissingObjectIsNoSuchKeyWithListBucket() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cf-oai-listable-" + suffix;
        CloudFrontOriginAccessIdentity oai = originAccessIdentity(suffix);
        Distribution distribution = distribution(
                bucket, false, null, "origin-access-identity/cloudfront/" + oai.getId());
        s3Service.putBucketPolicy(bucket, oaiPolicy(bucket, oai.getId(), "Allow"));

        assertNoSuchKey(distribution, "/missing.html");
    }

    // Passes on main too, which answers 404 for every missing key.
    @Test
    void oaiMissingObjectIsNoSuchKeyWithBucketAclRead() {
        String suffix = Long.toString(System.nanoTime(), 36);
        assertNoSuchKey(oaiDistributionWithBucketAclRead("cf-oai-bucket-acl-" + suffix, suffix, null),
                "/missing.html");
    }

    @Test
    void oaiMissingObjectIsAccessDeniedWhenThePolicyDeniesListBucketOverABucketAclRead() {
        String suffix = Long.toString(System.nanoTime(), 36);
        assertAccessDenied(oaiDistributionWithBucketAclRead("cf-oai-list-denied-" + suffix, suffix, "Deny"),
                "/missing.html");
    }

    private static void assertAccessDenied(Distribution distribution, String path) {
        given().header("Host", distribution.getDomainName()).when().get(path)
                .then().statusCode(403)
                .header("x-amz-delete-marker", nullValue());
        given().header("Host", distribution.getDomainName()).when().head(path)
                .then().statusCode(403);
    }

    private static void assertNoSuchKey(Distribution distribution, String path) {
        given().header("Host", distribution.getDomainName()).when().get(path)
                .then().statusCode(404);
        given().header("Host", distribution.getDomainName()).when().head(path)
                .then().statusCode(404);
    }

    private Distribution oaiDistributionWithBucketAclRead(String bucket, String suffix, String listBucketEffect) {
        CloudFrontOriginAccessIdentity oai = originAccessIdentity(suffix);
        Distribution distribution = distribution(
                bucket, false, null, "origin-access-identity/cloudfront/" + oai.getId());
        s3Service.putBucketPolicy(bucket, oaiPolicy(bucket, oai.getId(), listBucketEffect));
        s3Service.putBucketOwnershipControls(bucket, "<OwnershipControls><Rule>"
                + "<ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>");
        s3Service.putBucketAcl(bucket, canonicalReadAcl(oai.getS3CanonicalUserId()),
                null, null, null, null, null, null);
        return distribution;
    }

    OriginAccessControl originAccessControl(String suffix, String signingBehavior) {
        OriginAccessControl oac = new OriginAccessControl();
        oac.setName("oac-" + signingBehavior + "-" + suffix);
        oac.setSigningBehavior(signingBehavior);
        oac.setSigningProtocol("sigv4");
        oac.setOriginAccessControlOriginType("s3");
        return cloudFrontService.createOriginAccessControl(oac);
    }

    private CloudFrontOriginAccessIdentity originAccessIdentity(String suffix) {
        CloudFrontOriginAccessIdentity oai = new CloudFrontOriginAccessIdentity();
        oai.setCallerReference("oai-" + suffix);
        oai.setComment("Private origin access");
        return cloudFrontService.createCloudFrontOriginAccessIdentity(oai);
    }

    Distribution distribution(
            String bucket, boolean publicRead, String oacId, String originAccessIdentity) {
        s3Service.createBucket(bucket, "us-east-1");
        String body = publicRead ? "PUBLIC-ORIGIN" : "PRIVATE-ORIGIN";
        s3Service.putObject(bucket, "index.html", body.getBytes(StandardCharsets.UTF_8),
                "text/html", Map.of());
        if (publicRead) {
            s3Service.deletePublicAccessBlock(bucket);
            s3Service.putBucketPolicy(bucket, publicReadPolicy(bucket));
        }

        Origin origin = new Origin();
        origin.setId("s3-origin");
        origin.setDomainName(bucket + ".s3.us-east-1.amazonaws.com");
        origin.setOriginAccessControlId(oacId);
        origin.setS3OriginConfig(new LinkedHashMap<>(Map.of(
                "OriginAccessIdentity",
                originAccessIdentity != null ? originAccessIdentity : "")));
        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId(origin.getId());
        behavior.setViewerProtocolPolicy("allow-all");
        behavior.setCachePolicyId(CACHING_DISABLED);
        behavior.setOriginRequestPolicyId(ALL_VIEWER_EXCEPT_HOST_HEADER);
        DistributionConfig config = new DistributionConfig();
        config.setEnabled(true);
        config.setOrigins(List.of(origin));
        config.setDefaultCacheBehavior(behavior);
        Distribution distribution = new Distribution();
        distribution.setConfig(config);
        return cloudFrontService.createDistribution(distribution, Map.of());
    }

    private static String publicReadPolicy(String bucket) {
        return """
                {
                  "Version": "2012-10-17",
                  "Statement": {
                    "Effect": "Allow",
                    "Principal": "*",
                    "Action": "s3:GetObject",
                    "Resource": "arn:aws:s3:::%s/*"
                  }
                }
                """.formatted(bucket);
    }

    private static String oacReadPolicy(String bucket, String distributionArn) {
        return """
                {
                  "Version": "2012-10-17",
                  "Statement": {
                    "Effect": "Allow",
                    "Principal": {"Service": "cloudfront.amazonaws.com"},
                    "Action": "s3:GetObject",
                    "Resource": "arn:aws:s3:::%s/*",
                    "Condition": {
                      "StringEquals": {"AWS:SourceArn": "%s"}
                    }
                  }
                }
                """.formatted(bucket, distributionArn);
    }

    private static String oacReadAndListPolicy(String bucket, String distributionArn) {
        return """
                {
                  "Version": "2012-10-17",
                  "Statement": [
                    {
                      "Effect": "Allow",
                      "Principal": {"Service": "cloudfront.amazonaws.com"},
                      "Action": "s3:GetObject",
                      "Resource": "arn:aws:s3:::%1$s/*",
                      "Condition": {"StringEquals": {"AWS:SourceArn": "%2$s"}}
                    },
                    {
                      "Effect": "Allow",
                      "Principal": {"Service": "cloudfront.amazonaws.com"},
                      "Action": "s3:ListBucket",
                      "Resource": "arn:aws:s3:::%1$s",
                      "Condition": {"StringEquals": {"AWS:SourceArn": "%2$s"}}
                    }
                  ]
                }
                """.formatted(bucket, distributionArn);
    }

    private static String oaiPolicy(String bucket, String oaiId, String listBucketEffect) {
        String principal = "arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity " + oaiId;
        String list = listBucketEffect == null ? "" : """
                    ,{
                      "Effect": "%3$s",
                      "Principal": {"AWS": "%1$s"},
                      "Action": "s3:ListBucket",
                      "Resource": "arn:aws:s3:::%2$s"
                    }
                """;
        return ("""
                {
                  "Version": "2012-10-17",
                  "Statement": [
                    {
                      "Effect": "Allow",
                      "Principal": {"AWS": "%1$s"},
                      "Action": "s3:GetObject",
                      "Resource": "arn:aws:s3:::%2$s/*"
                    }
                """ + list + """
                  ]
                }
                """).formatted(principal, bucket, listBucketEffect);
    }

    private static String canonicalReadAcl(String canonicalUserId) {
        return """
                <AccessControlPolicy>
                  <AccessControlList>
                    <Grant>
                      <Grantee xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                               xsi:type="CanonicalUser">
                        <ID>%s</ID>
                      </Grantee>
                      <Permission>READ</Permission>
                    </Grant>
                  </AccessControlList>
                </AccessControlPolicy>
                """.formatted(canonicalUserId);
    }

    /**
     * {@link #canonicalReadAcl}, with READ_ACP granted to the AuthenticatedUsers group as well, which makes the ACL
     * public without letting that group read or list anything.
     */
    private static String publicCanonicalReadAcl(String canonicalUserId) {
        return canonicalReadAcl(canonicalUserId).replace("</AccessControlList>", """
                <Grant>
                  <Grantee xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:type="Group">
                    <URI>http://acs.amazonaws.com/groups/global/AuthenticatedUsers</URI>
                  </Grantee>
                  <Permission>READ_ACP</Permission>
                </Grant>
                </AccessControlList>""");
    }

    /** A GET of {@code path} sent to the distribution, signed for the origin, whose host S3 receives it under. */
    private static RequestSpecification viewerSigned(Distribution distribution, String accessKeyId, String secretKey,
                                                     String path) throws Exception {
        String origin = distribution.getConfig().getOrigins().getFirst().getDomainName();
        return given()
                .headers(S3RequestSigner.signedAs(accessKeyId, secretKey)
                        .headersFor("GET", URI.create("http://" + origin + path), new byte[0]))
                .header("Host", distribution.getDomainName());
    }
}
