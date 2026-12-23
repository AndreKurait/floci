package io.floci.aws.services.cloudformation;

import io.floci.aws.services.lambda.launcher.ContainerHandle;
import io.floci.aws.services.lambda.launcher.LambdaRuntimeLauncher;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An {@code AWS::Lambda::Alias} whose {@code FunctionName} gives another account's function: that function's policy
 * decides beside the caller's what the stack does to the alias and its provisioned concurrency, and both are that
 * function's, never those of the function of its name in the stack's account.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationAliasOfAnotherAccountIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String EVERYTHING = allow("cloudformation:*", "lambda:*");
    private static final String PUT = "lambda:PutProvisionedConcurrencyConfig";
    private static final String GET = "lambda:GetProvisionedConcurrencyConfig";
    private static final String DELETE = "lambda:DeleteProvisionedConcurrencyConfig";

    @InjectMock
    LambdaRuntimeLauncher launcher;

    private final String owner = "97" + account.substring(2);
    private final String name = "shared-" + suffix;
    private final String function = "arn:aws:lambda:us-east-1:" + owner + ":function:" + name;
    private LambdaClient theirs;
    private LambdaClient own;
    private String ownBefore;

    @BeforeEach
    void bothAccountsHaveAFunctionOfThatName() {
        when(launcher.supportsProvisionedConcurrency()).thenReturn(true);
        when(launcher.launchProvisioned(any())).thenAnswer(call -> {
            RuntimeApiServer runtime = mock(RuntimeApiServer.class);
            when(runtime.isInitialized()).thenReturn(true);
            LambdaFunction launched = call.getArgument(0);
            return new ContainerHandle(UUID.randomUUID().toString(), launched.getFunctionName(), runtime,
                    ContainerState.WARM);
        });
        theirs = functionOf(owner);
        own = functionOf(account);
        own.createAlias(request -> request.functionName(name).name("live").functionVersion("1"));
        capacity(own, 1);
        ownBefore = state(own);
    }

    @AfterEach
    void closeClients() {
        theirs.close();
        own.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:lambda:us-east-1:%s:function:%s", "%s:function:%s"})
    void withoutAGrantOfTheFunctionItsAliasAndCapacityStay(String reference) {
        theirs.createAlias(request -> request.functionName(name).name("live").functionVersion("1"));
        capacity(theirs, 1);
        String before = state(theirs);

        assertCreateRefused(caller(EVERYTHING), template(reference.formatted(owner, name), "of the stack", 2),
                "lambda:CreateAlias", function);

        assertEquals(before, state(theirs));
        assertEquals(ownBefore, state(own));
    }

    @Test
    void aGrantedStackActsOnThatFunctionAlone() {
        Map<String, String> caller = caller(EVERYTHING);
        grantAliases();
        deploy("CreateStack", caller, template(function, "first", 0), "CREATE_COMPLETE");
        assertEquals("first", description());

        grant("live", PUT, GET, DELETE);
        deploy("UpdateStack", caller, template(function, "second", 2), "UPDATE_COMPLETE");
        assertEquals("second", description());
        assertEquals(List.of(2), capacities(theirs));

        deploy("UpdateStack", caller, template(function, "third", 0), "UPDATE_COMPLETE");
        assertEquals("third", description());
        assertEquals(List.of(), capacities(theirs));
        assertEquals(ownBefore, state(own));

        deleteStack(caller);
        assertEquals(List.of(), theirs.listAliases(request -> request.functionName(name)).aliases());
        assertEquals(ownBefore, state(own));
    }

    @Test
    void capacityIsNeitherSetNorDroppedWithoutItsOwnGrant() {
        Map<String, String> caller = caller(EVERYTHING);
        grantAliases();
        deploy("CreateStack", caller, template(function, "first", 0), "CREATE_COMPLETE");
        grant("live", GET);
        deploy("UpdateStack", caller, template(function, "second", 2), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(failure(), containsString("is not authorized to perform: " + PUT));
        assertEquals("first", description());
        assertEquals(List.of(), capacities(theirs));

        grant("live", PUT);
        deploy("UpdateStack", caller, template(function, "third", 2), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller, template(function, "fourth", 0), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(failure(), containsString("is not authorized to perform: " + DELETE));
        assertEquals("third", description());
        assertEquals(List.of(2), capacities(theirs));
        assertEquals(ownBefore, state(own));
    }

    @Test
    void aRefusedUpdateIsUndoneWithoutTheRefusedRight() {
        Map<String, String> caller = caller(EVERYTHING);
        grantAliases();
        deploy("CreateStack", caller, template(function, "first", 0), "CREATE_COMPLETE");
        grant("live", PUT, GET, DELETE);
        deploy("UpdateStack", caller, template(function, "second", 2), "UPDATE_COMPLETE");

        revoke("live", PUT);
        deploy("UpdateStack", caller, template(function, "third", 3), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(failure(), containsString("is not authorized to perform: " + PUT));
        assertEquals("second", description());
        assertEquals(List.of(2), capacities(theirs));

        revoke(null, "lambda:UpdateAlias");
        String before = state(theirs);
        deploy("UpdateStack", caller, template(function, "fourth", 2), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(failure(), containsString("is not authorized to perform: lambda:UpdateAlias"));
        assertEquals(before, state(theirs));
        assertEquals(ownBefore, state(own));
    }

    @Test
    void theStacksRoleNeedsTheRightToo() {
        grantAliases();
        createAs(caller(EVERYTHING, allow("iam:PassRole")), template(function, "of the role", 0),
                serviceRole("deployer", allow("lambda:GetFunction")));

        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(failure(), containsString("is not authorized to perform: lambda:CreateAlias"));
        assertEquals(List.of(), theirs.listAliases(request -> request.functionName(name)).aliases());
        assertEquals(ownBefore, state(own));
    }

    /** CodeDeploy deploys to the functions of its own account, where this template would shift the one of that name. */
    @Test
    void codeDeployDoesNotShiftTheOwnFunctionInItsPlace() {
        grantAliases();
        String shifted = template(function, "shifted", 0).replaceFirst("\"Properties\"", """
                "UpdatePolicy":{"CodeDeployLambdaAliasUpdate":{"ApplicationName":"app",
                "DeploymentGroupName":"group"}},"Properties\"""");

        deploy("CreateStack", caller(EVERYTHING), shifted, "ROLLBACK_COMPLETE");

        assertEquals("CodeDeployLambdaAliasUpdate cannot shift an alias of another account's function.", failure());
        assertEquals(List.of(), theirs.listAliases(request -> request.functionName(name)).aliases());
        assertEquals(ownBefore, state(own));
    }

    private LambdaClient functionOf(String holder) {
        LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), holder, Region.US_EAST_1, baseUri);
        String role = EnforcementFixtures.createLambdaRole(cleanup, port(), holder);
        lambda.createFunction(request -> request.functionName(name).runtime("nodejs22.x").handler("index.handler")
                .role(role).publish(true).code(code -> code.zipFile(SdkBytes.fromByteArray(
                        LambdaCodeFixtures.nodeJsZip("exports.handler = async () => 1;")))));
        cleanup.register(() -> {
            try (LambdaClient deleting =
                         AwsTestClients.create(LambdaClient.builder(), holder, Region.US_EAST_1, baseUri)) {
                deleting.deleteFunction(request -> request.functionName(name));
            }
        });
        return lambda;
    }

    private void grantAliases() {
        grant(null, "lambda:CreateAlias", "lambda:GetAlias", "lambda:UpdateAlias", "lambda:DeleteAlias");
    }

    private void grant(String qualifier, String... actions) {
        for (String action : actions) {
            theirs.addPermission(request -> request.functionName(name).qualifier(qualifier).principal(account)
                    .statementId(action.substring("lambda:".length())).action(action));
        }
    }

    private void revoke(String qualifier, String action) {
        theirs.removePermission(request -> request.functionName(name).qualifier(qualifier)
                .statementId(action.substring("lambda:".length())));
    }

    private void capacity(LambdaClient lambda, int count) {
        lambda.putProvisionedConcurrencyConfig(request -> request.functionName(name).qualifier("live")
                .provisionedConcurrentExecutions(count));
    }

    private List<Integer> capacities(LambdaClient lambda) {
        return lambda.listProvisionedConcurrencyConfigs(request -> request.functionName(name))
                .provisionedConcurrencyConfigs().stream()
                .map(config -> config.requestedProvisionedConcurrentExecutions()).toList();
    }

    private String state(LambdaClient lambda) {
        return lambda.listAliases(request -> request.functionName(name)).aliases() + " " + capacities(lambda);
    }

    private String description() {
        return theirs.getAlias(request -> request.functionName(name).name("live")).description();
    }

    private String failure() {
        return CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
    }

    private static String template(String function, String description, int capacity) {
        return resource("AWS::Lambda::Alias", "\"Name\":\"live\",\"FunctionVersion\":\"1\",\"FunctionName\":\""
                + function + "\",\"Description\":\"" + description + "\"" + (capacity == 0 ? ""
                : ",\"ProvisionedConcurrencyConfig\":{\"ProvisionedConcurrentExecutions\":" + capacity + "}"));
    }
}
