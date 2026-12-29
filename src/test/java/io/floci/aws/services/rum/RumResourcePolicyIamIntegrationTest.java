package io.floci.aws.services.rum;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;

/**
 * An app monitor's policy decides PutRumEvents beside the caller's own: AWS's evaluation suite records its Deny
 * (behavioral/rum/check_put_rum_events_missing_permission_denied.py).
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RumResourcePolicyIamIntegrationTest {

    private static final String ACCOUNT = "464646464646";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String monitor;
    private String monitorId;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createMonitor() {
        monitor = EnforcementFixtures.uniqueName("site-");
        monitorId = signedBy(ACCOUNT).body("{\"Name\":\"%s\",\"Domain\":\"example.com\"}".formatted(monitor))
                .when().post("/appmonitor").then().statusCode(200).extract().path("Id");
        cleanup.register(() -> signedBy(ACCOUNT).when().delete("/appmonitor/{name}", monitor).then().statusCode(200));
    }

    // Catches: PutRumEvents taking the events of a caller the app monitor's policy denies.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDenyInTheAppMonitorsPolicyRefusesItsEventsUntilThePolicyIsDeleted(boolean root) {
        String caller = root ? ACCOUNT : userAllowed(statement("Allow", "rum:*", "*"));
        putRumEvents(caller).statusCode(200);

        putPolicy("Deny");

        putRumEvents(caller).statusCode(403).body("__type", equalTo("AccessDeniedException"))
                .body("message", endsWith(" with an explicit deny in a resource-based policy"));
        getAppMonitor(caller).statusCode(200);
        signedBy(ACCOUNT).when().delete("/appmonitor/{name}/policy", monitor).then().statusCode(200);
        putRumEvents(caller).statusCode(200);
    }

    @Test
    void anAllowInTheAppMonitorsPolicyGrantsPutRumEventsAlone() {
        String caller = userAllowed(statement("Allow", "sts:GetCallerIdentity", "*"));
        putRumEvents(caller).statusCode(403);

        putPolicy("Allow");

        putRumEvents(caller).statusCode(200);
        getAppMonitor(caller).statusCode(403);
    }

    /** A policy on every action, of which an app monitor's decides PutRumEvents alone. */
    private void putPolicy(String effect) {
        String policy = policyOf("""
                {"Effect":"%s","Principal":"*","Action":"rum:*",
                 "Resource":"arn:aws:rum:us-east-1:%s:appmonitor/%s"}""".formatted(effect, ACCOUNT, monitor));
        signedBy(ACCOUNT)
                .body("{\"PolicyDocument\":%s}".formatted(JacksonConfig.jsonMapper().writeValueAsString(policy)))
                .when().put("/appmonitor/{name}/policy", monitor).then().statusCode(200);
    }

    private ValidatableResponse putRumEvents(String accessKeyId) {
        return signedBy(accessKeyId).body("""
                {"BatchId":"%s","AppMonitorDetails":{},"UserDetails":{},"RumEvents":[]}"""
                .formatted(UUID.randomUUID())).when().post("/appmonitors/{id}/", monitorId).then();
    }

    private ValidatableResponse getAppMonitor(String accessKeyId) {
        return signedBy(accessKeyId).when().get("/appmonitor/{name}", monitor).then();
    }

    private RequestSpecification signedBy(String accessKeyId) {
        return given().port(baseUri.getPort()).header("Authorization", auth(accessKeyId, "rum"))
                .contentType("application/json");
    }

    /** The access key of a new user with {@code statement} as its own policy. */
    private String userAllowed(String statement) {
        String user = EnforcementFixtures.uniqueName("web-");
        String iam = auth(ACCOUNT, "iam");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), iam, user).accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), iam, user, "own", policyOf(statement));
        return accessKeyId;
    }
}
