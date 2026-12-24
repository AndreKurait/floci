package io.floci.aws.services.oam;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** A source account links to the sink of a monitoring account that this Floci does not hold. */
@QuarkusTest
@TestProfile(OamExternalSinkIntegrationTest.AcceptsExternalSinks.class)
class OamExternalSinkIntegrationTest {

    private static final String SOURCE =
            "AWS4-HMAC-SHA256 Credential=222222222222/20260911/us-east-1/oam/aws4_request";
    private static final String ELSEWHERE =
            "arn:aws:oam:us-east-1:999999999999:sink/11111111-2222-3333-4444-555555555555";

    /** With IAM enforcement on, where the policy of the sink is asked for first. */
    public static class AcceptsExternalSinks extends IamEnforcementProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.services.oam.accept-external-sink-arns", "true");
            return overrides;
        }
    }

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aLinkToASinkElsewhereIsRecordedChangedAndDeleted() {
        String link = link(ELSEWHERE).statusCode(200).body("SinkArn", equalTo(ELSEWHERE)).extract().path("Arn");

        link(ELSEWHERE).statusCode(409);
        oam("/UpdateLink", Map.of("Identifier", link, "ResourceTypes", List.of("AWS::Logs::LogGroup")))
                .statusCode(200).body("ResourceTypes[0]", equalTo("AWS::Logs::LogGroup"));
        oam("/GetLink", Map.of("Identifier", link)).statusCode(200).body("SinkArn", equalTo(ELSEWHERE));
        oam("/DeleteLink", Map.of("Identifier", link)).statusCode(200);
    }

    @Test
    void aSinkOfTheCallersOwnAccountOrOfAnotherRegionIsStillRefused() {
        link(ELSEWHERE.replace("999999999999", "222222222222")).statusCode(404);
        link(ELSEWHERE.replace("us-east-1", "eu-west-1")).statusCode(400);
    }

    private static ValidatableResponse link(String sink) {
        return oam("/CreateLink", Map.of("SinkIdentifier", sink, "LabelTemplate", "$AccountName",
                "ResourceTypes", List.of("AWS::CloudWatch::Metric")));
    }

    private static ValidatableResponse oam(String path, Map<String, Object> body) {
        return given().header("Authorization", SOURCE).contentType("application/json").body(body).post(path).then();
    }
}
