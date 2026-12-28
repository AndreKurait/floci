package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.CreateFunctionResponse;
import software.amazon.awssdk.services.lambda.model.ResourceConflictException;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;

import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class CloudFormationFunctionOwnershipIntegrationTest {

    private static final String ACCOUNT = "123456789012";
    private static final Region REGION = Region.EU_WEST_1;
    private static final String FUNCTION = """
              %s:
                Type: AWS::Lambda::Function
                Properties:
                  FunctionName: %s
                  Runtime: nodejs22.x
                  Handler: index.handler
                  Role: arn:aws:iam::123456789012:role/worker
                  Code: {ZipFile: 'exports.handler = async () => ({});'}
            """;

    @Test
    void conflictingStackCannotChangeOrDeleteTheOwnersFunction() {
        String name = "owned-" + UUID.randomUUID();
        String template = "Resources:\n" + FUNCTION.formatted("Worker", name);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION);
             LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION)) {
            cfn.createStack(r -> r.stackName(name).templateBody(template));
            try {
                CfnStackWaits.awaitStatus(cfn, name, "CREATE_COMPLETE");
                String updated = template + "      Description: updated\n";
                cfn.updateStack(r -> r.stackName(name).templateBody(updated));
                CfnStackWaits.awaitStatus(cfn, name, "UPDATE_COMPLETE");
                String revision = lambda.getFunctionConfiguration(r -> r.functionName(name)).revisionId();
                assertConflict(cfn, name + "-other", template,
                        event -> event.resourceStatusReason().contains("Function already exist"));
                assertEquals(revision, lambda.getFunctionConfiguration(r -> r.functionName(name)).revisionId());
                assertEquals("updated", lambda.getFunctionConfiguration(r -> r.functionName(name)).description());
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
        }
    }

    /** Whichever create comes first makes the function; the other fails, and deleting its stack leaves it alone. */
    @RepeatedTest(5)
    void aStackRacingADirectCreateHasOneWinner() {
        String name = "raced-" + UUID.randomUUID();
        String template = "Resources:\n" + FUNCTION.formatted("Worker", name) + "      Description: stack\n";
        SdkBytes code = SdkBytes.fromByteArray(Base64.getDecoder().decode(
                LambdaCodeFixtures.nodeJsZipBase64("exports.handler = async () => ({});")));
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION);
             LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION);
             ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<CreateFunctionResponse> direct = workers.submit(() -> lambda.createFunction(r -> r.functionName(name)
                    .runtime("nodejs22.x").handler("index.handler").role("arn:aws:iam::123456789012:role/worker")
                    .description("direct").code(c -> c.zipFile(code))));
            cfn.createStack(r -> r.stackName(name).templateBody(template));
            String revision;
            try {
                revision = createdRevision(direct);
                CfnStackWaits.awaitStatus(cfn, name, revision == null ? "CREATE_COMPLETE" : "ROLLBACK_COMPLETE");
                assertEquals(revision == null ? "stack" : "direct",
                        lambda.getFunctionConfiguration(r -> r.functionName(name)).description());
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
            if (revision == null) {
                assertThrows(ResourceNotFoundException.class,
                        () -> lambda.getFunctionConfiguration(r -> r.functionName(name)));
            } else {
                assertEquals(revision, lambda.getFunctionConfiguration(r -> r.functionName(name)).revisionId());
                lambda.deleteFunction(r -> r.functionName(name));
            }
        }
    }

    /** The revision a direct create made, or null when it lost to the stack's. */
    private static String createdRevision(Future<CreateFunctionResponse> direct) {
        try {
            return direct.get(10, TimeUnit.SECONDS).revisionId();
        } catch (ExecutionException lost) {
            assertInstanceOf(ResourceConflictException.class, lost.getCause());
            return null;
        } catch (InterruptedException | TimeoutException e) {
            return fail(e);
        }
    }

    @Test
    void duplicateNamesRollBackOnlyTheWinner() {
        String name = "duplicate-" + UUID.randomUUID();
        String template = "Resources:\n" + FUNCTION.formatted("First", name) + FUNCTION.formatted("Second", name);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION);
             LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION)) {
            List<StackEvent> events = assertConflict(cfn, name, template,
                    event -> (name + " already exists in stack " + event.stackId()).equals(event.resourceStatusReason()));
            assertEquals(1, events.stream().filter(event -> "DELETE_COMPLETE".equals(event.resourceStatusAsString())).count());
            assertThrows(ResourceNotFoundException.class, () -> lambda.getFunctionConfiguration(r -> r.functionName(name)));
        }
    }

    @Test
    void failedReservationAfterCreationDoesNotLeakTheFunction() {
        String name = "reservation-" + UUID.randomUUID();
        String template = "Resources:\n" + FUNCTION.formatted("Worker", name) + "      ReservedConcurrentExecutions: -1\n";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION);
             LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION)) {
            cfn.createStack(r -> r.stackName(name).templateBody(template));
            try {
                CfnStackWaits.awaitStatus(cfn, name, "ROLLBACK_COMPLETE");
                assertThrows(ResourceNotFoundException.class, () -> lambda.getFunctionConfiguration(r -> r.functionName(name)));
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
        }
    }

    private List<StackEvent> assertConflict(CloudFormationClient cfn, String name, String template,
                                            Predicate<StackEvent> matchesReason) {
        cfn.createStack(r -> r.stackName(name).templateBody(template).disableValidation(true));
        try {
            CfnStackWaits.awaitStatus(cfn, name, "ROLLBACK_COMPLETE");
            List<StackEvent> events = cfn.describeStackEvents(r -> r.stackName(name)).stackEvents();
            assertEquals(1, events.stream().filter(event -> "CREATE_FAILED".equals(event.resourceStatusAsString()))
                    .filter(matchesReason).count());
            return events;
        } finally {
            CfnStackWaits.deleteStack(cfn, name);
        }
    }
}
