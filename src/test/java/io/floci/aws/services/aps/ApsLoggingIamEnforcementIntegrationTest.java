package io.floci.aws.services.aps;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.SignedRestRequests.denied;
import static org.hamcrest.Matchers.equalTo;

/**
 * With IAM enforcement on, a caller who makes, changes or removes a workspace's logging or query logging configuration
 * needs, beside the AMP action on the workspace, the CloudWatch Logs delivery action AWS sends the logs by, on every
 * resource: {@code logs:CreateLogDelivery}, {@code logs:UpdateLogDelivery} or {@code logs:DeleteLogDelivery}. A
 * request refused for it stores nothing.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class ApsLoggingIamEnforcementIntegrationTest {

    private static final String APS_ONLY = "{\"Effect\":\"Allow\",\"Action\":\"aps:*\",\"Resource\":\"*\"}";

    private final AwsRequestSigner admin = AwsRequestSigner.signedAs("test", "test", "aps");
    private final AwsRequestSigner logsAdmin = AwsRequestSigner.signedAs("test", "test", "logs");

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aLoggingConfigurationNeedsTheDeliveryActionOfEachChange() throws Exception {
        String workspace = createWorkspace();
        String path = "/workspaces/" + workspace + "/logging";
        String body = "{\"logGroupArn\":\"" + createLogGroup("/aws/vendedlogs/amp-iam-" + workspace) + "\"}";
        try (SignedIamUsers.User apsOnly = SignedIamUsers.createUser(endpoint, "aps-log-none-", "access",
                     policy(APS_ONLY));
             SignedIamUsers.User creator = SignedIamUsers.createUser(endpoint, "aps-log-create-", "access",
                     policy(APS_ONLY, allowOnAll("logs:CreateLogDelivery")));
             SignedIamUsers.User denied = SignedIamUsers.createUser(endpoint, "aps-log-deny-", "access",
                     policy("{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}",
                             "{\"Effect\":\"Deny\",\"Action\":\"logs:CreateLogDelivery\",\"Resource\":\"*\"}"));
             SignedIamUsers.User changer = SignedIamUsers.createUser(endpoint, "aps-log-change-", "access",
                     policy(APS_ONLY, allowOnAll("logs:UpdateLogDelivery"), allowOnAll("logs:DeleteLogDelivery")))) {
            // Allowed the AMP action alone, or everything but the delivery: refused, and nothing is stored.
            denied(send(apsOnly.signer("aps"), "POST", path, body), "logs:CreateLogDelivery");
            denied(send(denied.signer("aps"), "POST", path, body), "logs:CreateLogDelivery");
            send(admin, "GET", path, null).then().statusCode(404);

            send(creator.signer("aps"), "POST", path, body).then().statusCode(202)
                    .body("status.statusCode", equalTo("ACTIVE"));
            // A describe needs no delivery action.
            send(apsOnly.signer("aps"), "GET", path, null).then().statusCode(200)
                    .body("loggingConfiguration.status.statusCode", equalTo("ACTIVE"));

            // The one who may create a delivery may neither change nor remove it.
            denied(send(creator.signer("aps"), "PUT", path, body), "logs:UpdateLogDelivery");
            denied(send(creator.signer("aps"), "DELETE", path, null), "logs:DeleteLogDelivery");
            send(changer.signer("aps"), "PUT", path, body).then().statusCode(202);
            send(admin, "GET", path, null).then().statusCode(200);
            send(changer.signer("aps"), "DELETE", path, null).then().statusCode(202);
            send(admin, "GET", path, null).then().statusCode(404);
        } finally {
            send(admin, "DELETE", "/workspaces/" + workspace, null);
        }
    }

    @Test
    void aQueryLoggingConfigurationNeedsTheDeliveryActionOfEachChange() throws Exception {
        String workspace = createWorkspace();
        String path = "/workspaces/" + workspace + "/logging/query";
        String body = "{\"destinations\":[{\"cloudWatchLogs\":{\"logGroupArn\":\""
                + createLogGroup("/aws/vendedlogs/amp-iam-queries-" + workspace)
                + "\"},\"filters\":{\"qspThreshold\":0}}]}";
        try (SignedIamUsers.User apsOnly = SignedIamUsers.createUser(endpoint, "aps-qlog-none-", "access",
                     policy(APS_ONLY));
             SignedIamUsers.User creator = SignedIamUsers.createUser(endpoint, "aps-qlog-create-", "access",
                     policy(APS_ONLY, allowOnAll("logs:CreateLogDelivery")));
             SignedIamUsers.User changer = SignedIamUsers.createUser(endpoint, "aps-qlog-change-", "access",
                     policy(APS_ONLY, allowOnAll("logs:UpdateLogDelivery"), allowOnAll("logs:DeleteLogDelivery")))) {
            denied(send(apsOnly.signer("aps"), "POST", path, body), "logs:CreateLogDelivery");
            send(admin, "GET", path, null).then().statusCode(404);

            send(creator.signer("aps"), "POST", path, body).then().statusCode(202)
                    .body("status.statusCode", equalTo("ACTIVE"));
            denied(send(creator.signer("aps"), "PUT", path, body), "logs:UpdateLogDelivery");
            denied(send(creator.signer("aps"), "DELETE", path, null), "logs:DeleteLogDelivery");
            send(changer.signer("aps"), "PUT", path, body).then().statusCode(202);
            send(changer.signer("aps"), "DELETE", path, null).then().statusCode(202);
            send(admin, "GET", path, null).then().statusCode(404);
        } finally {
            send(admin, "DELETE", "/workspaces/" + workspace, null);
        }
    }

    private static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private static String allowOnAll(String action) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"*\"}";
    }

    private String createWorkspace() throws Exception {
        return send(admin, "POST", "/workspaces", "{\"alias\":\"logging-" + UUID.randomUUID() + "\"}").then()
                .statusCode(202).extract().path("workspaceId");
    }

    /** Creates the log group, as the account's administrator, and answers its ARN as AMP takes one. */
    private String createLogGroup(String name) throws Exception {
        SignedRestRequests.send(endpoint, logsAdmin, "POST", "/", "{\"logGroupName\":\"" + name + "\"}",
                "application/x-amz-json-1.1", Map.of("X-Amz-Target", "Logs_20140328.CreateLogGroup"))
                .then().statusCode(200);
        return "arn:aws:logs:us-east-1:000000000000:log-group:" + name + ":*";
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body) throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, body == null ? null : "application/json");
    }
}
