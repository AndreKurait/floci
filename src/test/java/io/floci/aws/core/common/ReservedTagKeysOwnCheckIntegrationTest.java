package io.floci.aws.core.common;

import io.floci.aws.testing.PartitionMatrix;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * The answers of the services whose own check answers a reserved key first. EventBridge's classic buses and rules refuse
 * with their own code and message, and a tag specification of EC2 is refused in the code of the type it tags. A request
 * the refusal takes applies nothing.
 */
@QuarkusTest
class ReservedTagKeysOwnCheckIntegrationTest {

    private static final String SYSTEM_TAG_MESSAGE = "Add/Remove system tags is not allowed.";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aClassicEventBusIsRefusedAReservedKeyAtCreateAndTheRefusalAppliesNothing() {
        String bus = unique("rk-bus");
        events("AWSEvents.CreateEventBus", "{\"Name\":\"" + bus + "\",\"Tags\":[{\"Key\":\"aws:x\",\"Value\":\"v\"}]}")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(SYSTEM_TAG_MESSAGE));
        events("AWSEvents.ListEventBuses", "{\"NamePrefix\":\"" + bus + "\"}")
                .then().statusCode(200).body(not(containsString(bus)));
    }

    @Test
    void aClassicRuleIsRefusedAReservedKeyAtCreate() {
        events("AWSEvents.PutRule", "{\"Name\":\"" + unique("rk-rule")
                + "\",\"EventPattern\":\"{\\\"source\\\":[\\\"my.app\\\"]}\","
                + "\"Tags\":[{\"Key\":\"AWS:x\",\"Value\":\"v\"}]}")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(SYSTEM_TAG_MESSAGE));
    }

    @Test
    void aClassicBusIsRefusedAReservedKeyAtTagAndKeepsItsTags() {
        String bus = unique("rk-bus-tag");
        String arn = events("AWSEvents.CreateEventBus", "{\"Name\":\"" + bus + "\","
                + "\"Tags\":[{\"Key\":\"team-aws:owner\",\"Value\":\"v\"}]}")
                .then().statusCode(200).extract().path("EventBusArn");

        events("AWSEvents.TagResource", "{\"ResourceARN\":\"" + arn + "\",\"Tags\":[{\"Key\":\"aws:x\",\"Value\":\"v\"}]}")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(SYSTEM_TAG_MESSAGE));
        events("AWSEvents.UntagResource", "{\"ResourceARN\":\"" + arn + "\",\"TagKeys\":[\"aws:x\"]}")
                .then().statusCode(400).body("message", equalTo(SYSTEM_TAG_MESSAGE));
        events("AWSEvents.ListTagsForResource", "{\"ResourceARN\":\"" + arn + "\"}")
                .then().statusCode(200).body(not(containsString("aws:x")))
                .body(containsString("team-aws:owner"));
    }

    @Test
    void aTagSpecificationOfAVpcIsRefusedInTheCodeOfItsType() {
        query("ec2", "Action=CreateVpc&CidrBlock=10.0.0.0/16&TagSpecification.1.ResourceType=vpc"
                + "&TagSpecification.1.Tag.1.Key=aws:x&TagSpecification.1.Tag.1.Value=v")
                .then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameter"));
    }

    @Test
    void aDryRunThatTheRealCallWouldRefuseKeepsTheRefusal() {
        query("ec2", "Action=CreateVpc&DryRun=true&CidrBlock=10.0.0.0/16&TagSpecification.1.ResourceType=vpc"
                + "&TagSpecification.1.Tag.1.Key=aws:x&TagSpecification.1.Tag.1.Value=v")
                .then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameter"))
                .body("Response.Errors.Error.Code", not(containsString("DryRunOperation")));
    }

    /** AWS matches the prefix in lower case alone in the tags a template gives the resources launched from it. */
    @ParameterizedTest
    @ValueSource(strings = {"AWS:reserved", "aWs:reserved"})
    void aLaunchTemplateStoresANestedKeyWhosePrefixIsNotLowerCase(String key) {
        String nested = "&LaunchTemplateData.InstanceType=t3.nano"
                + "&LaunchTemplateData.TagSpecification.1.ResourceType=instance"
                + "&LaunchTemplateData.TagSpecification.1.Tag.1.Value=test"
                + "&LaunchTemplateData.TagSpecification.1.Tag.1.Key=";
        String name = unique("rk-template");

        query("ec2", "Action=CreateLaunchTemplate&LaunchTemplateName=" + name + nested + key)
                .then().statusCode(200);
        query("ec2", "Action=CreateLaunchTemplateVersion&LaunchTemplateName=" + name + nested + key)
                .then().statusCode(200);
        query("ec2", "Action=CreateLaunchTemplateVersion&LaunchTemplateName=" + name + nested + "aws:reserved")
                .then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidTagKey.Malformed"));

        String item = "DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item";
        String tag = ".launchTemplateData.tagSpecificationSet.item.tagSet.item.key";
        query("ec2", "Action=DescribeLaunchTemplateVersions&LaunchTemplateName=" + name)
                .then().statusCode(200)
                .body(item + ".size()", equalTo(2))
                .body(item + "[0]" + tag, equalTo(key))
                .body(item + "[1]" + tag, equalTo(key));
        query("ec2", "Action=DeleteLaunchTemplate&LaunchTemplateName=" + name).then().statusCode(200);
    }

    @Test
    void aCreateTagsWithAReservedKeyIsRefusedInTheEc2TagAnswer() {
        query("ec2", "Action=CreateTags&ResourceId.1=i-0123456789abcdef0&Tag.1.Key=AWS:x&Tag.1.Value=v")
                .then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
                .body("Response.Errors.Error.Message", containsString("Value ( AWS:x ) for parameter key is invalid."));
    }

    @Test
    void anS3ControlRefusalIsAnsweredInS3ControlsOwnEnvelope() {
        given().header("Authorization", PartitionMatrix.sigV4Auth("us-east-1", "s3"))
                .header("x-amz-account-id", "000000000000")
                .contentType("application/xml")
                .body("<Tags><Tag><Key>aws:x</Key><Value>v</Value></Tag></Tags>")
                .post("/v20180820/tags/arn:aws:s3:us-east-1:000000000000:accesspoint/rk-ap")
                .then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidTag"));
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private static String unique(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static Response events(String target, String body) {
        return signed("events").header("X-Amz-Target", target)
                .contentType("application/x-amz-json-1.1").body(body).post("/");
    }

    private static Response query(String service, String form) {
        return signed(service).contentType("application/x-www-form-urlencoded").body(form).post("/");
    }

    private static RequestSpecification signed(String service) {
        return given().header("Authorization", PartitionMatrix.sigV4Auth("us-east-1", service));
    }
}
