package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.FunctionConfiguration;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An {@code AWS::Lambda::Version} whose {@code FunctionName} gives another account's function: that function's policy
 * decides beside the caller's whether the stack publishes, keeps and deletes a version, which is that function's.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationVersionOfAnotherAccountIntegrationTest extends AnotherAccountsFunctionFixture {

    private static final String PUBLISH = "lambda:PublishVersion";
    private static final String LIST = "lambda:ListVersionsByFunction";
    private static final String DELETE = "lambda:DeleteFunction";
    private static final String CAPACITY =
            ",\"ProvisionedConcurrencyConfig\":{\"ProvisionedConcurrentExecutions\":2}";

    /** Changed since version 1, so that publishing makes version 2. */
    @BeforeEach
    void bothFunctionsHaveSomethingToPublish() {
        for (LambdaClient lambda : List.of(theirs, own)) {
            lambda.updateFunctionConfiguration(request -> request.functionName(name).timeout(7));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:lambda:us-east-1:%s:function:%s", "%s:function:%s"})
    void withoutAGrantNothingIsPublished(String reference) {
        assertCreateRefused(caller(EVERYTHING), template(reference.formatted(owner, name), "first", ""), PUBLISH,
                function);

        assertVersions(theirs, "1");
        assertVersions(own, "1");
    }

    @Test
    void aGrantedStackPublishesAndDeletesThatFunctionsVersion() {
        Map<String, String> caller = caller(EVERYTHING);
        grant(null, PUBLISH);
        deploy("CreateStack", caller, template(function, "first", ""), "CREATE_COMPLETE");
        assertVersions(theirs, "1", "2");

        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertVersions(theirs, "1", "2");

        grant("2", DELETE);
        deleteStack(caller);
        assertVersions(theirs, "1");
        assertVersions(own, "1");
    }

    /** Which versions there are is asked before another one is published in the place of the stack's. */
    @Test
    void anUpdatePublishesAnotherVersionOnceItMayLook() {
        Map<String, String> caller = caller(EVERYTHING);
        grant(null, PUBLISH);
        deploy("CreateStack", caller, template(function, "first", ""), "CREATE_COMPLETE");
        theirs.updateFunctionConfiguration(request -> request.functionName(name).timeout(8));

        deploy("UpdateStack", caller, template(function, "second", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(failure(), containsString("is not authorized to perform: " + LIST));
        assertVersions(theirs, "1", "2");

        grant(null, LIST);
        deploy("UpdateStack", caller, template(function, "third", ""), "UPDATE_COMPLETE");
        cfn("DescribeStackEvents", caller).when().post("/").then().statusCode(200)
                .body(containsString("is not authorized to perform: " + DELETE + " on resource: " + function + ":2"));
        assertVersions(theirs, "1", "2", "3");
        assertVersions(own, "1");
    }

    @Test
    void aVersionThatMovesToAnotherFunctionIsDeletedAsFarAsItsOwnerAllowsIt() {
        Map<String, String> caller = caller(EVERYTHING);
        deploy("CreateStack", caller, template(name, "first", ""), "CREATE_COMPLETE");
        assertVersions(own, "1", "2");

        grant(null, PUBLISH);
        deploy("UpdateStack", caller, template(function, "first", ""), "UPDATE_COMPLETE");
        assertVersions(own, "1");
        assertVersions(theirs, "1", "2");

        deploy("UpdateStack", caller, template(name, "first", ""), "UPDATE_COMPLETE");
        cfn("DescribeStackEvents", caller).when().post("/").then().statusCode(200)
                .body(containsString("is not authorized to perform: " + DELETE + " on resource: " + function + ":2"));
        assertVersions(own, "1", "3");
        assertVersions(theirs, "1", "2");
    }

    /** The owner can grant the capacity of a version, and its deletion, only once there is one. */
    @Test
    void refusedCapacityLeavesTheVersionToTheRollback() {
        Map<String, String> caller = caller(EVERYTHING);
        grant(null, PUBLISH, LIST);

        createAs(caller, template(function, "first", CAPACITY), null);
        assertEquals("ROLLBACK_FAILED", terminal());
        assertThat(failure(), containsString("is not authorized to perform: lambda:PutProvisionedConcurrencyConfig"));
        assertVersions(theirs, "1", "2");
        assertEquals(List.of(), theirs.listProvisionedConcurrencyConfigs(request -> request.functionName(name))
                .provisionedConcurrencyConfigs());

        grant("2", DELETE);
        deleteStack(caller);
        assertVersions(theirs, "1");
        assertVersions(own, "1");
    }

    @Test
    void aVersionThatAFailedUpdateCouldNotDeleteGoesWithTheNextUpdate() {
        Map<String, String> caller = caller(EVERYTHING);
        grant(null, PUBLISH, LIST);
        deploy("CreateStack", caller, template(name, "first", ""), "CREATE_COMPLETE");

        deploy("UpdateStack", caller, template(function, "second", CAPACITY), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(failure(), containsString("is not authorized to perform: lambda:PutProvisionedConcurrencyConfig"));
        assertVersions(theirs, "1", "2");
        assertVersions(own, "1", "2");

        grant("2", DELETE);
        own.updateFunctionConfiguration(request -> request.functionName(name).timeout(8));
        deploy("UpdateStack", caller, template(name, "third", ""), "UPDATE_COMPLETE");
        assertVersions(theirs, "1");
        assertVersions(own, "1", "3");

        deleteStack(caller);
        assertVersions(own, "1");
    }

    /** The Lambda guide does not list {@code PutRuntimeManagementConfig} among what such a policy can grant. */
    @Test
    void aRuntimePolicyIsRefusedBeforeAnythingIsPublished() {
        grant(null, PUBLISH, LIST);

        assertCreateRefused(caller(EVERYTHING),
                template(function, "first", ",\"RuntimePolicy\":{\"UpdateRuntimeOn\":\"FunctionUpdate\"}"),
                "lambda:PutRuntimeManagementConfig", function);

        assertVersions(theirs, "1");
        assertVersions(own, "1");
    }

    private void assertVersions(LambdaClient lambda, String... published) {
        assertEquals(List.of(published), lambda.listVersionsByFunction(request -> request.functionName(name))
                .versions().stream().map(FunctionConfiguration::version).filter(version -> !"$LATEST".equals(version))
                .toList());
    }

    private static String template(String function, String description, String further) {
        return resource("AWS::Lambda::Version", "\"FunctionName\":\"" + function + "\",\"Description\":\""
                + description + "\"" + further);
    }
}
