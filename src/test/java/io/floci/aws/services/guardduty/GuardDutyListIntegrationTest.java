package io.floci.aws.services.guardduty;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;

/** A detector's filters and lists over HTTP, with the paths and members of the GuardDuty API reference. */
@QuarkusTest
class GuardDutyListIntegrationTest {

    private static final String ACCOUNT = "838383838391";
    private static final String GONE = "The request is rejected since no such resource found.";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @CsvSource({"us-east-1, ipset, ipSetId, false", "us-east-2, threatintelset, threatIntelSetId, false",
            "us-west-1, trustedentityset, trustedEntitySetId, true",
            "us-west-2, threatentityset, threatEntitySetId, true"})
    void aListIsMadeChangedTaggedAndDeleted(String region, String kind, String idMember, boolean dated) {
        String detector = detector(region);
        String path = "/detector/" + detector + "/" + kind;
        String id = send(region, path, """
                {"name": "list", "format": "TXT", "location": "https://s3.amazonaws.com/bucket/list.txt",
                 "activate": true, "expectedBucketOwner": "838383838391", "tags": {"stage": "old"}}""")
                .statusCode(200).extract().path(idMember);
        ValidatableResponse made = get(region, path + "/" + id).statusCode(200).body("name", equalTo("list"))
                .body("format", equalTo("TXT")).body("status", equalTo("ACTIVE"))
                .body("location", equalTo("https://s3.amazonaws.com/bucket/list.txt"))
                .body("expectedBucketOwner", equalTo(ACCOUNT)).body("tags", equalTo(Map.of("stage", "old")))
                .body("$", not(hasKey("arn"))).body("$", not(hasKey("version")));
        made.body("$", dated ? hasKey("createdAt") : not(hasKey("createdAt")));
        get(region, path).statusCode(200).body(idMember + "s", equalTo(List.of(id)));

        send(region, path + "/" + id, "{\"activate\": false, \"name\": \"renamed\"}").statusCode(200);
        String arn = "arn:aws:guardduty:" + region + ":" + ACCOUNT + ":detector/" + detector + "/" + kind + "/" + id;
        send(region, tags(arn), "{\"tags\": {\"stage\": \"new\"}}").statusCode(204);
        get(region, tags(arn)).statusCode(200).body("tags", equalTo(Map.of("stage", "new")));
        get(region, path + "/" + id).statusCode(200).body("status", equalTo("INACTIVE"))
                .body("name", equalTo("renamed")).body("tags.stage", equalTo("new"));

        deleteThenGone(region, path + "/" + id);
        get(region, tags(arn)).statusCode(400).body("message", equalTo(GONE));
    }

    @Test
    void aFilterIsMadeChangedAndDeleted() {
        String region = "eu-west-1";
        String path = "/detector/" + detector(region) + "/filter";
        send(region, path, """
                {"name": "low", "action": "ARCHIVE", "description": "Low ones", "rank": 1, "findingCriteria":
                 {"criterion": {"severity": {"lt": 4}, "region": {"eq": ["eu-west-1"]}}}}""")
                .statusCode(200).body("name", equalTo("low"));
        get(region, path + "/low").statusCode(200).body("name", equalTo("low")).body("action", equalTo("ARCHIVE"))
                .body("rank", equalTo(1)).body("description", equalTo("Low ones"))
                .body("findingCriteria.criterion.severity.lt", equalTo(4))
                .body("findingCriteria.criterion.region.eq", equalTo(List.of("eu-west-1")))
                .body("$", not(hasKey("id")));
        send(region, path + "/low", "{\"action\": \"NOOP\"}").statusCode(200).body("name", equalTo("low"));
        get(region, path + "/low").statusCode(200).body("action", equalTo("NOOP")).body("rank", equalTo(1));
        get(region, path).statusCode(200).body("filterNames", equalTo(List.of("low")));
        deleteThenGone(region, path + "/low");
    }

    private static void deleteThenGone(String region, String path) {
        given().header("Authorization", auth(region)).delete(path).then().statusCode(200);
        get(region, path).statusCode(400).body("__type", equalTo("BadRequestException"))
                .body("message", equalTo(GONE));
        given().header("Authorization", auth(region)).delete(path).then().statusCode(400);
    }

    /** The ARN as one path segment, as an SDK sends it. */
    private static String tags(String arn) {
        return "/tags/" + URLEncoder.encode(arn, StandardCharsets.UTF_8);
    }

    private static String detector(String region) {
        return send(region, "/detector", "{\"enable\": true}").statusCode(200).extract().path("detectorId");
    }

    private static ValidatableResponse send(String region, String path, String body) {
        return given().urlEncodingEnabled(false).contentType("application/json").header("Authorization", auth(region))
                .body(body).post(path).then();
    }

    private static ValidatableResponse get(String region, String path) {
        return given().urlEncodingEnabled(false).header("Authorization", auth(region)).get(path).then();
    }

    private static String auth(String region) {
        return "AWS4-HMAC-SHA256 Credential=" + ACCOUNT + "/20260101/" + region
                + "/guardduty/aws4_request, SignedHeaders=host, Signature=test";
    }
}
