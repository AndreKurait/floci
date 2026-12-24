package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.FunctionUrlConfig;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An {@code AWS::Lambda::Url} whose {@code TargetFunctionArn} gives another account's function fails, whatever that
 * function's policy says, and the function of its name in the stack's account gets no URL in its place.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationUrlOfAnotherAccountIntegrationTest extends AnotherAccountsFunctionFixture {

    @Test
    void neitherFunctionGetsAUrl() {
        grant(null, "lambda:CreateFunctionUrlConfig");

        deploy("CreateStack", caller(EVERYTHING), template(function), "ROLLBACK_COMPLETE");

        assertThat(failure(), containsString("TargetFunctionArn cannot name another account's function: " + function));
        assertEquals(List.of(), urls(theirs));
        assertEquals(List.of(), urls(own));
    }

    @Test
    void aMoveToTheOtherAccountsFunctionLeavesTheUrlWhereItWas() {
        Map<String, String> caller = caller(EVERYTHING);
        deploy("CreateStack", caller, template(name), "CREATE_COMPLETE");

        deploy("UpdateStack", caller, template(function), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of("AWS_IAM"), urls(own));
        assertEquals(List.of(), urls(theirs));
        deleteStack(caller);
        assertEquals(List.of(), urls(own));
    }

    /** The auth types of the URLs the function of the account has. */
    private List<String> urls(LambdaClient lambda) {
        return lambda.listFunctionUrlConfigs(request -> request.functionName(name)).functionUrlConfigs().stream()
                .map(FunctionUrlConfig::authTypeAsString).toList();
    }

    private static String template(String function) {
        return resource("AWS::Lambda::Url", "\"TargetFunctionArn\":\"" + function + "\",\"AuthType\":\"AWS_IAM\"");
    }
}
