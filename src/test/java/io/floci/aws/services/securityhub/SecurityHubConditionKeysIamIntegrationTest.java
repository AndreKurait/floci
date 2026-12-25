package io.floci.aws.services.securityhub;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/** Security Hub's condition keys hold what a request says of the findings it imports. */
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
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), user, "keys",
                EnforcementFixtures.policyOf("""
                        {"Effect": "Allow", "Action": "%s", "Resource": "*", "Condition": %s}"""
                        .formatted(action, condition)));
    }

    private static RequestSpecification as(String caller) {
        return given().header("Authorization", EnforcementFixtures.auth(caller, REGION, "securityhub"))
                .contentType("application/json");
    }
}
