package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.efs.EfsClient;
import software.amazon.awssdk.services.efs.model.FileSystemDescription;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketAccelerateStatus;
import software.amazon.awssdk.services.s3.model.BucketCannedACL;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.ExpirationStatus;
import software.amazon.awssdk.services.s3.model.ServerSideEncryption;
import software.amazon.awssdk.services.s3.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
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
        // PutBucketTagging writes the whole set, so it has to give back the tags that CloudFormation gave the bucket.
        List<Tag> tags = s3.getBucketTagging(request -> request.bucket(name)).tagSet().stream()
                .map(tag -> "team".equals(tag.key()) ? tag.toBuilder().value("blue").build() : tag).toList();
        s3.putBucketTagging(request -> request.bucket(name).tagging(tagging -> tagging.tagSet(tags)));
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

    @Test
    void aFileSystemKeepsTheSettingsThatAnUpdateLeaves() {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"%s\","
                + "\"Principal\":{\"AWS\":\"arn:aws:iam::" + account + ":root\"}}]}";
        String template = resource("AWS::EFS::FileSystem", """
                "ThroughputMode":"bursting","BackupPolicy":{"Status":"ENABLED"},"FileSystemPolicy":%s,
                "LifecyclePolicies":[{"TransitionToIA":"AFTER_30_DAYS"}],
                "FileSystemProtection":{"ReplicationOverwriteProtection":"ENABLED"},
                "FileSystemTags":[{"Key":"team","Value":"red"}]"""
                .formatted(policy.formatted("elasticfilesystem:ClientMount")));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        EfsClient efs = AwsTestClients.create(EfsClient.builder(), account, Region.US_EAST_1, baseUri);
        String id = efs.describeFileSystems().fileSystems().getFirst().fileSystemId();
        efs.putBackupPolicy(request -> request.fileSystemId(id).backupPolicy(backup -> backup.status("DISABLED")));
        efs.putFileSystemPolicy(request -> request.fileSystemId(id)
                .policy(policy.formatted("elasticfilesystem:ClientWrite")));
        efs.putLifecycleConfiguration(request -> request.fileSystemId(id)
                .lifecyclePolicies(lifecycle -> lifecycle.transitionToIA("AFTER_90_DAYS")));
        efs.updateFileSystemProtection(request -> request.fileSystemId(id).replicationOverwriteProtection("DISABLED"));
        efs.tagResource(request -> request.resourceId(id).tags(tag -> tag.key("team").value("blue")));
        List<String> outside = settings(efs, id);

        deploy("UpdateStack", caller(STACKS_ONLY, allow("elasticfilesystem:UpdateFileSystem")),
                template.replace("bursting", "elastic"), "UPDATE_COMPLETE");

        assertEquals("elastic", efs.describeFileSystems().fileSystems().getFirst().throughputModeAsString());
        assertEquals(outside, settings(efs, id));
        efs.close();
    }

    @Test
    void aUserPoolKeepsTheSettingsThatAnUpdateLeaves() {
        String template = resource("AWS::Cognito::UserPool", """
                "UserPoolName":"kept","DeletionProtection":"ACTIVE","MfaConfiguration":"ON",
                "EnabledMfas":["SOFTWARE_TOKEN_MFA"],"Policies":{"PasswordPolicy":{"MinimumLength":12}},
                "UserPoolTags":{"team":"red"}""");
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        String id = cognito("ListUserPools", "\"MaxResults\":10").getString("UserPools[0].Id");
        String pool = "\"UserPoolId\":\"" + id + "\"";
        cognito("SetUserPoolMfaConfig", pool + ",\"MfaConfiguration\":\"OPTIONAL\","
                + "\"SoftwareTokenMfaConfiguration\":{\"Enabled\":true}");
        cognito("UpdateUserPool", pool + ",\"DeletionProtection\":\"INACTIVE\",\"MfaConfiguration\":\"OPTIONAL\","
                + "\"Policies\":{\"PasswordPolicy\":{\"MinimumLength\":8}}");
        List<String> outside = poolSettings(pool);

        String retagged = template.replace("\"red\"", "\"blue\"");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("cognito-idp:TagResource")), retagged, "UPDATE_COMPLETE");
        assertEquals(Map.of("team", "blue"),
                StackTags.others(cognito("DescribeUserPool", pool).getMap("UserPool.UserPoolTags")));
        assertEquals(outside, poolSettings(pool));

        deploy("UpdateStack", caller(STACKS_ONLY, allow("cognito-idp:UpdateUserPool")),
                retagged.replace("\"MinimumLength\":12", "\"MinimumLength\":14"), "UPDATE_COMPLETE");
        assertEquals("OPTIONAL", cognito("GetUserPoolMfaConfig", pool).getString("MfaConfiguration"));
        cognito("UpdateUserPool", pool + ",\"DeletionProtection\":\"INACTIVE\"");
    }

    private JsonPath cognito(String action, String members) {
        return given().header("Authorization", EnforcementFixtures.auth(account, "cognito-idp"))
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + action)
                .contentType("application/x-amz-json-1.1").body("{" + members + "}").post("/").then().statusCode(200)
                .extract().jsonPath();
    }

    private List<String> poolSettings(String pool) {
        JsonPath described = cognito("DescribeUserPool", pool);
        return Stream.<Object>of(described.get("UserPool.DeletionProtection"), described.get("UserPool.Policies"),
                cognito("GetUserPoolMfaConfig", pool).getMap("$")).map(Object::toString).toList();
    }

    private static List<String> settings(EfsClient efs, String id) {
        FileSystemDescription system = efs.describeFileSystems().fileSystems().getFirst();
        return Stream.of(system.fileSystemProtection(), system.tags(),
                efs.describeBackupPolicy(request -> request.fileSystemId(id)),
                efs.describeFileSystemPolicy(request -> request.fileSystemId(id)),
                efs.describeLifecycleConfiguration(request -> request.fileSystemId(id))).map(Object::toString).toList();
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
