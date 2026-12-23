package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.lambda.LambdaClient;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An {@code AWS::Lambda::EventInvokeConfig} whose {@code FunctionName} gives another account's function: that
 * function's policy decides beside the caller's what the stack does to its configuration, and the configuration of
 * the function of its name in the stack's account stays as it is.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationEventInvokeConfigOfAnotherAccountIntegrationTest extends AnotherAccountsFunctionFixture {

    private static final String PUT = "lambda:PutFunctionEventInvokeConfig";
    private static final String GET = "lambda:GetFunctionEventInvokeConfig";
    private static final String UPDATE = "lambda:UpdateFunctionEventInvokeConfig";
    private static final String DELETE = "lambda:DeleteFunctionEventInvokeConfig";

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:lambda:us-east-1:%s:function:%s", "%s:function:%s"})
    void withoutAGrantBothFunctionsKeepTheirConfiguration(String reference) {
        retries(theirs, 2);
        retries(own, 1);

        assertCreateRefused(caller(EVERYTHING), template(reference.formatted(owner, name), 0), PUT, function);

        assertEquals(List.of(2), retries(theirs));
        assertEquals(List.of(1), retries(own));
    }

    @Test
    void aGrantedStackActsOnThatFunctionAlone() {
        retries(own, 1);
        Map<String, String> caller = caller(EVERYTHING);
        grant(null, PUT, GET, UPDATE, DELETE);

        deploy("CreateStack", caller, template(function, 0), "CREATE_COMPLETE");
        assertEquals(List.of(0), retries(theirs));
        deploy("UpdateStack", caller, template(function, 2), "UPDATE_COMPLETE");
        assertEquals(List.of(2), retries(theirs));
        String failing = template(function, 0)
                .replaceFirst("}}$", CfnStackWaits.failingResourceAfter("Resource") + "}}");
        deploy("UpdateStack", caller, failing, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(2), retries(theirs));
        deleteStack(caller);
        assertEquals(List.of(), retries(theirs));
        assertEquals(List.of(1), retries(own));
    }

    @Test
    void aRefusedUpdateIsUndoneWithoutTheRightToPut() {
        Map<String, String> caller = caller(EVERYTHING);
        grant(null, PUT, GET, DELETE);
        deploy("CreateStack", caller, template(function, 0), "CREATE_COMPLETE");
        revoke(null, PUT);

        deploy("UpdateStack", caller, template(function, 2), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(failure(), containsString("is not authorized to perform: " + UPDATE));
        assertEquals(List.of(0), retries(theirs));
    }

    /** The name and version stay the same, the function does not. */
    @Test
    void theOwnFunctionsConfigurationIsReplacedByTheOtherAccounts() {
        Map<String, String> caller = caller(EVERYTHING);
        deploy("CreateStack", caller, template(name, 0), "CREATE_COMPLETE");
        assertEquals(List.of(0), retries(own));
        grant(null, PUT);

        deploy("UpdateStack", caller, template(function, 2), "UPDATE_COMPLETE");

        assertEquals(List.of(2), retries(theirs));
        assertEquals(List.of(), retries(own));
    }

    private void retries(LambdaClient lambda, int attempts) {
        lambda.putFunctionEventInvokeConfig(request -> request.functionName(name).qualifier("1")
                .maximumRetryAttempts(attempts));
    }

    private List<Integer> retries(LambdaClient lambda) {
        return lambda.listFunctionEventInvokeConfigs(request -> request.functionName(name))
                .functionEventInvokeConfigs().stream().map(config -> config.maximumRetryAttempts()).toList();
    }

    private static String template(String function, int retries) {
        return resource("AWS::Lambda::EventInvokeConfig", "\"FunctionName\":\"" + function
                + "\",\"Qualifier\":\"1\",\"MaximumRetryAttempts\":" + retries);
    }
}
