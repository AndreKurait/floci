package io.floci.aws.services.transfer;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * The settings of a server that Floci stores and returns without acting on them: a certificate, the login banners,
 * protocol and storage options, a log destination and the workflows to run on upload.
 */
@QuarkusTest
class TransferServerSettingsIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String CERTIFICATE = "arn:aws:acm:us-east-1:000000000000:certificate/c-1";
    private static final String LOG_GROUP = "arn:aws:logs:us-east-1:000000000000:log-group:transfer";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private String call(String target, String body, int status) {
        return given()
            .header("X-Amz-Target", "TransferService." + target)
            .contentType(CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then()
            .statusCode(status)
            .extract().asString();
    }

    @Test
    void createdSettingsAreReturnedByDescribeServer() {
        String serverId = given()
            .header("X-Amz-Target", "TransferService.CreateServer")
            .contentType(CONTENT_TYPE)
            .body("""
                {"Certificate":"%s","IpAddressType":"DUALSTACK",
                 "PreAuthenticationLoginBanner":"before","PostAuthenticationLoginBanner":"after",
                 "ProtocolDetails":{"PassiveIp":"10.0.0.7","TlsSessionResumptionMode":"ENFORCED"},
                 "S3StorageOptions":{"DirectoryListingOptimization":"ENABLED"},
                 "StructuredLogDestinations":["%s"],
                 "WorkflowDetails":{"OnUpload":[{"WorkflowId":"w-1","ExecutionRole":"arn:aws:iam::000000000000:role/r"}]}}
                """.formatted(CERTIFICATE, LOG_GROUP))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ServerId", startsWith("s-"))
            .extract().jsonPath().getString("ServerId");

        given()
            .header("X-Amz-Target", "TransferService.DescribeServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\":\"" + serverId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Server.Certificate", equalTo(CERTIFICATE))
            .body("Server.IpAddressType", equalTo("DUALSTACK"))
            .body("Server.PreAuthenticationLoginBanner", equalTo("before"))
            .body("Server.PostAuthenticationLoginBanner", equalTo("after"))
            .body("Server.ProtocolDetails.PassiveIp", equalTo("10.0.0.7"))
            .body("Server.ProtocolDetails.TlsSessionResumptionMode", equalTo("ENFORCED"))
            .body("Server.S3StorageOptions.DirectoryListingOptimization", equalTo("ENABLED"))
            .body("Server.StructuredLogDestinations[0]", equalTo(LOG_GROUP))
            .body("Server.WorkflowDetails.OnUpload[0].WorkflowId", equalTo("w-1"));
    }

    @Test
    void updateServerChangesTheSettingsItNamesAndKeepsTheOthers() {
        String serverId = given()
            .header("X-Amz-Target", "TransferService.CreateServer")
            .contentType(CONTENT_TYPE)
            .body("{\"Certificate\":\"" + CERTIFICATE + "\",\"PreAuthenticationLoginBanner\":\"before\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("ServerId");

        call("UpdateServer", "{\"ServerId\":\"" + serverId + "\",\"PreAuthenticationLoginBanner\":\"changed\"}", 200);

        given()
            .header("X-Amz-Target", "TransferService.DescribeServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\":\"" + serverId + "\"}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Server.Certificate", equalTo(CERTIFICATE))
            .body("Server.PreAuthenticationLoginBanner", equalTo("changed"))
            .body("Server.PostAuthenticationLoginBanner", nullValue())
            .body("Server.IpAddressType", nullValue());
    }

    @Test
    void aSettingOutsideTheApiRangeIsRefused() {
        given()
            .header("X-Amz-Target", "TransferService.CreateServer")
            .contentType(CONTENT_TYPE)
            .body("{\"IpAddressType\":\"IPV6\"}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));

        String serverId = given()
            .header("X-Amz-Target", "TransferService.CreateServer")
            .contentType(CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().jsonPath().getString("ServerId");

        given()
            .header("X-Amz-Target", "TransferService.UpdateServer")
            .contentType(CONTENT_TYPE)
            .body("{\"ServerId\":\"" + serverId + "\",\"StructuredLogDestinations\":[\"a\",\"b\"]}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("InvalidRequestException"));
    }
}
