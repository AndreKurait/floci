package io.floci.aws.services.securityhub;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/** Security Hub's condition keys hold what a request says of the findings it imports or updates. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SecurityHubConditionKeysIamIntegrationTest {

    private static final String ACCOUNT = "555566668147";
    private static final String REGION = "eu-central-1";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private String run;
    private String user;
    private String caller;

    @BeforeEach
    void createCaller() {
        run = UUID.randomUUID().toString().substring(0, 8);
        user = "securityhub-keys-" + run;
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                EnforcementFixtures.auth(ACCOUNT, "iam"), user);
        caller = key.accessKeyId();
        // The hub stays for the class: a second request answers that it is on.
        as(ACCOUNT).body("{\"EnableDefaultStandards\": false}").post("/accounts");
    }

    @Test
    void findingsAreImportedForTheAccountsAllowedAlone() {
        allow("securityhub:BatchImportFindings", """
                {"StringEquals": {"securityhub:TargetAccount": "%s"}}""".formatted(ACCOUNT));
        as(caller).body(findings(ACCOUNT)).post("/findings/import")
                .then().statusCode(200).body("SuccessCount", equalTo(1));
        refused(findings("555566668148"));
        // One finding of another account among those of the one allowed.
        refused(findings(ACCOUNT, "555566668148"));
    }

    /** The user guide's policy: "BatchUpdateFindings can't be used to set Workflow.Status to SUPPRESSED". */
    @Test
    void aFindingIsUpdatedWithTheFieldsAndValuesAllowedAlone() {
        as(ACCOUNT).body(findings(ACCOUNT)).post("/findings/import").then().body("SuccessCount", equalTo(1));
        String any = "{\"Effect\": \"Allow\", \"Action\": \"securityhub:BatchUpdateFindings\", \"Resource\": \"*\"}";
        policy(any, deny("""
                {"StringEquals": {"securityhub:ASFFSyntaxPath/Workflow.Status": "SUPPRESSED"}}"""));
        update("{\"Status\": \"NOTIFIED\"}").statusCode(200).body("ProcessedFindings.size()", equalTo(1));
        update("{\"Status\": \"SUPPRESSED\"}").statusCode(403)
                .body(containsString("securityhub:BatchUpdateFindings"));

        // "To prevent a user from making any update to a specific field"
        policy(any, deny("""
                {"Null": {"securityhub:ASFFSyntaxPath/Workflow.Status": "false"}}"""));
        update("{\"Status\": \"NOTIFIED\"}").statusCode(403);
        update("null").statusCode(200);
        // An empty one has no key, and takes nothing away.
        update("{}").statusCode(200);
        as(ACCOUNT).body("{\"Filters\": {\"Id\": [{\"Comparison\": \"PREFIX\", \"Value\": \"finding-" + run + "\"}]}}")
                .post("/findings").then().body("Findings.Workflow.Status", equalTo(List.of("NOTIFIED")));
    }

    private ValidatableResponse update(String workflow) {
        return as(caller).body("""
                {"FindingIdentifiers": [{"Id": "finding-%s-%s",
                  "ProductArn": "arn:aws:securityhub:%s:%s:product/%s/default"}],
                 "Confidence": 50, "Workflow": %s}""".formatted(run, ACCOUNT, REGION, ACCOUNT, ACCOUNT, workflow))
                .patch("/findings/batchupdate").then();
    }

    private static String deny(String condition) {
        return """
                {"Effect": "Deny", "Action": "securityhub:BatchUpdateFindings", "Resource": "*", "Condition": %s}"""
                .formatted(condition);
    }

    private void refused(String body) {
        as(caller).body(body).post("/findings/import").then().statusCode(403)
                .body(containsString("securityhub:BatchImportFindings"));
    }

    private String findings(String... accounts) {
        return Stream.of(accounts).map(account -> """
                {"SchemaVersion": "2018-10-08", "Id": "finding-%s-%s", "GeneratorId": "test", "Title": "A finding",
                 "ProductArn": "arn:aws:securityhub:%s:%s:product/%s/default", "AwsAccountId": "%s",
                 "Description": "What was found.", "Types": ["TTPs/Test"], "Severity": {"Label": "HIGH"},
                 "CreatedAt": "2026-01-01T00:00:00Z", "UpdatedAt": "2026-01-01T00:00:00Z",
                 "Resources": [{"Type": "Other", "Id": "thing"}]}"""
                .formatted(run, account, REGION, ACCOUNT, ACCOUNT, account))
                .collect(Collectors.joining(",", "{\"Findings\": [", "]}"));
    }

    private void allow(String action, String condition) {
        policy("""
                {"Effect": "Allow", "Action": "%s", "Resource": "*", "Condition": %s}""".formatted(action, condition));
    }

    private void policy(String... statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), user, "keys",
                EnforcementFixtures.policyOf(String.join(",", statements)));
    }

    private static RequestSpecification as(String caller) {
        return given().header("Authorization", EnforcementFixtures.auth(caller, REGION, "securityhub"))
                .contentType("application/json");
    }
}
