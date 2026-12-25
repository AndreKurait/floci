package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A detector's filters and lists in a stack, in an account that has no other detector. */
@QuarkusTest
class CloudFormationGuardDutyListIntegrationTest {

    private static final String ACCOUNT = "471200000003";
    /** The logical IDs of the lists and their part of the path. */
    private static final Map<String, String> LISTS = Map.of("IPSet", "ipset", "ThreatIntelSet", "threatintelset",
            "TrustedEntitySet", "trustedentityset", "ThreatEntitySet", "threatentityset");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-guardduty-lists");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void filtersAndListsFollowTheTemplate() {
        CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.EU_WEST_3);
        Stack created = CfnStackWaits.createStack(stacks, stack.name(), template("low", "old", true, ""),
                "CREATE_COMPLETE");
        assertEquals("low", output(created, "Filter"));
        assertEquals("ACTIVE", output(created, "Status"));
        Map<String, Object> before = state(created, "low");
        assertEquals(Map.of("severity", Map.of("lt", 4), "type", Map.of("eq", List.of("old"))),
                given().header("Authorization", auth()).get(path(created) + "/filter/low").then().statusCode(200)
                        .extract().path("findingCriteria.criterion"));
        assertEquals(List.of("ACTIVE"), before.entrySet().stream().filter(entry -> LISTS.containsKey(entry.getKey()))
                .map(entry -> ((Map<?, ?>) entry.getValue()).get("status")).distinct().toList());

        CfnStackWaits.updateStack(stacks, stack.name(), template("low", "new", false,
                failingResourceAfter("Last")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(before, state(created, "low"));

        Stack updated = CfnStackWaits.updateStack(stacks, stack.name(), template("low", "new", false, ""),
                "UPDATE_COMPLETE");
        Map<String, Object> after = state(updated, "low");
        LISTS.keySet().forEach(list -> {
            assertEquals(output(created, list), output(updated, list));
            Map<?, ?> held = (Map<?, ?>) after.get(list);
            assertEquals("INACTIVE", held.get("status"));
            assertEquals("s3://lists/new.txt", held.get("location"));
            @SuppressWarnings("unchecked")
            Map<String, String> tags = (Map<String, String>) held.get("tags");
            assertEquals(Map.of("stage", "new"), StackTags.others(tags));
        });
        assertEquals("ARCHIVE", ((Map<?, ?>) after.get("Filter")).get("action"));

        Stack renamed = CfnStackWaits.updateStack(stacks, stack.name(), template("lowest", "new", false, ""),
                "UPDATE_COMPLETE");
        assertEquals("lowest", output(renamed, "Filter"));
        assertEquals(List.of("lowest"), names(renamed, "filter", "filterNames"));
        assertNotEquals(before, state(renamed, "lowest"));

        CfnStackWaits.deleteStack(stacks, stack.name());
        assertTrue(given().header("Authorization", auth()).get("/detector").then().statusCode(200).extract()
                .jsonPath().getList("detectorIds").isEmpty());
    }

    private static String template(String filter, String stage, boolean active, String more) {
        StringBuilder lists = new StringBuilder();
        StringBuilder outputs = new StringBuilder();
        LISTS.keySet().forEach(type -> {
            lists.append("""
                    , "%1$s": {"Type": "AWS::GuardDuty::%1$s", "Properties": {"DetectorId": {"Ref": "Detector"},
                      "Name": "%2$s", "Format": "TXT", "Location": "s3://lists/%2$s.txt", "Activate": %3$s,
                      "Tags": [{"Key": "stage", "Value": "%2$s"}]}}""".formatted(type, stage, active));
            outputs.append(", \"%1$s\": {\"Value\": {\"Ref\": \"%1$s\"}}".formatted(type));
        });
        return """
                {"Resources": {
                  "Detector": {"Type": "AWS::GuardDuty::Detector", "Properties": {"Enable": true}},
                  "Filter": {"Type": "AWS::GuardDuty::Filter", "Properties": {"DetectorId": {"Ref": "Detector"},
                    "Name": "%1$s", "Description": "%2$s", "Rank": 1, "Action": "%3$s", "FindingCriteria":
                    {"Criterion": {"severity": {"Lt": 4}, "type": {"Eq": ["%2$s"]}}},
                    "Tags": [{"Key": "stage", "Value": "%2$s"}]}}%4$s,
                  "Last": {"Type": "AWS::CloudFormation::WaitConditionHandle", "DependsOn": ["Filter", "IPSet",
                    "ThreatIntelSet", "TrustedEntitySet", "ThreatEntitySet"]}%5$s},
                 "Outputs": {"Detector": {"Value": {"Ref": "Detector"}}, "Filter": {"Value": {"Ref": "Filter"}},
                  "Status": {"Value": {"Fn::GetAtt": ["ThreatEntitySet", "Status"]}}%6$s}}"""
                .formatted(filter, stage, active ? "NOOP" : "ARCHIVE", lists, more, outputs);
    }

    /** What the service answers for the filter and each list. */
    private static Map<String, Object> state(Stack stack, String filter) {
        Map<String, Object> state = new TreeMap<>();
        state.put("Filter", read(path(stack) + "/filter/" + filter));
        LISTS.forEach((list, kind) -> state.put(list, read(path(stack) + "/" + kind + "/" + output(stack, list))));
        return state;
    }

    private static List<String> names(Stack stack, String kind, String member) {
        return given().header("Authorization", auth()).get(path(stack) + "/" + kind).then().statusCode(200).extract()
                .path(member);
    }

    private static Map<String, Object> read(String path) {
        return new LinkedHashMap<>(given().header("Authorization", auth()).get(path).then().statusCode(200).extract()
                .jsonPath().getMap(""));
    }

    private static String path(Stack stack) {
        return "/detector/" + output(stack, "Detector");
    }

    private static String auth() {
        return "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                + "/20260101/eu-west-3/guardduty/aws4_request, SignedHeaders=host, Signature=test";
    }
}
