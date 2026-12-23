package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.CloudFormationLambdaMissingS3CodeIntegrationTest.CFN_AUTH;
import static io.floci.aws.services.cloudformation.CloudFormationLambdaMissingS3CodeIntegrationTest.createStack;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A stack's resource that sets properties Floci accepts and does not apply still completes, and its
 * {@code CREATE_COMPLETE} and {@code UPDATE_COMPLETE} events name those properties, leaving out one that
 * {@code AWS::NoValue} removed.
 */
@QuarkusTest
class CloudFormationIgnoredPropertiesIntegrationTest {

    @Test
    void aBucketsCreateAndUpdateEventsNameThePropertiesFlociDoesNotApply() {
        String stack = "cfn-ignored-" + Long.toString(System.nanoTime(), 36);

        createStack(stack, template(stack, """
                "LoggingConfiguration": {"LogFilePrefix": "logs/"},
                "MetadataConfiguration": {"JournalTableConfiguration": {}},
                "AccessControl": {"Fn::If": ["Never", "Private", {"Ref": "AWS::NoValue"}]}
                """));
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", CFN_AUTH);
        assertEquals("Floci does not apply these properties of AWS::S3::Bucket: DefaultStorageClass, "
                + "MetadataConfiguration. They were accepted and have no effect.", reason(stack, "Bucket", "CREATE_COMPLETE"));
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true),
                "000000000000", Region.US_EAST_1)) {
            assertEquals(stack, s3.getBucketLogging(request -> request.bucket(stack)).loggingEnabled().targetBucket());
            assertEquals("logs/", s3.getBucketLogging(request -> request.bucket(stack)).loggingEnabled().targetPrefix());
        }

        cfn("UpdateStack", stack).formParam("TemplateBody", template(stack, """
                "MetadataTableConfiguration": {"S3TablesDestination": {}}
                """)).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE", CFN_AUTH);
        assertEquals("Floci does not apply these properties of AWS::S3::Bucket: DefaultStorageClass, "
                + "MetadataTableConfiguration. They were accepted and have no effect.", reason(stack, "Bucket", "UPDATE_COMPLETE"));
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true),
                "000000000000", Region.US_EAST_1)) {
            assertNull(s3.getBucketLogging(request -> request.bucket(stack)).loggingEnabled());
        }

        cfn("DeleteStack", stack).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(stack);
    }

    @Test
    void aValueThatChangesNothingIsNotNamed() {
        String stack = "cfn-no-effect-" + Long.toString(System.nanoTime(), 36);
        String stageKeys = "[{\"RestApiId\": {\"Ref\": \"Api\"}, \"StageName\": {\"Ref\": \"Stage\"}}]";

        createStack(stack, """
                {"Resources": {
                  "Address": {"Type": "AWS::EC2::EIP", "Properties": {"Domain": "vpc"}},
                  "Api": {"Type": "AWS::ApiGateway::RestApi", "Properties": {"Name": "%1$s", "FailOnWarnings": false}},
                  "Method": {"Type": "AWS::ApiGateway::Method", "Properties": {"RestApiId": {"Ref": "Api"},
                    "ResourceId": {"Fn::GetAtt": ["Api", "RootResourceId"]}, "HttpMethod": "GET",
                    "AuthorizationType": "NONE", "ApiKeyRequired": true, "Integration": {"Type": "MOCK"}}},
                  "Deployment": {"Type": "AWS::ApiGateway::Deployment", "DependsOn": "Method",
                    "Properties": {"RestApiId": {"Ref": "Api"}}},
                  "Stage": {"Type": "AWS::ApiGateway::Stage", "Properties": {"RestApiId": {"Ref": "Api"},
                    "DeploymentId": {"Ref": "Deployment"}, "StageName": "live"}},
                  "Key": {"Type": "AWS::ApiGateway::ApiKey", "Properties": {"Enabled": true, "StageKeys": %2$s}},
                  "Plan": {"Type": "AWS::ApiGateway::UsagePlan", "DependsOn": "Stage",
                    "Properties": {"ApiStages": [{"ApiId": {"Ref": "Api"}, "Stage": "live"}]}},
                  "Link": {"Type": "AWS::ApiGateway::UsagePlanKey", "Properties": {"KeyId": {"Ref": "Key"},
                    "KeyType": "API_KEY", "UsagePlanId": {"Ref": "Plan"}}},
                  "KeyWithoutPlan": {"Type": "AWS::ApiGateway::ApiKey",
                    "Properties": {"Enabled": true, "StageKeys": %2$s}}
                }}
                """.formatted(stack, stageKeys));
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", CFN_AUTH);

        for (String logicalId : List.of("Address", "Api", "Key")) {
            assertNull(reason(stack, logicalId, "CREATE_COMPLETE"), logicalId);
        }
        assertEquals("Floci does not apply this property of AWS::ApiGateway::ApiKey: StageKeys. It was accepted and "
                + "has no effect.", reason(stack, "KeyWithoutPlan", "CREATE_COMPLETE"));

        cfn("DeleteStack", stack).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(stack);
    }

    private static String template(String bucketName, String moreProperties) {
        return """
                {
                  "Conditions": {"Never": {"Fn::Equals": ["a", "b"]}},
                  "Resources": {
                    "Bucket": {
                      "Type": "AWS::S3::Bucket",
                      "Properties": {
                        "BucketName": "%s",
                        "DefaultStorageClass": "STANDARD_IA",
                        %s
                      }
                    }
                  }
                }
                """.formatted(bucketName, moreProperties);
    }

    /** The status reason of the resource's event with {@code status}. */
    private static String reason(String stack, String logicalId, String status) {
        String body = cfn("DescribeStackEvents", stack).when().post("/").then().statusCode(200).extract().asString();
        List<Map<String, String>> events = XmlParser.extractGroups(body, "member").stream()
                .filter(event -> logicalId.equals(event.get("LogicalResourceId"))
                        && status.equals(event.get("ResourceStatus")))
                .toList();
        assertEquals(1, events.size(), body);
        return events.get(0).get("ResourceStatusReason");
    }

    private static RequestSpecification cfn(String action, String stack) {
        return given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", CFN_AUTH)
                .formParam("Action", action)
                .formParam("StackName", stack);
    }
}
