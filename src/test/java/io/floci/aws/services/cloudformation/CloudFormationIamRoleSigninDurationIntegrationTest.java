package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.iam.IamClient;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An {@code AWS::IAM::Role} gives its {@code MaxSigninSessionDuration} to the role, an update changes it on
 * the role it already has, and a failed update puts the previous one back.
 */
@QuarkusTest
class CloudFormationIamRoleSigninDurationIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-role-signin");

    @Test
    void theLimitFollowsTheTemplateUntilTheTemplateDropsIt() {
        String roleName = create(7200);
        assertEquals(7200, signinDuration(roleName));

        stack.update(template(28800, ""), "UPDATE_COMPLETE");
        assertEquals(28800, signinDuration(roleName));

        stack.update(template(null, ""), "UPDATE_COMPLETE");
        assertEquals(3600, signinDuration(roleName));
    }

    @Test
    void updateKeepsALimitTheTemplateNeverDeclared() {
        String roleName = create(null);
        stack.client(IamClient.builder()).updateRole(r -> r.roleName(roleName).maxSigninSessionDuration(28800));

        stack.update(template(null, "").replace("\"Properties\": {", "\"Properties\": {\"Description\": \"changed\", "),
                "UPDATE_COMPLETE");

        assertEquals(28800, signinDuration(roleName));
    }

    @ParameterizedTest
    @CsvSource({"7200, 28800, 7200", "7200, , 7200", ", 28800, 3600"})
    void laterResourceFailureRestoresTheLimit(Integer before, Integer after, int restored) {
        String roleName = create(before);

        stack.update(template(after, CfnStackWaits.failingResourceAfter("Role")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(restored, signinDuration(roleName));
    }

    private String create(Integer limit) {
        return CfnStackWaits.output(stack.create(template(limit, "")), "RoleName");
    }

    private int signinDuration(String roleName) {
        return stack.client(IamClient.builder()).getRole(r -> r.roleName(roleName)).role().maxSigninSessionDuration();
    }

    private static String template(Integer limit, String laterResource) {
        return """
                {"Resources": {
                  "Role": {"Type": "AWS::IAM::Role", "Properties": {%s
                    "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": []}}}%s
                },
                "Outputs": {"RoleName": {"Value": {"Ref": "Role"}}}}"""
                .formatted(limit == null ? "" : "\"MaxSigninSessionDuration\": " + limit + ",", laterResource);
    }
}
