package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** A policy on the tags CloudFormation gives a parameter decides the update of the parameter by its stack. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationSsmParameterTagAccessIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String PUT = "ssm:PutParameter";
    private static final String STACK_NAME_TAG = "aws:cloudformation:stack-name";

    @ParameterizedTest
    @ValueSource(strings = {"aws:ResourceTag/", "ssm:resourceTag/"})
    void anUpdateIsAllowedOnlyOnTheTagOfTheStackTheParameterHas(String prefix) {
        deploy("CreateStack", caller(STACKS_ONLY, allow(PUT, "ssm:AddTagsToResource", "ssm:GetParameters")),
                parameter("one"), "CREATE_COMPLETE");

        updateRefused(caller(STACKS_ONLY, allow("ssm:GetParameters"), put("Allow", prefix, "another-stack")),
                parameter("two"));
        updateRefused(caller(STACKS_ONLY, allow("ssm:GetParameters"), allow(PUT), put("Deny", prefix, stack)),
                parameter("two"));
        deploy("UpdateStack", caller(STACKS_ONLY, allow("ssm:GetParameters"), put("Allow", prefix, stack)),
                parameter("two"), "UPDATE_COMPLETE");
    }

    private void updateRefused(Map<String, String> caller, String template) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + PUT));
    }

    /** {@code effect} for putting a parameter of the stack {@code name}, by the tag its stack gives it. */
    private static String put(String effect, String prefix, String name) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + PUT + "\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"" + prefix + STACK_NAME_TAG + "\":\"" + name + "\"}}}";
    }

    private String parameter(String value) {
        return resource("AWS::SSM::Parameter", "\"Name\":\"tag-access-" + suffix + "\",\"Type\":\"String\","
                + "\"Value\":\"" + value + "\"");
    }
}
