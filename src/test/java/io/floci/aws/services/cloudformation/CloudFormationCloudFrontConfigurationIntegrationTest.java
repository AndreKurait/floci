package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.CloudFrontException;
import software.amazon.awssdk.services.cloudfront.model.ContinuousDeploymentPolicyConfig;
import software.amazon.awssdk.services.cloudfront.model.FieldLevelEncryptionConfig;
import software.amazon.awssdk.services.cloudfront.model.FieldLevelEncryptionProfileConfig;
import software.amazon.awssdk.services.cloudfront.model.RealtimeLogConfig;
import software.amazon.awssdk.services.s3.S3Client;

import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The CloudFront types that a distribution or a function names: origin access identities, continuous deployment
 * policies, field-level encryption, real-time logs, additional metrics and key value stores.
 */
@QuarkusTest
class CloudFormationCloudFrontConfigurationIntegrationTest {

    private static final String WEIGHT = """
            "Enabled": true, "StagingDistributionDnsNames": ["one.cloudfront.net"],
            "TrafficConfig": {"Type": "SingleWeight", "SingleWeightConfig": {"Weight": 0.1,
              "SessionStickinessConfig": {"IdleTTL": 300, "MaximumTTL": 600}}}""";
    private static final String HEADER = """
            "Enabled": false, "StagingDistributionDnsNames": ["two.cloudfront.net"],
            "TrafficConfig": {"Type": "SingleHeader",
              "SingleHeaderConfig": {"Header": "aws-cf-cd-stage", "Value": "two"}}""";
    private static final String OLDER = """
            "Enabled": true, "StagingDistributionDnsNames": ["one.cloudfront.net"], "Type": "SingleWeight",
            "SingleWeightPolicyConfig": {"Weight": 0.1,
              "SessionStickinessConfig": {"IdleTTL": 300, "MaximumTTL": 600}}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-cloudfront-config");

    @Inject
    CloudFrontService cloudFrontService;

    @Test
    void whatADistributionNamesChangesInPlaceAndRollsBack() throws Exception {
        String key = publicKey();
        Stack created = stack.create(names(key, "one", WEIGHT, "card", ""));
        assertEquals(output(created, "Identity"), output(created, "IdentityId"));
        String canonicalUser = output(created, "IdentityUser");
        assertTrue(canonicalUser.matches("[0-9a-f]+"), canonicalUser);
        String profile = output(created, "Profile");
        assertEquals(cloudFrontService.arn("field-level-encryption-profile/" + output(created, "ProfileId")), profile);
        assertEquals(cloudFrontService.arn("field-level-encryption-config/" + output(created, "EncryptionId")),
                output(created, "Encryption"));
        assertNames(created, "one", "card");
        assertWeight(deployment(created));

        String failing = CfnStackWaits.failingResourceAfter("Encryption");
        stack.update(names(key, "two", HEADER, "name", failing), "UPDATE_ROLLBACK_COMPLETE");
        assertNames(created, "one", "card");
        assertWeight(deployment(created));

        Stack updated = stack.update(names(key, "two", HEADER, "name", ""), "UPDATE_COMPLETE");
        for (String name : List.of("Identity", "IdentityUser", "Deployment", "Profile", "Encryption")) {
            assertEquals(output(created, name), output(updated, name), name);
        }
        assertNames(updated, "two", "name");
        ContinuousDeploymentPolicyConfig header = deployment(updated);
        assertEquals(false, header.enabled());
        assertEquals(List.of("two.cloudfront.net"), header.stagingDistributionDnsNames().items());
        assertEquals("SingleHeader", header.trafficConfig().typeAsString());
        assertEquals("aws-cf-cd-stage", header.trafficConfig().singleHeaderConfig().header());
        assertEquals("two", header.trafficConfig().singleHeaderConfig().value());
        assertNull(header.trafficConfig().singleWeightConfig());

        stack.update(names(key, "two", OLDER, "name", ""), "UPDATE_COMPLETE");
        assertWeight(deployment(updated));

        CfnStackWaits.deleteStack(stack.name());
        assertGone("NoSuchCloudFrontOriginAccessIdentity", () -> cloudFront()
                .getCloudFrontOriginAccessIdentity(request -> request.id(output(updated, "IdentityId"))));
        assertGone("NoSuchContinuousDeploymentPolicy", () -> deployment(updated));
        assertGone("NoSuchFieldLevelEncryptionConfig", () -> encryption(updated));
        assertGone("NoSuchFieldLevelEncryptionProfile", () -> profile(updated));
    }

    @Test
    void logsAndMetricsBelongToOneStack() {
        String logs = stack.name() + "-logs";
        Stack created = stack.create(monitoring(logs, "One", 10, "\"timestamp\"", "Enabled", ""));
        String distribution = output(created, "Distribution");
        assertEquals(distribution, output(created, "Metrics"));
        assertEquals(output(created, "Logs"), output(created, "LogsArn"));
        assertLogs(created, "One", 10, List.of("timestamp"));
        assertEquals("Enabled", metrics(distribution));

        String failing = CfnStackWaits.failingResourceAfter("Metrics");
        String changed = "\"timestamp\", \"c-ip\"";
        stack.update(monitoring(logs, "Two", 20, changed, "Disabled", failing), "UPDATE_ROLLBACK_COMPLETE");
        assertLogs(created, "One", 10, List.of("timestamp"));
        assertEquals("Enabled", metrics(distribution));
        Stack updated = stack.update(monitoring(logs, "Two", 20, changed, "Disabled", ""), "UPDATE_COMPLETE");
        assertEquals(output(created, "Logs"), output(updated, "Logs"));
        assertLogs(updated, "Two", 20, List.of("timestamp", "c-ip"));
        assertEquals("Disabled", metrics(distribution));

        assertTaken("{\"Resources\": {\"Second\": " + subscription('"' + distribution + '"', "Enabled") + "}}");
        assertTaken("{\"Resources\": {\"Second\": " + logConfig(logs, 1, "\"timestamp\"",
                "\"arn:aws:iam::000000000000:role/logs\"", "\"arn:aws:kinesis:us-east-1:000000000000:stream/logs\"")
                + "}}");
        assertEquals("Disabled", metrics(distribution));
        assertLogs(updated, "Two", 20, List.of("timestamp", "c-ip"));

        CfnStackWaits.deleteStack(stack.name());
        assertGone("NoSuchRealtimeLogConfig", () -> logs(updated));
    }

    @Test
    void aStoreIsFilledFromS3OnceAndServesAFunction() {
        String bucket = stack.name();
        S3Client s3 = stack.client(S3Client.builder().forcePathStyle(true));
        s3.createBucket(request -> request.bucket(bucket));
        s3.putObject(request -> request.bucket(bucket).key("pairs.json"), RequestBody.fromString("""
                {"data": [{"key": "home", "value": "/index.html"}, {"key": "old", "value": "/new"}]}"""));
        s3.putObject(request -> request.bucket(bucket).key("twice.json"), RequestBody.fromString("""
                {"data": [{"key": "home", "value": "/index.html"}, {"key": "home", "value": "/new"}]}"""));
        try {
            String name = stack.name() + "-store";
            String associated = "\"KeyValueStoreAssociations\": [{\"KeyValueStoreARN\": {\"Fn::GetAtt\": "
                    + "[\"Store\", \"Arn\"]}}],";
            Stack created = stack.create(store(name, "\"Comment\": \"one\",", "pairs.json", "a", associated, ""));
            assertEquals(name, output(created, "Store"));
            assertEquals("READY", output(created, "StoreStatus"));
            assertStore(name, "one", "a");
            assertEquals(List.of(output(created, "StoreArn")), stores(name));

            String failing = CfnStackWaits.failingResourceAfter("Function");
            stack.update(store(name, "", "pairs.json", "b", "", failing), "UPDATE_ROLLBACK_COMPLETE");
            assertStore(name, "one", "a");
            assertEquals(List.of(output(created, "StoreArn")), stores(name));
            stack.update(store(name, "\"Comment\": \"two\",", "twice.json", "b", associated, ""),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack.name()),
                    containsString("Updates are not supported for property ImportSource"));
            assertStore(name, "one", "a");

            Stack updated = stack.update(store(name, "", "pairs.json", "b", "", ""), "UPDATE_COMPLETE");
            assertEquals(output(created, "StoreId"), output(updated, "StoreId"));
            assertStore(name, "", "b");
            assertEquals(List.of(), stores(name));

            String twice = stack.name() + "-twice";
            assertRefused(store(twice, "", "twice.json", "a", "", ""), "each key once");
            assertTaken(store(name, "", "pairs.json", "a", "", ""));
            Stack renamed = stack.update(store(twice, "", "pairs.json", "b", "", ""), "UPDATE_COMPLETE");
            assertNotEquals(output(updated, "StoreId"), output(renamed, "StoreId"));
            assertStore(twice, "", "b");
            assertGone("EntityNotFound", () -> cloudFront().describeKeyValueStore(request -> request.name(name)));
        } finally {
            s3.deleteObject(request -> request.bucket(bucket).key("pairs.json"));
            s3.deleteObject(request -> request.bucket(bucket).key("twice.json"));
            s3.deleteBucket(request -> request.bucket(bucket));
        }
    }

    private void assertTaken(String template) {
        assertRefused(template, "already exists");
    }

    private void assertRefused(String template, String reason) {
        String second = stack.name() + "-second";
        CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()), second, template, "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(second), containsString(reason));
        CfnStackWaits.deleteStack(second);
    }

    private static void assertGone(String code, Executable read) {
        assertEquals(code, assertThrows(CloudFrontException.class, read).awsErrorDetails().errorCode());
    }

    private CloudFrontClient cloudFront() {
        return stack.client(CloudFrontClient.builder());
    }

    private void assertNames(Stack from, String comment, String field) {
        assertEquals(comment, cloudFront().getCloudFrontOriginAccessIdentity(request -> request
                .id(output(from, "IdentityId"))).cloudFrontOriginAccessIdentity()
                .cloudFrontOriginAccessIdentityConfig().comment());
        FieldLevelEncryptionProfileConfig profile = profile(from);
        assertEquals(comment, profile.comment());
        assertEquals(List.of(field), profile.encryptionEntities().items().getFirst().fieldPatterns().items());
        assertEquals(output(from, "Key"), profile.encryptionEntities().items().getFirst().publicKeyId());
        FieldLevelEncryptionConfig encryption = encryption(from);
        assertEquals(comment, encryption.comment());
        assertEquals(field, encryption.queryArgProfileConfig().queryArgProfiles().items().getFirst().queryArg());
        assertEquals(output(from, "ProfileId"), encryption.contentTypeProfileConfig().contentTypeProfiles().items()
                .getFirst().profileId());
    }

    private static void assertWeight(ContinuousDeploymentPolicyConfig policy) {
        assertEquals(true, policy.enabled());
        assertEquals(List.of("one.cloudfront.net"), policy.stagingDistributionDnsNames().items());
        assertEquals("SingleWeight", policy.trafficConfig().typeAsString());
        assertEquals(0.1f, policy.trafficConfig().singleWeightConfig().weight());
        assertEquals(300, policy.trafficConfig().singleWeightConfig().sessionStickinessConfig().idleTTL());
        assertEquals(600, policy.trafficConfig().singleWeightConfig().sessionStickinessConfig().maximumTTL());
        assertNull(policy.trafficConfig().singleHeaderConfig());
    }

    private ContinuousDeploymentPolicyConfig deployment(Stack from) {
        return cloudFront().getContinuousDeploymentPolicy(request -> request.id(output(from, "Deployment")))
                .continuousDeploymentPolicy().continuousDeploymentPolicyConfig();
    }

    private FieldLevelEncryptionConfig encryption(Stack from) {
        return cloudFront().getFieldLevelEncryptionConfig(request -> request.id(output(from, "EncryptionId")))
                .fieldLevelEncryptionConfig();
    }

    private FieldLevelEncryptionProfileConfig profile(Stack from) {
        return cloudFront().getFieldLevelEncryptionProfileConfig(request -> request.id(output(from, "ProfileId")))
                .fieldLevelEncryptionProfileConfig();
    }

    private void assertLogs(Stack from, String target, long rate, List<String> fields) {
        RealtimeLogConfig logs = logs(from);
        assertEquals(rate, logs.samplingRate());
        assertEquals(fields, logs.fields());
        assertEquals("Kinesis", logs.endPoints().getFirst().streamType());
        assertEquals(output(from, "Role" + target), logs.endPoints().getFirst().kinesisStreamConfig().roleARN());
        assertEquals(output(from, "Stream" + target), logs.endPoints().getFirst().kinesisStreamConfig().streamARN());
    }

    private RealtimeLogConfig logs(Stack from) {
        return cloudFront().getRealtimeLogConfig(request -> request.arn(output(from, "Logs"))).realtimeLogConfig();
    }

    private String metrics(String distribution) {
        return cloudFront().getMonitoringSubscription(request -> request.distributionId(distribution))
                .monitoringSubscription().realtimeMetricsSubscriptionConfig()
                .realtimeMetricsSubscriptionStatusAsString();
    }

    private void assertStore(String name, String comment, String tag) {
        assertEquals(comment, cloudFrontService.describeKeyValueStore(name).getComment());
        assertEquals(Map.of("home", "/index.html", "old", "/new"),
                cloudFrontService.describeKeyValueStore(name).getItems());
        assertEquals(Map.of("Tag", tag), cloudFrontService.listTagsForResource(
                cloudFrontService.describeKeyValueStore(name).getArn()));
    }

    /** The stores that the live stage of the function named like the stack's first store may read. */
    private List<String> stores(String name) {
        return cloudFrontService.describeFunction(name, "LIVE").getKeyValueStoreArns();
    }

    private static String publicKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        String pem = "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, new byte[]{'\n'})
                .encodeToString(generator.generateKeyPair().getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----\n";
        return pem.replace("\n", "\\n");
    }

    private String names(String key, String comment, String deployment, String field, String more) {
        return """
                {"Resources": {
                  "Identity": {"Type": "AWS::CloudFront::CloudFrontOriginAccessIdentity", "Properties": {
                    "CloudFrontOriginAccessIdentityConfig": {"Comment": "%3$s"}}},
                  "Deployment": {"Type": "AWS::CloudFront::ContinuousDeploymentPolicy", "Properties": {
                    "ContinuousDeploymentPolicyConfig": {%4$s}}},
                  "Key": {"Type": "AWS::CloudFront::PublicKey", "Properties": {"PublicKeyConfig": {"Name": "%1$s",
                    "CallerReference": "%1$s", "EncodedKey": "%2$s"}}},
                  "Profile": {"Type": "AWS::CloudFront::FieldLevelEncryptionProfile", "Properties": {
                    "FieldLevelEncryptionProfileConfig": {"Name": "%1$s", "CallerReference": "%1$s",
                      "Comment": "%3$s", "EncryptionEntities": [{"PublicKeyId": {"Ref": "Key"},
                        "ProviderId": "cards", "FieldPatterns": ["%5$s"]}]}}},
                  "Encryption": {"Type": "AWS::CloudFront::FieldLevelEncryptionConfig", "Properties": {
                    "CallerReference": "%1$s", "Comment": "%3$s",
                    "QueryArgProfileConfig": {"ForwardWhenQueryArgProfileIsUnknown": true,
                      "QueryArgProfiles": [{"QueryArg": "%5$s", "ProfileId": {"Fn::GetAtt": ["Profile", "Id"]}}]},
                    "ContentTypeProfileConfig": {"ForwardWhenContentTypeIsUnknown": false,
                      "ContentTypeProfiles": [{"ContentType": "application/x-www-form-urlencoded",
                        "Format": "URLEncoded", "ProfileId": {"Fn::GetAtt": ["Profile", "Id"]}}]}}}%6$s},
                 "Outputs": {
                  "Identity": {"Value": {"Ref": "Identity"}},
                  "IdentityId": {"Value": {"Fn::GetAtt": ["Identity", "Id"]}},
                  "IdentityUser": {"Value": {"Fn::GetAtt": ["Identity", "S3CanonicalUserId"]}},
                  "Deployment": {"Value": {"Ref": "Deployment"}}, "Key": {"Value": {"Ref": "Key"}},
                  "Profile": {"Value": {"Ref": "Profile"}},
                  "ProfileId": {"Value": {"Fn::GetAtt": ["Profile", "Id"]}},
                  "Encryption": {"Value": {"Ref": "Encryption"}},
                  "EncryptionId": {"Value": {"Fn::GetAtt": ["Encryption", "Id"]}}}}"""
                .formatted(stack.name(), key, comment, deployment, field, more);
    }

    private static String subscription(String distribution, String status) {
        return """
                {"Type": "AWS::CloudFront::MonitoringSubscription", "Properties": {"DistributionId": %s,
                  "MonitoringSubscription": {"RealtimeMetricsSubscriptionConfig": {
                    "RealtimeMetricsSubscriptionStatus": "%s"}}}}""".formatted(distribution, status);
    }

    private static String logConfig(String name, int rate, String fields, String role, String stream) {
        return """
                {"Type": "AWS::CloudFront::RealtimeLogConfig", "Properties": {"Name": "%s", "SamplingRate": %d,
                  "Fields": [%s], "EndPoints": [{"StreamType": "Kinesis",
                    "KinesisStreamConfig": {"RoleArn": %s, "StreamArn": %s}}]}}"""
                .formatted(name, rate, fields, role, stream);
    }

    private static String target(String name) {
        return """
                "Role%1$s": {"Type": "AWS::IAM::Role", "Properties": {"AssumeRolePolicyDocument": {
                  "Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "sts:AssumeRole",
                    "Principal": {"Service": "cloudfront.amazonaws.com"}}]}}},
                "Stream%1$s": {"Type": "AWS::Kinesis::Stream", "Properties": {"ShardCount": 1}}"""
                .formatted(name);
    }

    private static String monitoring(String logs, String target, int rate, String fields, String status, String more) {
        String role = "{\"Fn::GetAtt\": [\"Role" + target + "\", \"Arn\"]}";
        String stream = "{\"Fn::GetAtt\": [\"Stream" + target + "\", \"Arn\"]}";
        return """
                {"Resources": {%s, %s,
                  "Distribution": {"Type": "AWS::CloudFront::Distribution", "Properties": {"DistributionConfig": {
                    "Enabled": true, "Origins": [{"Id": "site", "DomainName": "site.s3.us-east-1.amazonaws.com",
                      "S3OriginConfig": {}}],
                    "DefaultCacheBehavior": {"TargetOriginId": "site", "ViewerProtocolPolicy": "allow-all",
                      "ForwardedValues": {"QueryString": false}}}}},
                  "Logs": %s, "Metrics": %s%s},
                 "Outputs": {"Distribution": {"Value": {"Ref": "Distribution"}},
                  "Metrics": {"Value": {"Ref": "Metrics"}}, "Logs": {"Value": {"Ref": "Logs"}},
                  "LogsArn": {"Value": {"Fn::GetAtt": ["Logs", "Arn"]}},
                  "RoleOne": {"Value": {"Fn::GetAtt": ["RoleOne", "Arn"]}},
                  "RoleTwo": {"Value": {"Fn::GetAtt": ["RoleTwo", "Arn"]}},
                  "StreamOne": {"Value": {"Fn::GetAtt": ["StreamOne", "Arn"]}},
                  "StreamTwo": {"Value": {"Fn::GetAtt": ["StreamTwo", "Arn"]}}}}"""
                .formatted(target("One"), target("Two"), logConfig(logs, rate, fields, role, stream),
                        subscription("{\"Ref\": \"Distribution\"}", status), more);
    }

    private String store(String name, String comment, String file, String tag, String associated, String more) {
        return """
                {"Resources": {
                  "Store": {"Type": "AWS::CloudFront::KeyValueStore", "Properties": {"Name": "%1$s", %2$s
                    "ImportSource": {"SourceType": "S3", "SourceArn": "arn:aws:s3:::%3$s/%4$s"},
                    "Tags": [{"Key": "Tag", "Value": "%5$s"}]}},
                  "Function": {"Type": "AWS::CloudFront::Function", "DependsOn": "Store", "Properties": {
                    "Name": "%1$s", "AutoPublish": true, "FunctionCode": "function handler(event) {}",
                    "FunctionConfig": {%6$s "Comment": "reads", "Runtime": "cloudfront-js-2.0"}}}%7$s},
                 "Outputs": {"Store": {"Value": {"Ref": "Store"}},
                  "StoreArn": {"Value": {"Fn::GetAtt": ["Store", "Arn"]}},
                  "StoreId": {"Value": {"Fn::GetAtt": ["Store", "Id"]}},
                  "StoreStatus": {"Value": {"Fn::GetAtt": ["Store", "Status"]}}}}"""
                .formatted(name, comment, stack.name(), file, tag, associated, more);
    }
}
