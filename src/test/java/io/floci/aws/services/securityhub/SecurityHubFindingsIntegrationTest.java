package io.floci.aws.services.securityhub;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EventRuleQueue;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Findings over the AWS wire: each import and update reaches an EventBridge rule as an event of its own. */
@QuarkusTest
class SecurityHubFindingsIntegrationTest {

    private static final String ACCOUNT = "555566668149";
    private static final String REGION = "eu-west-3";
    private static final String PRODUCT = "arn:aws:securityhub:" + REGION + ":" + ACCOUNT + ":product/" + ACCOUNT
            + "/default";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anImportedAndAnUpdatedFindingAreEventsOfTheirOwn() throws Exception {
        securityHub().body("{\"EnableDefaultStandards\": false}").post("/accounts").then().statusCode(200);
        try (EventRuleQueue queue = EventRuleQueue.route(ACCOUNT, REGION, "securityhub-findings",
                "{\"source\":[\"aws.securityhub\"],\"detail-type\":[\"Security Hub Findings - Imported\"]}")) {
            securityHub().body("{\"Findings\": [" + finding("one") + "," + finding("two") + "]}")
                    .post("/findings/import").then().statusCode(200).body("SuccessCount", equalTo(2));
            securityHub().body("""
                    {"FindingIdentifiers": [{"Id": "one", "ProductArn": "%s"}, {"Id": "none", "ProductArn": "%s"}],
                     "Workflow": {"Status": "RESOLVED"}, "Note": {"Text": "Done", "UpdatedBy": "analyst"}}"""
                    .formatted(PRODUCT, PRODUCT)).patch("/findings/batchupdate").then().statusCode(200)
                    .body("ProcessedFindings.Id", equalTo(List.of("one")))
                    .body("ProcessedFindings[0].ProductArn", equalTo(PRODUCT))
                    .body("UnprocessedFindings[0].FindingIdentifier.Id", equalTo("none"))
                    .body("UnprocessedFindings[0].ErrorCode", equalTo("FindingNotFound"));

            List<JsonNode> events = new ArrayList<>();
            await().atMost(Duration.ofSeconds(20)).until(() -> {
                events.addAll(queue.drain());
                return events.size() >= 3;
            });
            assertEquals(List.of("one NEW", "one RESOLVED", "two NEW"), events.stream().map(event -> {
                JsonNode findings = event.path("detail").path("findings");
                assertEquals(1, findings.size());
                JsonNode finding = findings.path(0);
                assertEquals(List.of(PRODUCT + "/" + finding.path("Id").asString()),
                        event.path("resources").valueStream().map(JsonNode::asString).toList());
                return finding.path("Id").asString() + " " + finding.path("Workflow").path("Status").asString();
            }).sorted().toList());
        }
        securityHub().body("""
                {"Filters": {"WorkflowStatus": [{"Value": "RESOLVED", "Comparison": "EQUALS"}]}}""").post("/findings")
                .then().statusCode(200).body("Findings.Id", equalTo(List.of("one")))
                .body("Findings[0].Note.Text", equalTo("Done"));
    }

    @Test
    void aFindingIsKeptWithoutTheNullAmongItsResourcesTags() {
        securityHub().body("{\"EnableDefaultStandards\": false}").post("/accounts");
        String tagged = finding("null-tag")
                .replace("\"Id\": \"thing\"", "\"Id\": \"thing\", \"Tags\": {\"team\": null, \"env\": \"test\"}");

        securityHub().body("{\"Findings\": [" + tagged + "]}").post("/findings/import").then().statusCode(200)
                .body("SuccessCount", equalTo(1), "FailedCount", equalTo(0));
        securityHub().body("{\"Filters\": {\"Id\": [{\"Value\": \"null-tag\", \"Comparison\": \"EQUALS\"}]}}")
                .post("/findings").then().statusCode(200)
                .body("Findings[0].Resources[0].Tags", equalTo(Map.of("env", "test")));
    }

    private static RequestSpecification securityHub() {
        return given().header("Authorization", EnforcementFixtures.auth(ACCOUNT, REGION, "securityhub"))
                .contentType("application/json");
    }

    private static String finding(String id) {
        return """
                {"SchemaVersion": "2018-10-08", "Id": "%s", "GeneratorId": "test", "Title": "A finding",
                 "ProductArn": "%s", "AwsAccountId": "%s", "Description": "What was found.", "Types": ["TTPs/Test"],
                 "Severity": {"Label": "HIGH"}, "CreatedAt": "2026-01-01T00:00:00Z",
                 "UpdatedAt": "2026-01-01T00:00:00Z", "Resources": [{"Type": "Other", "Id": "thing"}]}"""
                .formatted(id, PRODUCT, ACCOUNT);
    }
}
