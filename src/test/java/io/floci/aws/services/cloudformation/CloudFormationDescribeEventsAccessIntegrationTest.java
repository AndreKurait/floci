package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/** With IAM enforcement on, DescribeEvents by an operation's ID alone is asked for the stack that ran it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationDescribeEventsAccessIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String TEMPLATE = resource("AWS::SSM::Parameter", "\"Type\":\"String\",\"Value\":\"x\"");

    @Test
    void anOperationIsReadOnlyByWhoMayReadItsStack() {
        String own = create(stack);
        String other = create(stack + "-other");
        String stackId = CfnRequests.describe(stack, root.get("Authorization"))
                .getString("**.find { it.name() == 'StackId' }");
        Map<String, String> caller = caller(statement("Allow", "cloudformation:DescribeEvents", stackId));

        events(caller, own, 200, "<OperationId>" + own + "</OperationId>");
        events(caller, other, 403, "cloudformation:DescribeEvents");
        events(root, other, 200, "<OperationId>" + other + "</OperationId>");

        deleteStack(root);
        events(caller, own, 200, "<OperationId>" + own + "</OperationId>");
    }

    private String create(String name) {
        String operation = CfnRequests.cfn("CreateStack", name).headers(root).formParam("TemplateBody", TEMPLATE)
                .when().post("/").then().statusCode(200)
                .extract().xmlPath().getString("CreateStackResponse.CreateStackResult.OperationId");
        cleanup.register(() -> CfnRequests.cfn("DeleteStack", name).headers(root).when().post("/"));
        CfnStackWaits.awaitStatus(name, "CREATE_COMPLETE", root.get("Authorization"));
        return operation;
    }

    private void events(Map<String, String> caller, String operation, int status, String part) {
        given().contentType("application/x-www-form-urlencoded").headers(caller)
                .formParam("Action", "DescribeEvents").formParam("Version", "2010-05-15")
                .formParam("OperationId", operation)
                .when().post("/").then().statusCode(status).body(containsString(part));
    }
}
