package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.WafV2Requests;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;

import java.util.List;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With IAM enforcement on, a stack passes a role to a service only where whoever runs the stack may. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationRolePassIamIntegrationTest {

    private static final String STACKS = """
            {"Effect": "Allow", "NotAction": "iam:PassRole", "Resource": "*"}""";
    private static final String FIRST = "arn:aws:iam::" + ACCOUNT + ":role/first";
    private static final String SECOND = "arn:aws:iam::" + ACCOUNT + ":role/second";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("role-pass-");
    private CloudFormationClient root;
    private CloudFormationClient caller;
    private String user;

    @BeforeEach
    void setUp() {
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        user = uniqueName("cfn-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
    }

    @AfterEach
    void tearDown() {
        CfnStackWaits.deleteStack(root, name);
        root.close();
        caller.close();
    }

    @Test
    void theCallerOfTheStackNeedsToPassTheRoleOfAQuickCreatedIntegration() {
        for (String grants : List.of(STACKS, STACKS + "," + pass(FIRST, "lambda"),
                STACKS + "," + pass(SECOND, "apigateway"))) {
            allow(grants);
            caller.createStack(request -> request.stackName(name).templateBody(template(FIRST)));
            CfnStackWaits.awaitStatus(root, name, "ROLLBACK_COMPLETE");
            assertTrue(reasons().contains("iam:PassRole on resource: " + FIRST), reasons());
            assertEquals(List.of(), credentials());
            CfnStackWaits.deleteStack(root, name);
        }

        allow(STACKS + "," + pass(FIRST, "apigateway"));
        caller.createStack(request -> request.stackName(name).templateBody(template(FIRST)));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
        assertEquals(List.of(FIRST), credentials());

        caller.updateStack(request -> request.stackName(name).templateBody(template(SECOND)));
        CfnStackWaits.awaitStatus(root, name, "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(reasons().contains("iam:PassRole on resource: " + SECOND), reasons());
        assertEquals(List.of(FIRST), credentials());
    }

    @Test
    void theCallerOfTheStackNeedsToPassTheRoleOfABucketsReplication() {
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT,
                Region.US_EAST_1)) {
            String replicas = name + "-replicas";
            s3.createBucket(request -> request.bucket(replicas));
            s3.putBucketVersioning(request -> request.bucket(replicas)
                    .versioningConfiguration(versioning -> versioning.status(BucketVersioningStatus.ENABLED)));
            allow(STACKS + "," + pass(FIRST, "apigateway"));
            caller.createStack(request -> request.stackName(name).templateBody(replicated(FIRST)));
            CfnStackWaits.awaitStatus(root, name, "ROLLBACK_COMPLETE");
            assertTrue(reasons().contains("iam:PassRole on resource: " + FIRST), reasons());
            assertTrue(s3.listBuckets().buckets().stream().noneMatch(bucket -> name.equals(bucket.name())));
            CfnStackWaits.deleteStack(root, name);

            allow(STACKS + "," + pass(FIRST, "s3"));
            caller.createStack(request -> request.stackName(name).templateBody(replicated(FIRST)));
            CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
            assertEquals(FIRST, replicationRole(s3));

            caller.updateStack(request -> request.stackName(name).templateBody(replicated(SECOND)));
            CfnStackWaits.awaitStatus(root, name, "UPDATE_ROLLBACK_COMPLETE");
            assertTrue(reasons().contains("iam:PassRole on resource: " + SECOND), reasons());
            assertEquals(FIRST, replicationRole(s3));
        }
    }

    @Test
    void theCallerOfTheStackNeedsToPassTheRoleOfABucketsAnnotationTableToTheMetadataService() {
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT,
                Region.US_EAST_1)) {
            // A role passed to S3 itself, or the role of another table, is not the annotation table's.
            for (String grants : List.of(STACKS, STACKS + "," + pass(FIRST, "s3"),
                    STACKS + "," + pass(SECOND, "metadata.s3"))) {
                allow(grants);
                caller.createStack(request -> request.stackName(name).templateBody(annotated(FIRST)));
                CfnStackWaits.awaitStatus(root, name, "ROLLBACK_COMPLETE");
                assertTrue(reasons().contains("iam:PassRole on resource: " + FIRST), reasons());
                assertTrue(s3.listBuckets().buckets().stream().noneMatch(bucket -> name.equals(bucket.name())));
                CfnStackWaits.deleteStack(root, name);
            }

            allow(STACKS + "," + pass(FIRST, "metadata.s3"));
            caller.createStack(request -> request.stackName(name).templateBody(annotated(FIRST)));
            CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
            assertTrue(s3.listBuckets().buckets().stream().anyMatch(bucket -> name.equals(bucket.name())));

            caller.updateStack(request -> request.stackName(name).templateBody(annotated(SECOND)));
            CfnStackWaits.awaitStatus(root, name, "UPDATE_ROLLBACK_COMPLETE");
            assertTrue(reasons().contains("iam:PassRole on resource: " + SECOND), reasons());
        }
    }

    private String annotated(String role) {
        return """
                {"Resources": {"Bucket": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%s",
                 "MetadataConfiguration": {
                   "JournalTableConfiguration": {"RecordExpiration": {"Expiration": "DISABLED"}},
                   "AnnotationTableConfiguration": {"ConfigurationState": "ENABLED", "Role": "%s"}}}}}}
                """.formatted(name, role);
    }

    @Test
    void theCallerOfTheStackNeedsToPassTheRoleOfARealtimeLogConfiguration() {
        try (CloudFrontClient cloudFront = AwsTestClients.create(CloudFrontClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            allow(STACKS + "," + pass(FIRST, "s3"));
            caller.createStack(request -> request.stackName(name).templateBody(logged(FIRST)));
            CfnStackWaits.awaitStatus(root, name, "ROLLBACK_COMPLETE");
            assertTrue(reasons().contains("iam:PassRole on resource: " + FIRST), reasons());
            assertEquals(List.of(), logRoles(cloudFront));
            CfnStackWaits.deleteStack(root, name);

            allow(STACKS + "," + pass(FIRST, "cloudfront"));
            caller.createStack(request -> request.stackName(name).templateBody(logged(FIRST)));
            CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
            assertEquals(List.of(FIRST), logRoles(cloudFront));

            caller.updateStack(request -> request.stackName(name).templateBody(logged(SECOND)));
            CfnStackWaits.awaitStatus(root, name, "UPDATE_ROLLBACK_COMPLETE");
            assertTrue(reasons().contains("iam:PassRole on resource: " + SECOND), reasons());
            assertEquals(List.of(FIRST), logRoles(cloudFront));
        }
    }

    private List<String> logRoles(CloudFrontClient cloudFront) {
        return cloudFront.listRealtimeLogConfigs(request -> request.maxItems("100")).realtimeLogConfigs().items()
                .stream().filter(config -> name.equals(config.name())).flatMap(config -> config.endPoints().stream())
                .map(endPoint -> endPoint.kinesisStreamConfig().roleARN()).toList();
    }

    private String logged(String role) {
        return """
                {"Resources": {"Logs": {"Type": "AWS::CloudFront::RealtimeLogConfig", "Properties": {"Name": "%s",
                 "SamplingRate": 1, "Fields": ["timestamp"], "EndPoints": [{"StreamType": "Kinesis",
                 "KinesisStreamConfig": {"RoleArn": "%s",
                                         "StreamArn": "arn:aws:kinesis:us-east-1:%s:stream/logs"}}]}}}}
                """.formatted(name, role, ACCOUNT);
    }

    @Test
    void theCallerOfTheStackNeedsToPassANewRoleOfAWebAcl() {
        allow(STACKS);
        caller.createStack(request -> request.stackName(name).templateBody(protectedBy("", "none")));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
        CfnStackWaits.deleteStack(root, name);

        for (String grants : List.of(STACKS, STACKS + "," + pass(FIRST, "bedrock"))) {
            allow(grants);
            caller.createStack(request -> request.stackName(name).templateBody(protectedBy(guardrail(FIRST), "first")));
            CfnStackWaits.awaitStatus(root, name, "ROLLBACK_COMPLETE");
            assertTrue(reasons().contains("iam:PassRole on resource: " + FIRST), reasons());
            assertEquals(List.of(), webAclIds());
            CfnStackWaits.deleteStack(root, name);
        }

        allow(STACKS + "," + pass(FIRST, "wafv2"));
        caller.createStack(request -> request.stackName(name).templateBody(protectedBy(guardrail(FIRST), "first")));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
        assertTrue(webAcl().contains(FIRST), webAcl());

        // The role it has goes with every change of the web ACL and is not asked for again.
        allow(STACKS);
        caller.updateStack(request -> request.stackName(name).templateBody(protectedBy(guardrail(FIRST), "second")));
        CfnStackWaits.awaitStatus(root, name, "UPDATE_COMPLETE");
        assertTrue(webAcl().contains("second"), webAcl());

        // Another role beside it is the only one asked for, and taking that one away asks for none.
        allow(STACKS + "," + pass(SECOND, "wafv2"));
        caller.updateStack(request -> request.stackName(name).templateBody(
                protectedBy(guardrail(FIRST) + ", " + guardrail("more", 1, SECOND), "both")));
        CfnStackWaits.awaitStatus(root, name, "UPDATE_COMPLETE");
        assertTrue(webAcl().contains(FIRST) && webAcl().contains(SECOND), webAcl());

        allow(STACKS);
        caller.updateStack(request -> request.stackName(name).templateBody(protectedBy(guardrail(FIRST), "second")));
        CfnStackWaits.awaitStatus(root, name, "UPDATE_COMPLETE");
        assertFalse(webAcl().contains(SECOND), webAcl());

        caller.updateStack(request -> request.stackName(name).templateBody(protectedBy(guardrail(SECOND), "third")));
        CfnStackWaits.awaitStatus(root, name, "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(reasons().contains("iam:PassRole on resource: " + SECOND), reasons());
        assertTrue(webAcl().contains(FIRST) && webAcl().contains("second"), webAcl());

        allow(STACKS + "," + pass(SECOND, "wafv2"));
        String failsLater = """
                , "Set": {"Type": "AWS::WAFv2::IPSet", "DependsOn": "Acl", "Properties": {"Scope": "REGIONAL"}}}}""";
        caller.updateStack(request -> request.stackName(name).templateBody(
                protectedBy(guardrail(SECOND), "fourth").strip().replaceFirst("}}$", failsLater)));
        CfnStackWaits.awaitStatus(root, name, "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(reasons().contains("AWS::WAFv2::IPSet requires IPAddressVersion"), reasons());
        assertTrue(webAcl().contains(FIRST) && webAcl().contains("second"), webAcl());

        // Once it is taken off the web ACL outside the stack, the stack gives it a role again.
        allow(STACKS);
        waf("UpdateWebACL", """
                {"Name": "%s", "Scope": "REGIONAL", "Id": "%s", "LockToken": "%s", "DefaultAction": {"Allow": {}},
                 "VisibilityConfig": {"MetricName": "acl", "SampledRequestsEnabled": false,
                  "CloudWatchMetricsEnabled": false}}
                """.formatted(name, webAclIds().getFirst(), readWebAcl().getString("LockToken")));
        caller.updateStack(request -> request.stackName(name).templateBody(protectedBy(guardrail(FIRST), "fifth")));
        CfnStackWaits.awaitStatus(root, name, "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(reasons().contains("iam:PassRole on resource: " + FIRST), reasons());
        assertFalse(webAcl().contains(FIRST), webAcl());
    }

    private String protectedBy(String rules, String description) {
        return """
                {"Resources": {"Acl": {"Type": "AWS::WAFv2::WebACL", "Properties": {"Name": "%s", "Scope": "REGIONAL",
                 "Description": "%s", "DefaultAction": {"Allow": {}}, "VisibilityConfig": {"MetricName": "acl",
                 "SampledRequestsEnabled": false, "CloudWatchMetricsEnabled": false}, "Rules": [%s]}}}}
                """.formatted(name, description, rules);
    }

    private static String guardrail(String role) {
        return guardrail("ai", 0, role);
    }

    private static String guardrail(String rule, int priority, String role) {
        return """
                {"Name": "%s", "Priority": %d, "OverrideAction": {"None": {}}, "VisibilityConfig": {"MetricName": "ai",
                 "SampledRequestsEnabled": false, "CloudWatchMetricsEnabled": false},
                 "Statement": {"ManagedRuleGroupStatement": {"VendorName": "AWS",
                  "Name": "AWSManagedRulesAISecurityRuleSet", "ManagedRuleGroupConfigs": [{"AWSManagedRulesAISecurityRuleSet": {
                    "BedrockGuardrails": {"ProtectRequestOnly": {"RoleArn": "%s"}}}}]}}}
                """.formatted(rule, priority, role);
    }

    private List<String> webAclIds() {
        return waf("ListWebACLs", "{\"Scope\": \"REGIONAL\"}")
                .getList("WebACLs.findAll { it.Name == '" + name + "' }.Id");
    }

    private String webAcl() {
        return readWebAcl().getString("WebACL");
    }

    private JsonPath readWebAcl() {
        return waf("GetWebACL", "{\"Scope\": \"REGIONAL\", \"Name\": \"" + name + "\", \"Id\": \""
                + webAclIds().getFirst() + "\"}");
    }

    private static JsonPath waf(String action, String body) {
        return WafV2Requests.waf(RestAssured.given().header("Authorization", auth(ACCOUNT, "wafv2")), action, body)
                .statusCode(200).extract().jsonPath();
    }

    private String replicationRole(S3Client s3) {
        return s3.getBucketReplication(request -> request.bucket(name)).replicationConfiguration().role();
    }

    private String replicated(String role) {
        return """
                {"Resources": {"Bucket": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%s",
                 "VersioningConfiguration": {"Status": "Enabled"}, "ReplicationConfiguration": {"Role": "%s",
                 "Rules": [{"Id": "rule", "Status": "Enabled", "Prefix": "",
                            "Destination": {"Bucket": "arn:aws:s3:::%s-replicas"}}]}}}}}
                """.formatted(name, role, name);
    }

    private void allow(String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "stacks",
                policyOf(statements));
    }

    private static String pass(String role, String service) {
        return """
                {"Effect": "Allow", "Action": "iam:PassRole", "Resource": "%s",
                 "Condition": {"StringEquals": {"iam:PassedToService": "%s.amazonaws.com"}}}
                """.formatted(role, service);
    }

    private String template(String role) {
        return """
                {"Resources": {"Api": {"Type": "AWS::ApiGatewayV2::Api", "Properties": {"Name": "%s",
                 "ProtocolType": "HTTP", "Target": "arn:aws:lambda:us-east-1:%s:function:handler",
                 "CredentialsArn": "%s"}}}}
                """.formatted(name, ACCOUNT, role);
    }

    /** The roles of the integrations of the stack's API; none when there is no API. */
    private List<String> credentials() {
        List<String> ids = read("/v2/apis").getList("items.findAll { it.name == '" + name + "' }.apiId");
        return ids.stream().flatMap(id -> read("/v2/apis/" + id + "/integrations")
                .<String>getList("items.credentialsArn").stream()).toList();
    }

    private static JsonPath read(String path) {
        return RestAssured.given().header("Authorization", auth(ACCOUNT, "apigateway")).get(path)
                .then().statusCode(200).extract().jsonPath();
    }

    private String reasons() {
        return root.describeStackEvents(request -> request.stackName(name)).stackEvents().stream()
                .map(event -> String.valueOf(event.resourceStatusReason())).collect(Collectors.joining("\n"));
    }
}
