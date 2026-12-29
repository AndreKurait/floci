package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.InvalidOperationException;
import software.amazon.awssdk.services.cloudformation.model.ResourceSignalStatus;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackSetOperationResultStatus;
import software.amazon.awssdk.services.cloudformation.model.StackSetOperationStatus;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A stop that comes while a stack set waits in its first Region for a resource of its stack to be signalled. */
@QuarkusTest
class CloudFormationStackSetStopIntegrationTest {

    private static final String ACCOUNT = "444444444408";
    private static final String FIRST = "us-east-1";
    private static final String SECOND = "us-west-2";
    private static final Duration SOON = Duration.ofSeconds(20);
    private static final String TEMPLATE = """
            {"Resources":{"Waiting":{"Type":"AWS::CloudFormation::WaitCondition",
              "CreationPolicy":{"ResourceSignal":{"Timeout":"PT1M"}}}}}""";

    private final String name = "stopped-" + UUID.randomUUID().toString().substring(0, 8);
    private CloudFormationClient administrator;
    private CloudFormationClient first;
    private CloudFormationClient second;

    @BeforeEach
    void createStackSet() {
        administrator = AwsTestClients.create(CloudFormationClient.builder(), "444444444407", Region.of(FIRST));
        first = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.of(FIRST));
        second = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.of(SECOND));
        administrator.createStackSet(request -> request.stackSetName(name).templateBody(TEMPLATE));
    }

    @AfterEach
    void closeClients() {
        administrator.close();
        first.close();
        second.close();
    }

    @Test
    void aStopFinishesTheStackInProgressAndLeavesTheOtherRegion() {
        CompletableFuture<String> created = CompletableFuture.supplyAsync(() -> administrator.createStackInstances(
                request -> request.stackSetName(name).accounts(ACCOUNT).regions(FIRST, SECOND).operationId("deploy"))
                .operationId());
        String stack = await().atMost(SOON).until(() -> stacks(first), stacks -> !stacks.isEmpty()).getFirst();
        assertEquals(StackSetOperationStatus.RUNNING, status("deploy"));

        administrator.stopStackSetOperation(request -> request.stackSetName(name).operationId("deploy"));
        assertEquals(StackSetOperationStatus.STOPPING, status("deploy"));
        assertEquals(StackSetOperationStatus.STOPPING, administrator.listStackSetOperations(request ->
                request.stackSetName(name)).summaries().getFirst().status());
        await().atMost(SOON).ignoreExceptionsInstanceOf(CloudFormationException.class).until(() -> {
            first.signalResource(request -> request.stackName(stack).logicalResourceId("Waiting").uniqueId("test")
                    .status(ResourceSignalStatus.SUCCESS));
            return true;
        });

        assertEquals("deploy", created.join());
        assertEquals(StackSetOperationStatus.STOPPED, status("deploy"));
        assertEquals(List.of(StackSetOperationResultStatus.SUCCEEDED, StackSetOperationResultStatus.CANCELLED),
                administrator.listStackSetOperationResults(request -> request.stackSetName(name).operationId("deploy"))
                        .summaries().stream().map(result -> result.status()).toList());
        assertEquals("CREATE_COMPLETE", first.describeStacks(request -> request.stackName(stack)).stacks().getFirst()
                .stackStatusAsString());
        assertEquals(List.of(), stacks(second));

        administrator.stopStackSetOperation(request -> request.stackSetName(name).operationId("deploy"));
        administrator.deleteStackInstances(request -> request.stackSetName(name).accounts(ACCOUNT)
                .regions(FIRST, SECOND).retainStacks(false).operationId("delete"));
        assertEquals(StackSetOperationStatus.SUCCEEDED, status("delete"));
        assertEquals("Cannot Stop since Operation is in SUCCEEDED", assertThrows(InvalidOperationException.class,
                () -> administrator.stopStackSetOperation(request -> request.stackSetName(name).operationId("delete")))
                .awsErrorDetails().errorMessage());
        administrator.deleteStackSet(request -> request.stackSetName(name));
    }

    private StackSetOperationStatus status(String operationId) {
        return administrator.describeStackSetOperation(request -> request.stackSetName(name).operationId(operationId))
                .stackSetOperation().status();
    }

    /** The names of the stack set's stacks there. */
    private List<String> stacks(CloudFormationClient region) {
        return region.describeStacks().stacks().stream().map(Stack::stackName)
                .filter(stack -> stack.startsWith("StackSet-" + name)).toList();
    }
}
