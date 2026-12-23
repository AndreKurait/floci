package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.http.ContentType;
import io.restassured.parsing.Parser;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * End-to-end check that CloudFormation provisions an AWS::Kinesis::Stream for real (into
 * KinesisService) rather than stubbing it. Streams are metadata (no container), so the test is
 * Docker-free.
 */
@QuarkusTest
class CloudFormationKinesisIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";
    private static final String KINESIS_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/kinesis/aws4_request";

    @Test
    void createStackProvisionsStreamVisibleToKinesis() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String streamName = "cfn-stream-" + suffix;
        String stackName = "cfn-kinesis-stack-" + suffix;

        String template = """
                {
                  "Resources": {
                    "Stream": {
                      "Type": "AWS::Kinesis::Stream",
                      "Properties": {
                        "Name": "%s",
                        "ShardCount": 2,
                        "RetentionPeriodHours": 48
                      }
                    }
                  },
                  "Outputs": {
                    "StreamArn": {"Value": {"Fn::GetAtt": ["Stream", "Arn"]}}
                  }
                }
                """.formatted(streamName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        // Stack completes and Fn::GetAtt(Stream, Arn) resolves to the real stream ARN.
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"))
            .body(containsString(":stream/" + streamName));

        // The stream really exists in Kinesis.
        given()
            .config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
            .header("Authorization", KINESIS_AUTH)
            .header("X-Amz-Target", "Kinesis_20131202.DescribeStreamSummary")
            .contentType("application/x-amz-json-1.1")
            .body("{\"StreamName\":\"" + streamName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(streamName))
            .body(containsString("\"RetentionPeriodHours\":48"));
    }

    @Test
    void updateStackReconcilesExistingStreamInsteadOfFailing() {
        // provision() re-runs on every UpdateStack for every resource regardless of whether its
        // properties changed, so a fixed-name stream left unchanged between deploys used to call
        // CreateStream again and roll back with "Stream already exists" (same family of bug as
        // lex00/floci#16).
        String suffix = Long.toString(System.nanoTime(), 36);
        String streamName = "cfn-stream-update-" + suffix;
        String stackName = "cfn-kinesis-update-stack-" + suffix;

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", streamTemplate(streamName, 48))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", streamTemplate(streamName, 72))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>UPDATE_COMPLETE</StackStatus>"))
            .body(not(containsString("ROLLBACK")));

        // The retention change was reconciled in place under the same stream name.
        given()
            .config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
            .header("Authorization", KINESIS_AUTH)
            .header("X-Amz-Target", "Kinesis_20131202.DescribeStreamSummary")
            .contentType("application/x-amz-json-1.1")
            .body("{\"StreamName\":\"" + streamName + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(streamName))
            .body(containsString("\"RetentionPeriodHours\":72"));
    }

    // Catches: a stack that ignores the on-demand settings of its stream, or keeps AUTO after the template dropped it.
    @Test
    void theOnDemandSettingsOfAStackReachTheStream() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stream = "cfn-on-demand-" + suffix;
        String stack = "cfn-on-demand-stack-" + suffix;

        submitStack("CreateStack", stack, onDemandTemplate(stream,
                "\"RecordDistributionStrategy\": \"AUTO\", \"WarmThroughputMiBps\": 100,"));
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", CFN_AUTH);
        kinesis("DescribeStreamSummary", "{\"StreamName\":\"" + stream + "\"}")
            .body("StreamDescriptionSummary.RecordDistributionStrategy", equalTo("AUTO"))
            .body("StreamDescriptionSummary.WarmThroughput.TargetMiBps", equalTo(100));
        kinesis("PutRecord", "{\"StreamName\":\"" + stream + "\",\"Data\":\"eA==\"}")
            .body("ShardId", containsString("shardId-"));

        submitStack("UpdateStack", stack, onDemandTemplate(stream, "\"WarmThroughputMiBps\": 200,"));
        CfnStackWaits.awaitStatus(stack, "UPDATE_COMPLETE", CFN_AUTH);
        kinesis("DescribeStreamSummary", "{\"StreamName\":\"" + stream + "\"}")
            .body("StreamDescriptionSummary.RecordDistributionStrategy", equalTo("USER_PARTITION_KEY"))
            .body("StreamDescriptionSummary.WarmThroughput.TargetMiBps", equalTo(200));
    }

    private static void submitStack(String action, String stack, String template) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stack)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static ValidatableResponse kinesis(String action, String body) {
        return given()
            .config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
            .header("Authorization", KINESIS_AUTH)
            .header("X-Amz-Target", "Kinesis_20131202." + action)
            .contentType("application/x-amz-json-1.1")
            .body(body)
        .when()
            .post("/")
        .then()
            .parser("application/x-amz-json-1.1", Parser.JSON)
            .statusCode(200);
    }

    @Test
    void aStackRegistersAConsumerOfItsStreamAndDeletesBoth() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-kinesis-consumer-" + suffix;
        String template = """
                {
                  "Resources": {
                    "Stream": {"Type": "AWS::Kinesis::Stream", "Properties": {"Name": "%1$s", "ShardCount": 1}},
                    "Consumer": {
                      "Type": "AWS::Kinesis::StreamConsumer",
                      "Properties": {"ConsumerName": "%2$s", "StreamARN": {"Fn::GetAtt": ["Stream", "Arn"]}}
                    }
                  },
                  "Outputs": {
                    "Arn": {"Value": {"Fn::GetAtt": ["Consumer", "ConsumerARN"]}},
                    "Status": {"Value": {"Fn::GetAtt": ["Consumer", "ConsumerStatus"]}}
                  }
                }
                """;

        CfnRequests.deploy("CreateStack", stackName, template.formatted("stream-" + suffix, "first"), CFN_AUTH,
                "CREATE_COMPLETE");
        XmlPath created = CfnRequests.describe(stackName, CFN_AUTH);
        String first = CfnRequests.output(created, "Arn");
        assertThat(first, containsString(":stream/stream-" + suffix + "/consumer/first:"));
        assertThat(CfnRequests.output(created, "Status"), equalTo("ACTIVE"));
        assertThat(CfnRequests.physicalId(stackName, "Consumer", CFN_AUTH), equalTo(first));
        consumer(first).statusCode(200).body("ConsumerDescription.ConsumerName", equalTo("first"));

        CfnRequests.deploy("UpdateStack", stackName, template.formatted("stream-" + suffix, "second"), CFN_AUTH,
                "UPDATE_COMPLETE");
        String second = CfnRequests.output(CfnRequests.describe(stackName, CFN_AUTH), "Arn");
        consumer(second).statusCode(200).body("ConsumerDescription.ConsumerName", equalTo("second"));
        consumer(first).statusCode(400).body(containsString("ResourceNotFoundException"));

        CfnRequests.cfn("DeleteStack", stackName).header("Authorization", CFN_AUTH).when().post("/").then()
                .statusCode(200);
        CfnStackWaits.awaitStackDeleted(stackName, CFN_AUTH);
        consumer(second).statusCode(400).body(containsString("ResourceNotFoundException"));
    }

    private static ValidatableResponse consumer(String arn) {
        return given()
            .config(RestAssured.config().encoderConfig(EncoderConfig.encoderConfig()
                    .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
            .header("Authorization", KINESIS_AUTH)
            .header("X-Amz-Target", "Kinesis_20131202.DescribeStreamConsumer")
            .contentType("application/x-amz-json-1.1")
            .body("{\"ConsumerARN\":\"" + arn + "\"}")
        .when()
            .post("/")
        .then()
            .parser("application/x-amz-json-1.1", Parser.JSON);
    }

    private static String onDemandTemplate(String streamName, String settings) {
        return """
                {
                  "Resources": {
                    "Stream": {
                      "Type": "AWS::Kinesis::Stream",
                      "Properties": {
                        "Name": "%s",
                        %s
                        "StreamModeDetails": {"StreamMode": "ON_DEMAND"}
                      }
                    }
                  }
                }
                """.formatted(streamName, settings);
    }

    private static String streamTemplate(String streamName, int retentionPeriodHours) {
        return """
                {
                  "Resources": {
                    "Stream": {
                      "Type": "AWS::Kinesis::Stream",
                      "Properties": {
                        "Name": "%s",
                        "ShardCount": 2,
                        "RetentionPeriodHours": %d
                      }
                    }
                  },
                  "Outputs": {
                    "StreamArn": {"Value": {"Fn::GetAtt": ["Stream", "Arn"]}}
                  }
                }
                """.formatted(streamName, retentionPeriodHours);
    }
}
