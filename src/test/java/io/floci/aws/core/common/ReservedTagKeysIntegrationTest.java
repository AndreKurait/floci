package io.floci.aws.core.common;

import io.floci.aws.services.apigateway.AwsServiceRouter;
import io.floci.aws.services.apigateway.IntegrationCaller;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.PartitionMatrix;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StepFunctionsExecutions;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tag key that begins with {@code aws:} belongs to AWS, so a caller who sets one could satisfy or dodge a condition
 * on {@code aws:ResourceTag}. Each protocol family refuses it when it tags a resource, when it creates one with tags
 * and when it untags, and a key that only contains the prefix is not touched.
 */
@QuarkusTest
class ReservedTagKeysIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";

    @Inject
    AwsServiceRouter router;

    @Inject
    S3Service s3Service;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    // ── query protocol ──────────────────────────────────────────────────────

    @Test
    void snsRefusesAReservedKeyAtCreateAtTagAndAtUntag() {
        String name = unique("rk-sns");
        query("sns", "Action=CreateTopic&Name=" + name + "&Tags.member.1.Key=aws:x&Tags.member.1.Value=v")
                .then().statusCode(400).body(containsString("<Code>InvalidParameter</Code>"));

        String arn = query("sns", "Action=CreateTopic&Name=" + name
                + "&Tags.member.1.Key=team-aws:owner&Tags.member.1.Value=v")
                .then().statusCode(200).extract().xmlPath().getString("CreateTopicResponse.CreateTopicResult.TopicArn");

        query("sns", "Action=TagResource&ResourceArn=" + arn + "&Tags.member.1.Key=AWS:Owner&Tags.member.1.Value=v")
                .then().statusCode(400).body(containsString("<Code>InvalidParameter</Code>"));
        query("sns", "Action=UntagResource&ResourceArn=" + arn + "&TagKeys.member.1=aws:x")
                .then().statusCode(400).body(containsString("<Code>InvalidParameter</Code>"));
        query("sns", "Action=ListTagsForResource&ResourceArn=" + arn)
                .then().statusCode(200).body(not(containsString("AWS:Owner"))).body(containsString("team-aws:owner"));
    }

    @Test
    void cloudFormationRefusesAReservedStackTagAtCreateAndAtUpdate() {
        String stack = unique("rk-cfn");
        String template = "TemplateBody=" + URLEncoder.encode(
                "{\"Resources\":{\"Q\":{\"Type\":\"AWS::SQS::Queue\"}}}", StandardCharsets.UTF_8);
        query("cloudformation", "Action=CreateStack&StackName=" + stack + "&" + template
                + "&Tags.member.1.Key=aws:x&Tags.member.1.Value=v")
                .then().statusCode(400)
                .body(containsString("<Code>ValidationError</Code>"))
                .body(containsString("aws: prefixed tag key names are not allowed for external use."));
        query("cloudformation", "Action=DescribeStacks&StackName=" + stack)
                .then().statusCode(400).body(containsString("does not exist"));

        query("cloudformation", "Action=CreateStack&StackName=" + stack + "&" + template
                + "&Tags.member.1.Key=team-aws:owner&Tags.member.1.Value=v")
                .then().statusCode(200);
        query("cloudformation", "Action=UpdateStack&StackName=" + stack + "&" + template
                + "&Tags.member.1.Key=AWS:x&Tags.member.1.Value=v")
                .then().statusCode(400).body(containsString("<Code>ValidationError</Code>"));
    }

    @Test
    void aCloudControlCreateWithAReservedTagKeyFailsWithTheServicesAnswer() throws Exception {
        String desired = MAPPER.createObjectNode().put("QueueName", unique("rk-cc"))
                .set("Tags", MAPPER.createArrayNode().add(MAPPER.createObjectNode()
                        .put("Key", "aws:x").put("Value", "v")))
                .toString();
        String body = MAPPER.createObjectNode().put("TypeName", "AWS::SQS::Queue").put("DesiredState", desired)
                .toString();
        String token = cloudControl("CloudApiService.CreateResource", body)
                .then().statusCode(200).extract().path("ProgressEvent.RequestToken");

        Response progress = null;
        for (int i = 0; i < 60; i++) {
            progress = cloudControl("CloudApiService.GetResourceRequestStatus", "{\"RequestToken\":\"" + token + "\"}");
            if (!"IN_PROGRESS".equals(progress.path("ProgressEvent.OperationStatus"))) {
                break;
            }
            Thread.sleep(500);
        }
        assertEquals("FAILED", progress.path("ProgressEvent.OperationStatus"), progress.asString());
        assertTrue(progress.path("ProgressEvent.StatusMessage").toString()
                .contains("Caller is an end user and not allowed to mutate system tags"), progress.asString());
    }

    // ── JSON protocols ──────────────────────────────────────────────────────

    @Test
    void sqsRefusesAReservedKeyAtCreateAtTagAndAtUntag() {
        String name = unique("rk-sqs");
        json("sqs", "AmazonSQS.CreateQueue", "application/x-amz-json-1.0",
                "{\"QueueName\":\"" + name + "\",\"tags\":{\"aws:x\":\"v\"}}")
                .then().statusCode(400).body(containsString("InvalidParameterValue"));

        String url = json("sqs", "AmazonSQS.CreateQueue", "application/x-amz-json-1.0",
                "{\"QueueName\":\"" + name + "\",\"tags\":{\"team-aws:owner\":\"v\"}}")
                .then().statusCode(200).extract().path("QueueUrl");

        json("sqs", "AmazonSQS.TagQueue", "application/x-amz-json-1.0",
                "{\"QueueUrl\":\"" + url + "\",\"Tags\":{\"AWS:x\":\"v\"}}")
                .then().statusCode(400).body(containsString("InvalidParameterValue"));
        json("sqs", "AmazonSQS.UntagQueue", "application/x-amz-json-1.0",
                "{\"QueueUrl\":\"" + url + "\",\"TagKeys\":[\"aws:x\"]}")
                .then().statusCode(400).body(containsString("InvalidParameterValue"));
    }

    @Test
    void kmsRefusesAReservedKeyAtCreateAndAtTag() {
        json("kms", "TrentService.CreateKey", "application/x-amz-json-1.1",
                "{\"Tags\":[{\"TagKey\":\"aws:x\",\"TagValue\":\"v\"}]}")
                .then().statusCode(400).body(containsString("TagException"))
                .body(containsString("Tags beginning with aws: are reserved"));

        String keyId = json("kms", "TrentService.CreateKey", "application/x-amz-json-1.1",
                "{\"Tags\":[{\"TagKey\":\"team-aws:owner\",\"TagValue\":\"v\"}]}")
                .then().statusCode(200).extract().path("KeyMetadata.KeyId");
        json("kms", "TrentService.TagResource", "application/x-amz-json-1.1",
                "{\"KeyId\":\"" + keyId + "\",\"Tags\":[{\"TagKey\":\"Aws:x\",\"TagValue\":\"v\"}]}")
                .then().statusCode(400).body(containsString("TagException"));
        json("kms", "TrentService.UntagResource", "application/x-amz-json-1.1",
                "{\"KeyId\":\"" + keyId + "\",\"TagKeys\":[\"aws:x\"]}")
                .then().statusCode(400).body(containsString("TagException"));
    }

    @Test
    void cloudWatchLogsRefusesAReservedKeyAtCreateAndTheGroupIsNotMade() {
        String group = "/rk/" + unique("logs");
        json("logs", "Logs_20140328.CreateLogGroup", "application/x-amz-json-1.1",
                "{\"logGroupName\":\"" + group + "\",\"tags\":{\"aws:x\":\"v\"}}")
                .then().statusCode(400).body(containsString("InvalidParameterException"));
        json("logs", "Logs_20140328.DescribeLogGroups", "application/x-amz-json-1.1",
                "{\"logGroupNamePrefix\":\"" + group + "\"}")
                .then().statusCode(200).body(not(containsString(group)));
    }

    @Test
    void theTaggingApiRefusesAReservedKeyAtTagAndAtUntag() {
        String arn = "arn:aws:sns:us-east-1:" + ACCOUNT + ":" + unique("rk-tag");
        json("tagging", "ResourceGroupsTaggingAPI_20170126.TagResources", "application/x-amz-json-1.1",
                "{\"ResourceARNList\":[\"" + arn + "\"],\"Tags\":{\"aws:x\":\"v\"}}")
                .then().statusCode(400).body(containsString("InvalidParameterException"))
                .body(containsString("The caller isn't allowed to modify system tags."));
        json("tagging", "ResourceGroupsTaggingAPI_20170126.UntagResources", "application/x-amz-json-1.1",
                "{\"ResourceARNList\":[\"" + arn + "\"],\"TagKeys\":[\"AWS:x\"]}")
                .then().statusCode(400).body(containsString("InvalidParameterException"));
    }

    // ── REST protocols ──────────────────────────────────────────────────────

    @Test
    void s3RefusesAReservedKeyOnTheBucketAndOnTheObjectAndKeepsTheTagSet() {
        String bucket = unique("rk-s3");
        signed("s3").put("/" + bucket).then().statusCode(200);
        signed("s3").contentType("application/xml")
                .body("<Tagging><TagSet><Tag><Key>aws:x</Key><Value>v</Value></Tag></TagSet></Tagging>")
                .put("/" + bucket + "?tagging")
                .then().statusCode(400).body(containsString("<Code>InvalidTag</Code>"));
        signed("s3").get("/" + bucket + "?tagging").then().statusCode(404);

        signed("s3").header("x-amz-tagging", "AWS:x=v").body("data").put("/" + bucket + "/k")
                .then().statusCode(400).body(containsString("<Code>InvalidTag</Code>"));
        signed("s3").header("x-amz-tagging", "team-aws:owner=v").body("data").put("/" + bucket + "/k")
                .then().statusCode(200);
    }

    @Test
    void aBucketTagSetKeepsTheSystemTagsItAlreadyHasAndRefusesANewOneOrAChangedOne() {
        String bucket = unique("rk-s3-sys");
        signed("s3").put("/" + bucket).then().statusCode(200);
        s3Service.putBucketTaggingOutsideAbac(bucket, Map.of("aws:cloudformation:stack-name", "stack"));

        signed("s3").contentType("application/xml")
                .body(tagging("aws:cloudformation:stack-name", "stack", "team:owner", "v"))
                .put("/" + bucket + "?tagging")
                .then().statusCode(204);
        signed("s3").contentType("application/xml")
                .body(tagging("aws:cloudformation:stack-name", "other"))
                .put("/" + bucket + "?tagging")
                .then().statusCode(400).body(containsString("<Code>InvalidTag</Code>"));
        signed("s3").contentType("application/xml")
                .body(tagging("aws:cloudformation:stack-name", "stack", "aws:new", "v"))
                .put("/" + bucket + "?tagging")
                .then().statusCode(400).body(containsString("<Code>InvalidTag</Code>"));
        signed("s3").get("/" + bucket + "?tagging").then().statusCode(200)
                .body(containsString("aws:cloudformation:stack-name")).body(containsString("team:owner"));
    }

    @Test
    void apiGatewayRefusesAReservedKeyAtCreate() {
        signed("apigateway").contentType("application/json")
                .body("{\"name\":\"" + unique("rk-api") + "\",\"tags\":{\"aws:x\":\"v\"}}")
                .post("/restapis")
                .then().statusCode(400)
                .body(containsString("Invalid tag key. Tag keys cannot start with 'aws:' (case insensitive)"));
        signed("apigateway").contentType("application/json")
                .body("{\"name\":\"" + unique("rk-api") + "\",\"tags\":{\"team-aws:owner\":\"v\"}}")
                .post("/restapis")
                .then().statusCode(201);
    }

    // ── a request that is made inside Floci ─────────────────────────────────

    @Test
    void anApiGatewayIntegrationIsRefusedAsTheServiceCalledDirectlyIs() throws Exception {
        IntegrationCaller caller = IntegrationCaller.of(null, null,
                "arn:aws:execute-api:us-east-1:" + ACCOUNT + ":abc/test/POST/x", ACCOUNT);
        AwsException json = assertThrows(AwsException.class, () -> router.invoke("kms", "CreateKey",
                MAPPER.readTree("{\"Tags\":[{\"TagKey\":\"aws:x\",\"TagValue\":\"v\"}]}"), "us-east-1", caller));
        assertEquals("TagException", json.getErrorCode());

        AwsException monitoring = assertThrows(AwsException.class, () -> router.invoke("monitoring", "TagResource",
                MAPPER.readTree("{\"ResourceARN\":\"arn:aws:cloudwatch:us-east-1:" + ACCOUNT
                        + ":alarm:x\",\"Tags\":[{\"Key\":\"aws:x\",\"Value\":\"v\"}]}"), "us-east-1", caller));
        assertEquals("AccessDenied", monitoring.getErrorCode());

        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        form.add("Action", "CreateTopic");
        form.add("Name", unique("rk-apigw"));
        form.add("Tags.member.1.Key", "AWS:x");
        form.add("Tags.member.1.Value", "v");
        AwsException query = assertThrows(AwsException.class,
                () -> router.invokeQuery("sns", form, "us-east-1", caller));
        assertEquals("InvalidParameter", query.getErrorCode());

        assertEquals(200, router.invoke("kms", "CreateKey",
                MAPPER.readTree("{\"Tags\":[{\"TagKey\":\"team-aws:owner\",\"TagValue\":\"v\"}]}"), "us-east-1", caller)
                .getStatus());
    }

    @Test
    void aStateMachineTaskIsRefusedAsTheServiceCalledDirectlyIs() {
        Response refused = StepFunctionsExecutions.runInRegion("us-east-1", createStackTask(unique("rk-sfn"), "aws:x"));
        assertEquals("FAILED", refused.jsonPath().getString("status"));
        assertEquals("CloudFormation.ValidationErrorException", refused.jsonPath().getString("error"));

        Response allowed = StepFunctionsExecutions.runInRegion("us-east-1",
                createStackTask(unique("rk-sfn"), "team-aws:owner"));
        assertEquals("SUCCEEDED", allowed.jsonPath().getString("status"));
    }

    @Test
    void anEmrCreateClusterTaskIsRefusedAsItsRunJobFlowIs() {
        Response refused = StepFunctionsExecutions.runInRegion("us-east-1", """
                {"StartAt":"Make","States":{"Make":{"Type":"Task",
                 "Resource":"arn:aws:states:::aws-sdk:elasticmapreduce:createCluster",
                 "Parameters":{"Name":"%s","Tags":[{"Key":"aws:x","Value":"v"}]},"End":true}}}
                """.formatted(unique("rk-emr")));
        assertEquals("FAILED", refused.jsonPath().getString("status"));
        assertEquals("Elasticmapreduce.ValidationException", refused.jsonPath().getString("error"));
    }

    private static Response cloudControl(String target, String body) {
        return signed("cloudcontrol").header("X-Amz-Target", target)
                .contentType("application/x-amz-json-1.0").body(body).post("/");
    }

    private static String tagging(String... keysAndValues) {
        StringBuilder tags = new StringBuilder();
        for (int i = 0; i < keysAndValues.length; i += 2) {
            tags.append("<Tag><Key>").append(keysAndValues[i]).append("</Key><Value>")
                    .append(keysAndValues[i + 1]).append("</Value></Tag>");
        }
        return "<Tagging><TagSet>" + tags + "</TagSet></Tagging>";
    }

    private static String createStackTask(String stack, String tagKey) {
        return """
                {"StartAt":"Make","States":{"Make":{"Type":"Task",
                 "Resource":"arn:aws:states:::aws-sdk:cloudformation:createStack",
                 "Parameters":{"StackName":"%s",
                  "TemplateBody":"{\\"Resources\\":{\\"Q\\":{\\"Type\\":\\"AWS::SQS::Queue\\"}}}",
                  "Tags":[{"Key":"%s","Value":"v"}]},"End":true}}}
                """.formatted(stack, tagKey);
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static RequestSpecification signed(String service) {
        return given().header("Authorization", PartitionMatrix.sigV4Auth("us-east-1", service));
    }

    private static Response query(String service, String form) {
        return signed(service).contentType("application/x-www-form-urlencoded").body(form).post("/");
    }

    private static Response json(String service, String target, String contentType, String body) {
        return signed(service).header("X-Amz-Target", target).contentType(contentType).body(body).post("/");
    }
}
