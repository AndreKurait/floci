package io.floci.aws.services.securityhub;

import io.floci.aws.testing.ClassFixturePort;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;

@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SecurityHubInsightsIntegrationTest {

    private static final String REGION = "eu-west-3";
    private static final String INSIGHTS = "555566668150";
    private static final String ACTIONS = "555566668151";
    private static final String UNKNOWN = "Cannot find any insight for the given Arn";
    private static final String ACTION = "arn:aws:securityhub:" + REGION + ":" + ACTIONS + ":action/custom/";

    /** RestAssured's port before {@link ClassFixturePort#pin}, put back once the class is done. */
    private int previousPort;

    @TestHTTPResource("/")
    URI baseUri;

    @BeforeAll
    void enableSecurityHub() {
        previousPort = ClassFixturePort.pin(baseUri);
        RestAssuredJsonUtils.configureAwsContentTypes();
        as(INSIGHTS).body("{}").post("/insights/get").then().statusCode(401)
                .body("__type", equalTo("InvalidAccessException"));
        for (String account : List.of(INSIGHTS, ACTIONS)) {
            as(account).body("{\"EnableDefaultStandards\": false}").post("/accounts").then().statusCode(200);
        }
    }

    @AfterAll
    void restoreThePort() {
        ClassFixturePort.restore(previousPort);
    }

    @Test
    void anInsightCountsTheFindingsItsFiltersMatchByTheirValues() {
        as(INSIGHTS).body("{\"Findings\": [" + finding("one", "HIGH", "bucket", "key") + ","
                + finding("two", "HIGH", "key", "key") + "," + finding("three", "LOW", "bucket") + "]}")
                .post("/findings/import").then().statusCode(200).body("SuccessCount", equalTo(3));

        String arn = create("Risky resources", "\"SeverityLabel\": [{\"Comparison\": \"EQUALS\", \"Value\": \"HIGH\"}]");
        as(INSIGHTS).get("/insights/results/" + arn).then().statusCode(200)
                .body("InsightResults.InsightArn", equalTo(arn))
                .body("InsightResults.GroupByAttribute", equalTo("ResourceId"))
                .body("InsightResults.ResultValues.GroupByAttributeValue", equalTo(List.of("key", "bucket")))
                .body("InsightResults.ResultValues.Count", equalTo(List.of(2, 1)));

        // What an update doesn't give stays.
        as(INSIGHTS).body("{\"GroupByAttribute\": \"SeverityLabel\", \"Filters\": {}}").patch("/insights/" + arn)
                .then().statusCode(200);
        as(INSIGHTS).body("{\"InsightArns\": [\"" + arn + "\"]}").post("/insights/get").then().statusCode(200)
                .body("Insights.size()", equalTo(1)).body("Insights[0].InsightArn", equalTo(arn))
                .body("Insights[0].Name", equalTo("Risky resources")).body("Insights[0].Filters.size()", equalTo(0));
        as(INSIGHTS).get("/insights/results/" + arn).then()
                .body("InsightResults.ResultValues.GroupByAttributeValue", equalTo(List.of("HIGH", "LOW")));

        for (Map.Entry<Integer, String> size : Map.of(101, "'101' is greater than maximum value: 100.",
                0, "'0' is less than minimum value: '1'.").entrySet()) {
            as(INSIGHTS).body("{\"MaxResults\": " + size.getKey() + "}").post("/insights/get").then().statusCode(400)
                    .body("__type", equalTo("InvalidInputException"))
                    .body("message", equalTo("Invalid parameter 'MaxResults'. " + size.getValue()));
        }
        String other = create("All", "");
        String token = as(INSIGHTS).body("{\"MaxResults\": 1}").post("/insights/get").then().statusCode(200)
                .body("Insights.size()", equalTo(1)).body("NextToken", notNullValue()).extract().path("NextToken");
        as(INSIGHTS).body("{\"NextToken\": \"" + token + "\"}").post("/insights/get").then().statusCode(200)
                .body("Insights.size()", equalTo(1)).body("NextToken", equalTo(null));

        for (String each : List.of(arn, other)) {
            as(INSIGHTS).delete("/insights/" + each).then().statusCode(200).body("InsightArn", equalTo(each));
            as(INSIGHTS).get("/insights/results/" + each).then().statusCode(400)
                    .body("__type", equalTo("InvalidInputException")).body("message", equalTo(UNKNOWN));
        }
        as(INSIGHTS).body("{\"InsightArns\": [\"" + arn + "\"]}").post("/insights/get").then().statusCode(404);
        as(INSIGHTS).body("{}").patch("/insights/" + arn).then().statusCode(404);
        as(INSIGHTS).delete("/insights/" + arn).then().statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException")).body("message", equalTo(UNKNOWN));
    }

    @Test
    void anInsightNeedsFiltersAndAnAttributeSecurityHubKnows() {
        for (String body : List.of("{\"Name\": \"One\", \"Filters\": {}}",
                "{\"Name\": \"One\", \"GroupByAttribute\": \"ResourceId\"}",
                "{\"Filters\": {}, \"GroupByAttribute\": \"ResourceId\"}",
                "{\"Name\": \"One\", \"Filters\": {}, \"GroupByAttribute\": \"Colour\"}",
                "{\"Name\": \"One\", \"Filters\": {\"Colour\": []}, \"GroupByAttribute\": \"ResourceId\"}",
                "{\"Name\": \"One\", \"GroupByAttribute\": \"ResourceId\","
                        + " \"Filters\": {\"Title\": [{\"Comparison\": \"CONTAINS\", \"Value\": \"a\"}]}}")) {
            as(INSIGHTS).body(body).post("/insights").then().statusCode(400)
                    .body("__type", equalTo("InvalidInputException"));
        }
        // Another account's or Region's insight is none of this one.
        for (String arn : List.of("arn:aws:securityhub:eu-west-3:555566668151:insight/555566668151/custom/one",
                "arn:aws:securityhub:eu-west-1:555566668150:insight/555566668150/custom/one", "one")) {
            as(INSIGHTS).get("/insights/results/" + arn).then().statusCode(400).body("message", equalTo(UNKNOWN));
            as(INSIGHTS).delete("/insights/" + arn).then().statusCode(404);
        }
    }

    @Test
    void customActionsAreKeptByTheIdTheAccountGivesThem() {
        as(ACTIONS).body(action("Remediation", "Send to remediation")).post("/actionTargets").then().statusCode(200)
                .body("ActionTargetArn", equalTo(ACTION + "Remediation"));
        as(ACTIONS).body(action("Remediation", "Other")).post("/actionTargets").then().statusCode(409)
                .body("__type", equalTo("ResourceConflictException"))
                .body("message", equalTo("Action with Id: Remediation already exists"));
        for (String body : List.of(action("not-alphanumeric", "One"), action("A".repeat(21), "One"),
                action("One", "A name of 21 letters."), "{\"Id\": \"One\", \"Name\": \"One\"}")) {
            as(ACTIONS).body(body).post("/actionTargets").then().statusCode(400)
                    .body("__type", equalTo("InvalidInputException"));
        }

        as(ACTIONS).body("{\"Description\": \"Changed\"}").patch("/actionTargets/" + ACTION + "Remediation").then()
                .statusCode(200);
        as(ACTIONS).body("{\"ActionTargetArns\": [\"" + ACTION + "Remediation\"]}").post("/actionTargets/get").then()
                .statusCode(200).body("ActionTargets.size()", equalTo(1))
                .body("ActionTargets[0].Name", equalTo("Send to remediation"))
                .body("ActionTargets[0].Description", equalTo("Changed"))
                .body("ActionTargets[0].size()", equalTo(3));

        IntStream.rangeClosed(1, 49).forEach(index -> as(ACTIONS).body(action("Action" + index, "One"))
                .post("/actionTargets").then().statusCode(200));
        as(ACTIONS).body(action("Action50", "One")).post("/actionTargets").then().statusCode(429)
                .body("__type", equalTo("LimitExceededException"));

        String arn = ACTION + "Remediation";
        as(ACTIONS).delete("/actionTargets/" + arn).then().statusCode(200).body("ActionTargetArn", equalTo(arn));
        as(ACTIONS).delete("/actionTargets/" + arn).then().statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", equalTo("Given Arn: " + arn + " does not exist"));
        as(ACTIONS).body("{}").patch("/actionTargets/" + arn).then().statusCode(404);
        // One that is gone is left out, and the others are not listed in its place.
        as(ACTIONS).body("{\"ActionTargetArns\": [\"" + arn + "\"]}").post("/actionTargets/get").then().statusCode(200)
                .body("ActionTargets.size()", equalTo(0)).body("NextToken", equalTo(null));
        as(ACTIONS).body("{\"ActionTargetArns\": [\"" + arn + "\", \"" + ACTION + "Action7\"]}")
                .post("/actionTargets/get").then().statusCode(200)
                .body("ActionTargets.ActionTargetArn", equalTo(List.of(ACTION + "Action7")));
        as(ACTIONS).body("{}").post("/actionTargets/get").then().body("ActionTargets.size()", equalTo(49));
    }

    private static String create(String name, String filters) {
        return as(INSIGHTS).body("{\"Name\": \"" + name + "\", \"GroupByAttribute\": \"ResourceId\", \"Filters\": {"
                + filters + "}}").post("/insights").then().statusCode(200)
                .body("InsightArn", startsWith("arn:aws:securityhub:eu-west-3:555566668150:insight/555566668150/custom/"))
                .extract().path("InsightArn");
    }

    private static String action(String id, String name) {
        return "{\"Id\": \"" + id + "\", \"Name\": \"" + name + "\", \"Description\": \"Send it on\"}";
    }

    private static String finding(String id, String severity, String... resources) {
        String listed = List.of(resources).stream().map(resource -> "{\"Type\": \"Other\", \"Id\": \"" + resource + "\"}")
                .collect(Collectors.joining(","));
        return """
                {"SchemaVersion": "2018-10-08", "Id": "%s", "GeneratorId": "test", "Title": "A finding",
                 "ProductArn": "arn:aws:securityhub:%s:%s:product/%s/default", "AwsAccountId": "%s",
                 "Description": "What was found.", "Types": ["TTPs/Test"], "Severity": {"Label": "%s"},
                 "CreatedAt": "2026-01-01T00:00:00Z", "UpdatedAt": "2026-01-01T00:00:00Z", "Resources": [%s]}"""
                .formatted(id, REGION, INSIGHTS, INSIGHTS, INSIGHTS, severity, listed);
    }

    private static RequestSpecification as(String account) {
        return given().header("Authorization", EnforcementFixtures.auth(account, REGION, "securityhub"))
                .contentType("application/json");
    }
}
