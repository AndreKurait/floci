package io.floci.aws.core.common;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.floci.aws.testing.QueryRequests.request;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * An error that names a value of the request can be parsed whatever that value holds: U+FFFD stands for a character
 * XML 1.0 cannot carry.
 */
@QuarkusTest
class XmlErrorCharactersIntegrationTest {

    private static final String ACCOUNT = "726700000001";

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "cloudformation|DescribeStacks|StackName=a\u0001b|Stack with id a\uFFFDb does not exist",
            "elasticloadbalancing|DescribeLoadBalancers|LoadBalancerNames.member.1=a\u0001b"
                    + "|There is no ACTIVE Load Balancer named 'a\uFFFDb'",
            "elasticloadbalancing|SetRulePriorities"
                    + "|RulePriorities.member.1.RuleArn=a\u0001b&RulePriorities.member.1.Priority=1"
                    + "|Rule not found: a\uFFFDb"})
    void aQueryErrorIsReadable(String service, String action, String params, String message) {
        request(ACCOUNT, service, action, params.split("[=&]")).post("/").then()
                .statusCode(400)
                .body("ErrorResponse.Error.Message", equalTo(message));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/2013-04-01/hostedzone/Z%01|404|ErrorResponse.Error.Message|No hosted zone found with ID: Z\uFFFD",
            "/2020-05-31/connection-group/cg%01|404|ErrorResponse.Error.Message"
                    + "|The connection group cg\uFFFD does not exist.",
            "/v20180820/accesspoint/a%01b|404|ErrorResponse.Error.AccessPointName|a\uFFFDb",
            "/a%01b-s3alias/key|404|Error.AccessPointName|a\uFFFDb-s3alias",
            "/xml-error-characters?X-Amz-Signature=0&X-Amz-Algorithm=A%01|400|Error.Message"
                    + "|Unsupported X-Amz-Algorithm value: A\uFFFD"})
    void aRestErrorIsReadable(String path, int status, String member, String value) {
        given().urlEncodingEnabled(false).header("x-amz-account-id", ACCOUNT)
                .get(path).then()
                .statusCode(status)
                .body(member, equalTo(value));
    }

    @Test
    void theKeyOfAMissingObjectIsReadable() {
        given().put("/xml-error-characters").then().statusCode(200);

        given().urlEncodingEnabled(false).get("/xml-error-characters/a%01b").then()
                .statusCode(404)
                .body("Error.Key", equalTo("a\uFFFDb"));
    }
}
