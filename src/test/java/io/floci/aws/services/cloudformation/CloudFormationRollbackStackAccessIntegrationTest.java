package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Who may roll a stack back, and with whose rights its resources go back. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationRollbackStackAccessIntegrationTest extends CloudFormationEnforcementFixture {

    @Test
    void theCallerNeedsTheActionOnTheStackAndToPassTheRoleItNames() {
        leaveFailed(null);
        String role = serviceRole("rollback", allow("ssm:*"));

        assertRefused(caller(allow("cloudformation:UpdateStack")), null, "cloudformation:RollbackStack");
        assertRefused(caller(statement("Allow", "cloudformation:RollbackStack", stackArn("another"))), null,
                "cloudformation:RollbackStack");
        assertRefused(caller(rollbackOfTheStack()), role, "iam:PassRole");

        assertEquals("UPDATE_FAILED", terminal());
    }

    /**
     * "CloudFormation always uses that role for all operations that are performed on that stack", and who may not pass
     * it does so too (https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/using-iam-servicerole.html).
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theResourcesGoBackWithTheRightsOfTheRole(boolean ofTheStack) {
        String role = serviceRole("rollback", allow("ssm:*"));
        leaveFailed(ofTheStack ? role : null);
        Map<String, String> caller = ofTheStack ? caller(rollbackOfTheStack())
                : caller(rollbackOfTheStack(), statement("Allow", "iam:PassRole", role));

        rollBack(caller, ofTheStack ? null : role).then().statusCode(200);

        CfnStackWaits.awaitStatus(stack, "UPDATE_ROLLBACK_COMPLETE", root.get("Authorization"));
    }

    @Test
    void withoutARoleTheyGoBackWithTheRightsOfTheCaller() {
        leaveFailed(null);

        rollBack(caller(rollbackOfTheStack()), null).then().statusCode(200);

        assertEquals("UPDATE_ROLLBACK_FAILED", terminal());
        assertThat(stackEvents(), containsString("is not authorized to perform: ssm:PutParameter"));
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
    }

    /** A stack whose update changed one resource and failed at the next, and was not undone. */
    private void leaveFailed(String roleArn) {
        createAs(root, template("before", ""), roleArn);
        assertEquals("CREATE_COMPLETE", terminal());
        cfn("UpdateStack", root).formParam("TemplateBody", template("after", """
                ,"Next": {"Type": "AWS::SSM::Parameter", "DependsOn": "Resource", "Properties": {
                  "Type": "String", "Value": "after", "AllowedPattern": "none"}}"""))
                .formParam("DisableRollback", "true").when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "UPDATE_FAILED", root.get("Authorization"));
    }

    private static String template(String value, String more) {
        return """
                {"Resources": {"Resource": {"Type": "AWS::SSM::Parameter", "Properties": {
                  "Type": "String", "Value": "%s"}}%s}}""".formatted(value, more);
    }

    private String rollbackOfTheStack() {
        return statement("Allow", "cloudformation:RollbackStack", stackArn(stack));
    }

    private String stackArn(String name) {
        return "arn:aws:cloudformation:us-east-1:" + account + ":stack/" + name + "/*";
    }

    private Response rollBack(Map<String, String> caller, String roleArn) {
        RequestSpecification request = cfn("RollbackStack", caller);
        return (roleArn == null ? request : request.formParam("RoleARN", roleArn)).when().post("/");
    }

    private void assertRefused(Map<String, String> caller, String roleArn, String action) {
        rollBack(caller, roleArn).then().statusCode(403)
                .body(containsString("is not authorized to perform: " + action));
    }
}
