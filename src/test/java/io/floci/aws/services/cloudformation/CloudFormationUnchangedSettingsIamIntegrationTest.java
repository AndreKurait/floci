package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketAccelerateStatus;
import software.amazon.awssdk.services.s3.model.BucketCannedACL;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.ExpirationStatus;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update asks for what it needs to make the changes of the template. What was changed outside the stack stays
 * without that, also where the template names it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationUnchangedSettingsIamIntegrationTest extends CloudFormationEnforcementFixture {

    @Test
    void aBucketKeepsTheSettingsThatAnUpdateLeaves() {
        String name = "kept-" + suffix;
        String template = resource("AWS::S3::Bucket", """
                "BucketName":"%s","AccessControl":"Private","VersioningConfiguration":{"Status":"Enabled"},
                "OwnershipControls":{"Rules":[{"ObjectOwnership":"ObjectWriter"}]},
                "BucketEncryption":{"ServerSideEncryptionConfiguration":[{"BucketKeyEnabled":true,
                  "ServerSideEncryptionByDefault":{"SSEAlgorithm":"AES256"}}]},
                "PublicAccessBlockConfiguration":{"BlockPublicAcls":true,"BlockPublicPolicy":true,
                  "IgnorePublicAcls":true,"RestrictPublicBuckets":true},
                "LifecycleConfiguration":{"Rules":[{"Id":"old","Status":"Enabled","ExpirationInDays":30}]},
                "AccelerateConfiguration":{"AccelerationStatus":"Enabled"},"MetricsConfigurations":[{"Id":"all"}],
                "Tags":[{"Key":"team","Value":"red"}],"WebsiteConfiguration":{"IndexDocument":"index.html"}"""
                .formatted(name));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, Region.US_EAST_1,
                baseUri);
        s3.putBucketVersioning(request -> request.bucket(name)
                .versioningConfiguration(versioning -> versioning.status(BucketVersioningStatus.SUSPENDED)));
        s3.putPublicAccessBlock(request -> request.bucket(name)
                .publicAccessBlockConfiguration(block -> block.blockPublicPolicy(true)));
        s3.putBucketAcl(request -> request.bucket(name).acl(BucketCannedACL.AUTHENTICATED_READ));
        s3.putBucketEncryption(request -> request.bucket(name).serverSideEncryptionConfiguration(encryption ->
                encryption.rules(rule -> rule.bucketKeyEnabled(false).applyServerSideEncryptionByDefault(byDefault ->
                        byDefault.sseAlgorithm(ServerSideEncryption.AES256)))));
        s3.putBucketLifecycleConfiguration(request -> request.bucket(name).lifecycleConfiguration(lifecycle ->
                lifecycle.rules(rule -> rule.id("old").status(ExpirationStatus.DISABLED).filter(filter ->
                        filter.prefix("")).expiration(expiration -> expiration.days(90)))));
        s3.putBucketAccelerateConfiguration(request -> request.bucket(name)
                .accelerateConfiguration(accelerate -> accelerate.status(BucketAccelerateStatus.SUSPENDED)));
        s3.putBucketTagging(request -> request.bucket(name)
                .tagging(tagging -> tagging.tagSet(tag -> tag.key("team").value("blue"))));
        s3.putBucketCors(request -> request.bucket(name).corsConfiguration(cors -> cors.corsRules(rule ->
                rule.allowedMethods("GET").allowedOrigins("https://example.com"))));
        s3.deleteBucketMetricsConfiguration(request -> request.bucket(name).id("all"));
        List<String> outside = settings(s3, name);

        deploy("UpdateStack", caller(STACKS_ONLY, allow("s3:PutBucketWebsite")),
                template.replace("index.html", "home.html"), "UPDATE_COMPLETE");

        assertEquals("home.html", s3.getBucketWebsite(request -> request.bucket(name)).indexDocument().suffix());
        assertEquals(outside, settings(s3, name));
        s3.close();
    }

    private static List<String> settings(S3Client s3, String name) {
        return Stream.of(s3.getBucketVersioning(request -> request.bucket(name)),
                s3.getPublicAccessBlock(request -> request.bucket(name)),
                s3.getBucketAcl(request -> request.bucket(name)),
                s3.getBucketOwnershipControls(request -> request.bucket(name)),
                s3.getBucketEncryption(request -> request.bucket(name)),
                s3.getBucketLifecycleConfiguration(request -> request.bucket(name)),
                s3.getBucketAccelerateConfiguration(request -> request.bucket(name)),
                s3.getBucketTagging(request -> request.bucket(name)),
                s3.getBucketCors(request -> request.bucket(name)),
                s3.listBucketMetricsConfigurations(request -> request.bucket(name))).map(Object::toString).toList();
    }
}
