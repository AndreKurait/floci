package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stack makes, changes, tags and deletes a detector's filters, lists and publishing destinations only as its
 * caller may on each.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationGuardDutyListIamIntegrationTest extends CloudFormationEnforcementFixture {

    private String detector;

    @BeforeEach
    void detector() {
        detector = given().port(port()).contentType("application/json")
                .header("Authorization", auth(account, "guardduty")).body("{\"enable\": true}").post("/detector")
                .then().statusCode(200).extract().path("detectorId");
    }

    @Test
    void aFilterIsAskedForByItsName() {
        String arn = arn("filter/mine");
        String create = "guardduty:CreateFilter";
        assertCreateRefused(caller(STACKS_ONLY, statement("Allow", create, arn("filter/other"))),
                filter("NOOP", null), create, "filter/mine");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, statement("Allow", create, arn)), filter("NOOP", "old"),
                "guardduty:TagResource", "");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, statement("Allow", create, arn),
                allow("guardduty:TagResource")), filter("NOOP", "old"), "CREATE_COMPLETE");

        Map<String, String> tagger = caller(STACKS_ONLY, statement("Allow", "guardduty:TagResource", arn));
        updateRefused(tagger, filter("ARCHIVE", "old"), "guardduty:UpdateFilter");
        deploy("UpdateStack", tagger, filter("NOOP", "new"), "UPDATE_COMPLETE");
        Map<String, String> updater = caller(STACKS_ONLY, statement("Allow", "guardduty:UpdateFilter", arn));
        updateRefused(updater, filter("NOOP", null), "guardduty:UntagResource");
        updateRefused(updater, filter("ARCHIVE", "third"), "guardduty:TagResource");
        read("filter/mine").body("action", equalTo("NOOP")).body("tags.stage", equalTo("new"));
        deploy("UpdateStack", updater, filter("ARCHIVE", "new"), "UPDATE_COMPLETE");

        deleteRefused(caller(STACKS_ONLY, statement("Allow", "guardduty:DeleteFilter", arn("filter/other"))),
                "guardduty:DeleteFilter");
        deleteStack(caller(STACKS_ONLY, statement("Allow", "guardduty:DeleteFilter", arn)));
    }

    @Test
    void aListIsAskedForByItsId() {
        assertCreateRefused(caller(STACKS_ONLY), list("AWS::GuardDuty::IPSet", true), "guardduty:CreateIPSet", "");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow("guardduty:CreateIPSet")),
                list("AWS::GuardDuty::ThreatIntelSet", true), "guardduty:CreateThreatIntelSet", "");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("guardduty:CreateIPSet")),
                list("AWS::GuardDuty::IPSet", true), "CREATE_COMPLETE");
        String id = given().port(port()).header("Authorization", auth(account, "guardduty"))
                .get("/detector/" + detector + "/ipset").then().statusCode(200).extract().path("ipSetIds[0]");

        String update = "guardduty:UpdateIPSet";
        updateRefused(caller(STACKS_ONLY, statement("Allow", update, arn("ipset/other"))),
                list("AWS::GuardDuty::IPSet", false), update);
        read("ipset/" + id).body("status", equalTo("ACTIVE"));
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", update, arn("ipset/" + id))),
                list("AWS::GuardDuty::IPSet", false), "UPDATE_COMPLETE");
        deleteRefused(caller(STACKS_ONLY, statement("Allow", update, "*")), "guardduty:DeleteIPSet");
        deleteStack(caller(STACKS_ONLY, statement("Allow", "guardduty:DeleteIPSet", arn("ipset/" + id))));
    }

    @Test
    void aDestinationIsAskedForByItsId() {
        String create = "guardduty:CreatePublishingDestination";
        assertCreateRefused(caller(STACKS_ONLY, allow(create)), destination("first", "old"),
                "guardduty:TagResource", "");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(create, "guardduty:TagResource")),
                destination("first", "old"), "CREATE_COMPLETE");
        String id = given().port(port()).header("Authorization", auth(account, "guardduty"))
                .get("/detector/" + detector + "/publishingDestination").then().statusCode(200).extract()
                .path("destinations[0].destinationId");
        String name = "publishingdestination/" + id;
        String path = "publishingDestination/" + id;
        read(path).body("tags.stage", equalTo("old"));

        Map<String, String> tagger = caller(STACKS_ONLY, statement("Allow", "guardduty:TagResource", arn(name)));
        updateRefused(tagger, destination("second", "old"), "guardduty:UpdatePublishingDestination");
        read(path).body("destinationProperties.kmsKeyArn", equalTo("first")).body("tags.stage", equalTo("old"));
        deploy("UpdateStack", tagger, destination("first", "new"), "UPDATE_COMPLETE");
        read(path).body("destinationProperties.kmsKeyArn", equalTo("first")).body("tags.stage", equalTo("new"));

        Map<String, String> updater = caller(STACKS_ONLY,
                statement("Allow", "guardduty:UpdatePublishingDestination", arn(name)));
        updateRefused(updater, destination("first", null), "guardduty:UntagResource");
        updateRefused(updater, destination("second", "third"), "guardduty:TagResource");
        read(path).body("destinationProperties.kmsKeyArn", equalTo("first")).body("tags.stage", equalTo("new"));
        deploy("UpdateStack", updater, destination("second", "new"), "UPDATE_COMPLETE");
        read(path).body("destinationProperties.kmsKeyArn", equalTo("second")).body("tags.stage", equalTo("new"));

        deleteRefused(caller(STACKS_ONLY,
                statement("Allow", "guardduty:DeletePublishingDestination", arn("publishingdestination/other"))),
                "guardduty:DeletePublishingDestination");
        deleteStack(caller(STACKS_ONLY, statement("Allow", "guardduty:DeletePublishingDestination", arn(name))));
    }

    private String arn(String name) {
        return "arn:aws:guardduty:us-east-1:" + account + ":detector/" + detector + "/" + name;
    }

    private String filter(String action, String stage) {
        String tags = stage == null ? "" : ", \"Tags\": [{\"Key\": \"stage\", \"Value\": \"" + stage + "\"}]";
        return resource("AWS::GuardDuty::Filter", "\"DetectorId\": \"" + detector + "\", \"Name\": \"mine\", "
                + "\"Action\": \"" + action + "\", \"FindingCriteria\": {\"Criterion\": {\"severity\": {\"Lt\": 4}}}"
                + tags);
    }

    private String destination(String key, String stage) {
        String tags = stage == null ? "" : ", \"Tags\": [{\"Key\": \"stage\", \"Value\": \"" + stage + "\"}]";
        return resource("AWS::GuardDuty::PublishingDestination", "\"DetectorId\": \"" + detector + "\", "
                + "\"DestinationType\": \"S3\", \"DestinationProperties\": {\"DestinationArn\": \"arn:aws:s3:::lists\", "
                + "\"KmsKeyArn\": \"" + key + "\"}" + tags);
    }

    private String list(String type, boolean active) {
        return resource(type, "\"DetectorId\": \"" + detector + "\", \"Name\": \"mine\", \"Format\": \"TXT\", "
                + "\"Location\": \"s3://lists/list.txt\", \"Activate\": " + active);
    }

    private ValidatableResponse read(String name) {
        return given().port(port()).header("Authorization", auth(account, "guardduty"))
                .get("/detector/" + detector + "/" + name).then().statusCode(200);
    }

    private void updateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private void deleteRefused(Map<String, String> caller, String action) {
        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertThat(stackEvents(), containsString("is not authorized to perform: " + action));
    }
}
