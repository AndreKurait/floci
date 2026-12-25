package io.floci.aws.services.securityhub;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/** Each route asks for the action of its own operation. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SecurityHubRoutesIamIntegrationTest {

    private static final String ACCOUNT = "555566668152";
    private static final String REGION = "eu-central-1";
    private static final String ARN = "arn:aws:securityhub:eu-central-1:555566668152:";
    private static final List<Route> ROUTES = List.of(
            new Route("CreateInsight", "POST", "/insights"),
            new Route("GetInsights", "POST", "/insights/get"),
            new Route("GetInsightResults", "GET", "/insights/results/" + ARN + "insight/555566668152/custom/one"),
            new Route("UpdateInsight", "PATCH", "/insights/" + ARN + "insight/555566668152/custom/one"),
            new Route("DeleteInsight", "DELETE", "/insights/" + ARN + "insight/555566668152/custom/one"),
            new Route("CreateActionTarget", "POST", "/actionTargets"),
            new Route("DescribeActionTargets", "POST", "/actionTargets/get"),
            new Route("UpdateActionTarget", "PATCH", "/actionTargets/" + ARN + "action/custom/One"),
            new Route("DeleteActionTarget", "DELETE", "/actionTargets/" + ARN + "action/custom/One"));

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void eachRouteAsksForItsOwnAction() {
        String iam = EnforcementFixtures.auth(ACCOUNT, "iam");
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, "securityhub-routes");
        String hub = "arn:aws:securityhub:" + REGION + ":" + ACCOUNT + ":hub/default";
        for (Route route : ROUTES) {
            String action = "securityhub:" + route.operation();
            // Everything but the action is refused, and the action on the hub is enough.
            policy(iam, EnforcementFixtures.statement("Allow", "securityhub:*", "*") + ","
                    + EnforcementFixtures.statement("Deny", action, "*"));
            send(key, route, 403, action);
            policy(iam, EnforcementFixtures.statement("Allow", action, hub));
            // Security Hub is off in this account, which only a request let through finds out.
            send(key, route, 401, "InvalidAccessException");
        }
    }

    private void policy(String iam, String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, "securityhub-routes", "routes",
                EnforcementFixtures.policyOf(statements));
    }

    private static void send(UserCredentials key, Route route, int status, String part) {
        given().header("Authorization", EnforcementFixtures.auth(key.accessKeyId(), REGION, "securityhub"))
                .contentType("application/json").body("{}").request(route.method(), route.path()).then()
                .statusCode(status).body(containsString(part)).body(not(containsString("RuntimeException")));
    }

    private record Route(String operation, String method, String path) {
    }
}
