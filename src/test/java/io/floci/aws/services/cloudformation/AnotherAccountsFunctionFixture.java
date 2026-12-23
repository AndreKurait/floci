package io.floci.aws.services.cloudformation;

import io.floci.aws.services.lambda.launcher.ContainerHandle;
import io.floci.aws.services.lambda.launcher.LambdaRuntimeLauncher;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.InjectMock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A function of another account, and one of its name in the stack's account; each has version 1. */
abstract class AnotherAccountsFunctionFixture extends CloudFormationEnforcementFixture {

    static final String EVERYTHING = allow("cloudformation:*", "lambda:*");

    /** Starts no container: a provisioned environment is ready at once. */
    @InjectMock
    LambdaRuntimeLauncher launcher;

    final String owner = "97" + account.substring(2);
    final String name = "shared-" + suffix;
    final String function = "arn:aws:lambda:us-east-1:" + owner + ":function:" + name;
    LambdaClient theirs;
    LambdaClient own;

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
    }

    @AfterEach
    void closeClients() {
        theirs.close();
        own.close();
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

    /** Lets the stack's account do {@code actions} on the other account's function, or on its {@code qualifier}. */
    void grant(String qualifier, String... actions) {
        for (String action : actions) {
            theirs.addPermission(request -> request.functionName(name).qualifier(qualifier).principal(account)
                    .statementId(action.substring("lambda:".length())).action(action));
        }
    }

    void revoke(String qualifier, String action) {
        theirs.removePermission(request -> request.functionName(name).qualifier(qualifier)
                .statementId(action.substring("lambda:".length())));
    }

    String failure() {
        return CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
    }
}
