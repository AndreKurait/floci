package io.floci.aws.services.securityhub;

import io.floci.aws.testing.ClassFixturePort;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SecurityHubAutomationRulesIntegrationTest {

    private static final String REGION = "eu-west-3";
    private static final String KEPT = "555566668153";
    private static final String APPLIED = "555566668154";
    private static final String ONE = "[{\"Comparison\": \"EQUALS\", \"Value\": \"one\"}]";

    /** RestAssured's port before {@link ClassFixturePort#pin}, put back once the class is done. */
    private int previousPort;

    @TestHTTPResource("/")
    URI baseUri;

    @BeforeAll
    void enableSecurityHub() {
        previousPort = ClassFixturePort.pin(baseUri);
        RestAssuredJsonUtils.configureAwsContentTypes();
        for (String account : List.of(KEPT, APPLIED)) {
            as(account).body("{\"EnableDefaultStandards\": false}").post("/accounts").then().statusCode(200);
        }
    }

    @AfterAll
    void restoreThePort() {
        ClassFixturePort.restore(previousPort);
    }

    @Test
    void aRuleIsKeptUpdatedAndDeleted() {
        String arn = create(KEPT, 7, "{\"Id\": " + ONE + "}", "{\"Confidence\": 5}", "\"Tags\": {\"team1\": \"web\"},");
        get(arn).body("Rules[0].RuleArn", equalTo(arn)).body("Rules[0].RuleStatus", equalTo("ENABLED"))
                .body("Rules[0].IsTerminal", equalTo(false)).body("Rules[0].RuleOrder", equalTo(7))
                .body("Rules[0].CreatedBy", equalTo("arn:aws:iam::555566668153:root"))
                .body("Rules[0].CreatedAt", notNullValue()).body("Rules[0].Tags", nullValue())
                .body("Rules[0].Actions[0].FindingFieldsUpdate.Confidence", equalTo(5));

        String missing = "arn:aws:securityhub:eu-west-3:555566668153:automation-rule/none";
        as(KEPT).body("""
                {"UpdateAutomationRulesRequestItems": [{"RuleArn": "%s", "RuleStatus": "DISABLED", "RuleOrder": 9},
                                                       {"RuleArn": "%s", "RuleOrder": 9}]}""".formatted(arn, missing))
                .patch("/automationrules/update").then().statusCode(200)
                .body("ProcessedAutomationRules", equalTo(List.of(arn)))
                .body("UnprocessedAutomationRules.RuleArn", equalTo(List.of(missing)))
                .body("UnprocessedAutomationRules[0].ErrorCode", equalTo(404));
        // What an update doesn't give stays.
        as(KEPT).get("/automationrules/list").then().statusCode(200)
                .body("AutomationRulesMetadata.RuleArn", hasItems(arn))
                .body("AutomationRulesMetadata.find { it.RuleArn == '" + arn + "' }.RuleStatus", equalTo("DISABLED"))
                .body("AutomationRulesMetadata.find { it.RuleArn == '" + arn + "' }.RuleName", equalTo("Rule 7"))
                .body("AutomationRulesMetadata.find { it.RuleArn == '" + arn + "' }.Criteria", nullValue());

        as(KEPT).body("{\"Tags\": {\"env\": \"dev\"}}").post("/tags/{arn}", arn).then().statusCode(200);
        as(KEPT).delete("/tags/{arn}?tagKeys=team1", arn).then().statusCode(200);
        as(KEPT).get("/tags/{arn}", arn).then().statusCode(200).body("Tags", equalTo(Map.of("env", "dev")));

        as(KEPT).body("{\"AutomationRulesArns\": [\"" + arn + "\", \"" + missing + "\"]}")
                .post("/automationrules/delete").then().statusCode(200)
                .body("ProcessedAutomationRules", equalTo(List.of(arn)))
                .body("UnprocessedAutomationRules.RuleArn", equalTo(List.of(missing)));
        get(arn).body("Rules.size()", equalTo(0)).body("UnprocessedAutomationRules.RuleArn", equalTo(List.of(arn)));
        as(KEPT).get("/tags/{arn}", arn).then().statusCode(404);
        as(KEPT).get("/automationrules/list").then().body("AutomationRulesMetadata.RuleArn", not(hasItems(arn)));
    }

    @Test
    void aRuleNeedsCriteriaAndAnUpdate() {
        String update = "{\"Confidence\": 5}";
        for (String rule : List.of(rule(1, "{}", update, ""), rule(1, "{\"Id\": " + ONE + "}", "{}", ""),
                rule(1, "{\"Id\": " + ONE + "}", "{\"Workflow\": {}}", ""),
                rule(1, "{\"Id\": " + ONE + "}", "{\"Note\": {\"UpdatedBy\": \"me\", \"Text\": \"" + "x".repeat(513)
                        + "\"}}", ""),
                rule(0, "{\"Id\": " + ONE + "}", update, ""), rule(1001, "{\"Id\": " + ONE + "}", update, ""),
                // GetFindings may filter by it, but a rule can't.
                rule(1, "{\"MalwareName\": " + ONE + "}", update, ""),
                rule(1, "{\"Id\": " + ONE + "}", update, "\"Tags\": {\"aws:reserved\": \"web\"},"),
                // AWS refuses the prefix in any letter case, so SecurityHub's own check does too.
                rule(1, "{\"Id\": " + ONE + "}", update, "\"Tags\": {\"AWS:reserved\": \"web\"},"))) {
            as(KEPT).body(rule).post("/automationrules/create").then().statusCode(400)
                    .body("__type", equalTo("InvalidInputException"));
        }
        as(KEPT).body("{\"AutomationRulesArns\": []}").post("/automationrules/get").then().statusCode(400);
    }

    @Test
    void theRulesOfAnAccountUpdateTheFindingsItImports() {
        // The later order has the last word, though it was made first.
        String last = create(APPLIED, 20, "{\"GeneratorId\": " + ONE + "}",
                "{\"Severity\": {\"Label\": \"INFORMATIONAL\"}}", "\"IsTerminal\": true,");
        create(APPLIED, 10, "{\"Title\": [{\"Comparison\": \"CONTAINS\", \"Value\": \"find\"}],"
                + " \"SeverityLabel\": [{\"Comparison\": \"EQUALS\", \"Value\": \"HIGH\"}],"
                + " \"WorkflowStatus\": [{\"Comparison\": \"EQUALS\", \"Value\": \"NEW\"}]}",
                "{\"Confidence\": 95, \"Severity\": {\"Label\": \"CRITICAL\"}, \"Workflow\": {\"Status\": \"SUPPRESSED\"},"
                        + " \"Note\": {\"Text\": \"By a rule\", \"UpdatedBy\": \"rules\"}}", "");
        create(APPLIED, 30, "{\"GeneratorId\": " + ONE + "}", "{\"Criticality\": 30}", "");
        create(APPLIED, 5, "{\"GeneratorId\": " + ONE + "}", "{\"Criticality\": 5}", "\"RuleStatus\": \"DISABLED\",");

        importFinding("one", "HIGH", "00");
        finding("one").body("Findings[0].Severity.Label", equalTo("INFORMATIONAL"))
                .body("Findings[0].FindingProviderFields.Severity.Label", equalTo("HIGH"))
                .body("Findings[0].Confidence", equalTo(95)).body("Findings[0].Criticality", nullValue())
                .body("Findings[0].Workflow.Status", equalTo("SUPPRESSED"))
                .body("Findings[0].Note.Text", equalTo("By a rule"))
                .body("Findings[0].Note.UpdatedAt", startsWith("20"));
        importFinding("other", "LOW", "00");
        finding("other").body("Findings[0].Severity.Label", equalTo("LOW")).body("Findings[0].Note", nullValue());

        // A rule doesn't look at what BatchUpdateFindings sets, and is not run by it, but by the next import.
        as(APPLIED).body("""
                {"FindingIdentifiers": [{"Id": "one", "ProductArn": "%s"}], "Workflow": {"Status": "RESOLVED"},
                 "Severity": {"Label": "LOW"}}""".formatted(product())).patch("/findings/batchupdate").then()
                .statusCode(200).body("ProcessedFindings.size()", equalTo(1));
        finding("one").body("Findings[0].Workflow.Status", equalTo("RESOLVED"));
        as(APPLIED).body("{\"AutomationRulesArns\": [\"" + last + "\"]}").post("/automationrules/delete").then()
                .statusCode(200);
        importFinding("one", "HIGH", "01");
        finding("one").body("Findings[0].Workflow.Status", equalTo("SUPPRESSED"))
                .body("Findings[0].Severity.Label", equalTo("CRITICAL"))
                // No terminal rule stands before it any more.
                .body("Findings[0].Criticality", equalTo(30));
    }

    private static String create(String account, int order, String criteria, String update, String more) {
        return as(account).body(rule(order, criteria, update, more)).post("/automationrules/create").then()
                .statusCode(200)
                .body("RuleArn", startsWith("arn:aws:securityhub:eu-west-3:" + account + ":automation-rule/"))
                .extract().path("RuleArn");
    }

    private static String rule(int order, String criteria, String update, String more) {
        return "{\"RuleName\": \"Rule " + order + "\", \"Description\": \"A rule\", \"RuleOrder\": " + order + ", " + more
                + " \"Criteria\": " + criteria + ", \"Actions\": [{\"Type\": \"FINDING_FIELDS_UPDATE\","
                + " \"FindingFieldsUpdate\": " + update + "}]}";
    }

    private static ValidatableResponse get(String arn) {
        return as(KEPT).body("{\"AutomationRulesArns\": [\"" + arn + "\"]}").post("/automationrules/get").then()
                .statusCode(200);
    }

    private static ValidatableResponse finding(String id) {
        return as(APPLIED).body("{\"Filters\": {\"Id\": [{\"Comparison\": \"EQUALS\", \"Value\": \"" + id + "\"}]}}")
                .post("/findings").then().statusCode(200).body("Findings.size()", equalTo(1));
    }

    private static void importFinding(String id, String severity, String second) {
        as(APPLIED).body("""
                {"Findings": [{"SchemaVersion": "2018-10-08", "Id": "%s", "GeneratorId": "%s", "Title": "A finding",
                 "ProductArn": "%s", "AwsAccountId": "%s", "Description": "What was found.",
                 "Types": ["TTPs/Test"], "Severity": {"Label": "%s"}, "CreatedAt": "2026-01-01T00:00:00Z",
                 "UpdatedAt": "2026-01-01T00:00:%sZ", "Resources": [{"Type": "Other", "Id": "thing"}]}]}"""
                .formatted(id, id, product(), APPLIED, severity, second)).post("/findings/import").then()
                .statusCode(200).body("SuccessCount", equalTo(1));
    }

    private static String product() {
        return "arn:aws:securityhub:eu-west-3:" + APPLIED + ":product/" + APPLIED + "/default";
    }

    private static RequestSpecification as(String account) {
        return given().header("Authorization", EnforcementFixtures.auth(account, REGION, "securityhub"))
                .contentType("application/json");
    }
}
