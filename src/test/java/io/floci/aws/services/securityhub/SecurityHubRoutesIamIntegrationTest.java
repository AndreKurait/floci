package io.floci.aws.services.securityhub;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/** Each route asks for the action of its own operation. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SecurityHubRoutesIamIntegrationTest {

    private static final String ACCOUNT = "555566668152";
    private static final String REGION = "eu-central-1";
    /** Where the account has Security Hub on. */
    private static final String OTHER_REGION = "eu-west-2";
    private static final String ARN = "arn:aws:securityhub:eu-central-1:555566668152:";
    private static final String HUB = ARN + "hub/default";
    private static final String RULE = ARN + "automation-rule/one";
    private static final List<Route> ROUTES = List.of(
            new Route("CreateInsight", "POST", "/insights", HUB),
            new Route("GetInsights", "POST", "/insights/get", HUB),
            new Route("GetInsightResults", "GET", "/insights/results/" + ARN + "insight/555566668152/custom/one", HUB),
            new Route("UpdateInsight", "PATCH", "/insights/" + ARN + "insight/555566668152/custom/one", HUB),
            new Route("DeleteInsight", "DELETE", "/insights/" + ARN + "insight/555566668152/custom/one", HUB),
            new Route("CreateActionTarget", "POST", "/actionTargets", HUB),
            new Route("DescribeActionTargets", "POST", "/actionTargets/get", HUB),
            new Route("UpdateActionTarget", "PATCH", "/actionTargets/" + ARN + "action/custom/One", HUB),
            new Route("DeleteActionTarget", "DELETE", "/actionTargets/" + ARN + "action/custom/One", HUB),
            new Route("CreateAutomationRule", "POST", "/automationrules/create", "*"),
            new Route("ListAutomationRules", "GET", "/automationrules/list", "*"),
            new Route("BatchGetAutomationRules", "POST", "/automationrules/get", RULE),
            new Route("BatchUpdateAutomationRules", "PATCH", "/automationrules/update", RULE),
            new Route("BatchDeleteAutomationRules", "POST", "/automationrules/delete", RULE));
    /** Names a rule in the requests that read one, and nothing in the others. */
    private static final String BODY = "{\"AutomationRulesArns\": [\"" + RULE + "\"],"
            + " \"UpdateAutomationRulesRequestItems\": [{\"RuleArn\": \"" + RULE + "\"}]}";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void eachRouteAsksForItsOwnAction() {
        String iam = EnforcementFixtures.auth(ACCOUNT, "iam");
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, "securityhub-routes");
        for (Route route : ROUTES) {
            String action = "securityhub:" + route.operation();
            // Everything but the action is refused, and the action on its resource is enough.
            policy(iam, "securityhub-routes", EnforcementFixtures.statement("Allow", "securityhub:*", "*") + ","
                    + EnforcementFixtures.statement("Deny", action, "*"));
            send(key, route, 403, action);
            policy(iam, "securityhub-routes", EnforcementFixtures.statement("Allow", action, route.resource()));
            // Security Hub is off in this Region, which only a request let through finds out.
            send(key, route, 401, "InvalidAccessException");
        }
    }

    @Test
    void aRuleIsReachedByItsOwnArnAndItsTags() {
        String iam = EnforcementFixtures.auth(ACCOUNT, "iam");
        UserCredentials key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, "securityhub-rules");
        as(ACCOUNT, OTHER_REGION).body("{\"EnableDefaultStandards\": false}").post("/accounts").then().statusCode(200);
        String tagged = "{\"RuleName\": \"One\", \"Description\": \"One\", \"RuleOrder\": 1,"
                + " \"Tags\": {\"team\": \"web\"},"
                + " \"Criteria\": {\"Title\": [{\"Comparison\": \"EQUALS\", \"Value\": \"One\"}]},"
                + " \"Actions\": [{\"Type\": \"FINDING_FIELDS_UPDATE\", \"FindingFieldsUpdate\": {\"Confidence\": 1}}]}";
        policy(iam, "securityhub-rules", EnforcementFixtures.statement("Allow", "securityhub:CreateAutomationRule", "*"));
        as(key.accessKeyId(), OTHER_REGION).body(tagged).post("/automationrules/create").then().statusCode(403)
                .body(containsString("securityhub:TagResource"));
        policy(iam, "securityhub-rules", EnforcementFixtures.statement("Allow", "securityhub:CreateAutomationRule", "*") + ","
                + EnforcementFixtures.statement("Allow", "securityhub:TagResource", "*"));
        String web = as(key.accessKeyId(), OTHER_REGION).body(tagged).post("/automationrules/create").then()
                .statusCode(200).extract().path("RuleArn");
        String data = as(ACCOUNT, OTHER_REGION).body(tagged.replace("web", "data")).post("/automationrules/create")
                .then().statusCode(200).extract().path("RuleArn");
        policy(iam, "securityhub-rules", """
                {"Effect": "Allow", "Action": "securityhub:BatchGetAutomationRules", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:ResourceTag/team": "web"}}}""");
        as(key.accessKeyId(), OTHER_REGION).body("{\"AutomationRulesArns\": [\"" + web + "\"]}")
                .post("/automationrules/get").then().statusCode(200)
                .body("Rules[0].CreatedBy", equalTo("arn:aws:iam::555566668152:user/securityhub-rules"));
        as(key.accessKeyId(), OTHER_REGION).body("{\"AutomationRulesArns\": [\"" + web + "\",\"" + data + "\"]}")
                .post("/automationrules/get").then().statusCode(403);
    }

    private static RequestSpecification as(String caller, String region) {
        return given().header("Authorization", EnforcementFixtures.auth(caller, region, "securityhub"))
                .contentType("application/json");
    }

    private void policy(String iam, String user, String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, user, "routes",
                EnforcementFixtures.policyOf(statements));
    }

    private static void send(UserCredentials key, Route route, int status, String part) {
        as(key.accessKeyId(), REGION).body(BODY).request(route.method(), route.path()).then()
                .statusCode(status).body(containsString(part));
    }

    private record Route(String operation, String method, String path, String resource) {
    }
}
