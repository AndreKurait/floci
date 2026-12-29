package io.floci.aws.services.aps;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.Map;

import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.IamTestPolicies.both;
import static io.floci.aws.testing.IamTestPolicies.deny;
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

    @RegisterExtension
    final TestAccount account = new TestAccount();

    private final AwsRequestSigner admin = account.signer("aps");

    @TestHTTPResource("/")
    URI endpoint;

    @ParameterizedTest
    @CsvSource({"/logging, loggingConfiguration", "/logging/query, queryLoggingConfiguration"})
    void aLoggingConfigurationNeedsTheDeliveryActionOfEachChange(String configuration, String member) throws Exception {
        String path = "/workspaces/" + createWorkspace() + configuration;
        String group = createLogGroup("/aws/vendedlogs/amp-iam");
        String body = "/logging".equals(configuration) ? "{\"logGroupArn\":\"" + group + "\"}"
                : "{\"destinations\":[{\"cloudWatchLogs\":{\"logGroupArn\":\"" + group
                + "\"},\"filters\":{\"qspThreshold\":0}}]}";
        AwsRequestSigner apsOnly = account.userSigner("aps", allow("\"aps:*\"", "*"));
        AwsRequestSigner denied = account.userSigner("aps", both(allow("\"*\"", "*"),
                deny(allow("\"logs:CreateLogDelivery\"", "*"))));
        AwsRequestSigner creator = account.userSigner("aps", allow("[\"aps:*\",\"logs:CreateLogDelivery\"]", "*"));
        AwsRequestSigner changer = account.userSigner("aps",
                allow("[\"aps:*\",\"logs:UpdateLogDelivery\",\"logs:DeleteLogDelivery\"]", "*"));
        // Allowed the AMP action alone, or everything but the delivery: refused, and nothing is stored.
        denied(send(apsOnly, "POST", path, body), "logs:CreateLogDelivery");
        denied(send(denied, "POST", path, body), "logs:CreateLogDelivery");
        send(admin, "GET", path, null).then().statusCode(404);

        send(creator, "POST", path, body).then().statusCode(202).body("status.statusCode", equalTo("ACTIVE"));
        // A describe needs no delivery action.
        send(apsOnly, "GET", path, null).then().statusCode(200)
                .body(member + ".status.statusCode", equalTo("ACTIVE"));

        // The one who may create a delivery may neither change nor remove it.
        denied(send(creator, "PUT", path, body), "logs:UpdateLogDelivery");
        denied(send(creator, "DELETE", path, null), "logs:DeleteLogDelivery");
        send(changer, "PUT", path, body).then().statusCode(202);
        send(admin, "GET", path, null).then().statusCode(200);
        send(changer, "DELETE", path, null).then().statusCode(202);
        send(admin, "GET", path, null).then().statusCode(404);
    }

    private String createWorkspace() throws Exception {
        return send(admin, "POST", "/workspaces", "{}").then().statusCode(202)
                .extract().path("workspaceId");
    }

    /** Creates the log group, as the account's administrator, and answers its ARN as AMP takes one. */
    private String createLogGroup(String name) throws Exception {
        SignedRestRequests.send(endpoint, account.signer("logs"), "POST", "/", "{\"logGroupName\":\"" + name + "\"}",
                "application/x-amz-json-1.1", Map.of("X-Amz-Target", "Logs_20140328.CreateLogGroup"))
                .then().statusCode(200);
        return "arn:aws:logs:us-east-1:" + account.id() + ":log-group:" + name + ":*";
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body) throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, body == null ? null : "application/json");
    }
}
