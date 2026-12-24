package io.floci.aws.services.configservice;

import io.floci.aws.testing.ConfigRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;

/** The remediation of a config rule, over the wire. */
@QuarkusTest
class ConfigRemediationIntegrationTest {

    private static final String INVALID = "InvalidParameterValueException";
    private static final String ROLE = """
            "Parameters": {"AutomationAssumeRole": {"StaticValue": {"Values": ["arn:aws:iam::000000000000:role/r"]}},
              "InstanceId": {"ResourceValue": {"Value": "RESOURCE_ID"}}}""";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aRemediationIsReplacedKeepsItsArnAndHoldsItsRule() {
        rule("remedied");
        put("remedied", "\"TargetVersion\": \"1\", \"Automatic\": true, \"MaximumAutomaticAttempts\": 5, "
                + "\"RetryAttemptSeconds\": 60, " + ROLE).statusCode(200).body("FailedBatches", hasSize(0));
        String arn = describe("remedied").body("RemediationConfigurations", hasSize(1))
                .body("RemediationConfigurations[0].TargetId", equalTo("AWS-RestartEC2Instance"))
                .body("RemediationConfigurations[0].Automatic", equalTo(true))
                .body("RemediationConfigurations[0].RetryAttemptSeconds", equalTo(60))
                .body("RemediationConfigurations[0].Parameters.InstanceId.ResourceValue.Value",
                        equalTo("RESOURCE_ID"))
                .body("RemediationConfigurations[0].Arn", startsWith("arn:aws:config:us-east-1:000000000000:"
                        + "remediation-configuration/"))
                .extract().path("RemediationConfigurations[0].Arn");

        put("remedied", "\"Arn\": \"" + arn + "\"").statusCode(200);
        describe("remedied").body("RemediationConfigurations[0].Arn", equalTo(arn))
                .body("RemediationConfigurations[0]", not(hasKey("Parameters")));

        refused(call("DeleteConfigRule", "{\"ConfigRuleName\": \"remedied\"}"), "ResourceInUseException");
        call("DeleteRemediationConfiguration", "{\"ConfigRuleName\": \"remedied\"}").statusCode(200);
        describe("remedied").body("RemediationConfigurations", hasSize(0));
        refused(call("DeleteRemediationConfiguration", "{\"ConfigRuleName\": \"remedied\"}"),
                "NoSuchRemediationConfigurationException");
        call("DeleteConfigRule", "{\"ConfigRuleName\": \"remedied\"}").statusCode(200);
    }

    @Test
    void oneInvalidRemediationKeepsTheOthersOut() {
        rule("first");
        rule("second");
        put("second", "").statusCode(200);
        String other = describe("second").extract().path("RemediationConfigurations[0].Arn");
        refused(call("PutRemediationConfigurations", "{\"RemediationConfigurations\": [" + remediation("first", "")
                + ", " + remediation("missing", "") + "]}"), INVALID);
        refused(put("first", "\"Automatic\": true"), INVALID);
        refused(put("first", "\"Arn\": \"" + other + "\""), INVALID);
        describe("first").body("RemediationConfigurations", hasSize(0));
    }

    private static void rule(String name) {
        call("PutConfigRule", "{\"ConfigRule\": {\"ConfigRuleName\": \"" + name + "\", \"Source\": {\"Owner\": "
                + "\"AWS\", \"SourceIdentifier\": \"S3_BUCKET_VERSIONING_ENABLED\"}}}").statusCode(200);
    }

    private static ValidatableResponse put(String rule, String more) {
        return call("PutRemediationConfigurations",
                "{\"RemediationConfigurations\": [" + remediation(rule, more) + "]}");
    }

    private static String remediation(String rule, String more) {
        return "{\"ConfigRuleName\": \"" + rule + "\", \"TargetType\": \"SSM_DOCUMENT\", "
                + "\"TargetId\": \"AWS-RestartEC2Instance\"" + (more.isEmpty() ? "" : ", " + more) + "}";
    }

    private static ValidatableResponse describe(String rule) {
        return call("DescribeRemediationConfigurations", "{\"ConfigRuleNames\": [\"" + rule + "\"]}")
                .statusCode(200);
    }

    private static void refused(ValidatableResponse response, String code) {
        response.statusCode(400).body("__type", equalTo(code));
    }

    private static ValidatableResponse call(String action, String body) {
        return ConfigRequests.call(action, body).then();
    }
}
