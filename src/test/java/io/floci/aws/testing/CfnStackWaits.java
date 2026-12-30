package io.floci.aws.testing;

import io.restassured.path.xml.XmlPath;
import io.restassured.path.xml.element.Node;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.awaitility.core.ConditionTimeoutException;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.DeleteStackRequest;
import software.amazon.awssdk.services.cloudformation.model.DescribeStacksRequest;
import software.amazon.awssdk.services.cloudformation.model.ResourceStatus;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * DeleteStack answers before the stack is gone. The deletion runs on an executor, so a test
 * that looks at the stack's resources right after the answer races it.
 */
public final class CfnStackWaits {

    private CfnStackWaits() {
    }

    /** What DescribeStacks reported: the status and, when present, the StackStatusReason. */
    public record StackState(String status, String reason) {
    }

    private static final Set<String> TERMINAL = Set.of(
            "CREATE_COMPLETE", "CREATE_FAILED", "ROLLBACK_COMPLETE", "ROLLBACK_FAILED",
            "UPDATE_COMPLETE", "UPDATE_FAILED", "UPDATE_ROLLBACK_COMPLETE", "UPDATE_ROLLBACK_FAILED",
            "DELETE_COMPLETE", "DELETE_FAILED");

    private static final Set<String> OPERATION_STARTS = Set.of("CREATE_IN_PROGRESS", "UPDATE_IN_PROGRESS");

    /** The stack operation runs on another thread: the first look is immediate and the rest are close together. */
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Duration POLL = Duration.ofMillis(10);

    /**
     * Waits until DescribeStacks reports a terminal status for a create or update and returns
     * it, so the caller decides what counts as success. A DescribeStacks that is not 200 (the
     * stack does not exist) fails at once with the error body rather than polling the clock out;
     * ten seconds without a terminal status fails too.
     */
    public static StackState awaitTerminal(String stackName) {
        return awaitTerminal(stackName, null);
    }

    public static StackState awaitTerminal(String stackName, String authorization) {
        AtomicReference<StackState> last = new AtomicReference<>(new StackState(null, ""));
        try {
            return await("Stack " + stackName + " to reach a terminal status")
                    .atMost(TIMEOUT).pollDelay(Duration.ZERO).pollInterval(POLL).until(() -> {
                        last.set(describe(stackName, authorization));
                        return last.get();
                    }, state -> state.status() != null && TERMINAL.contains(state.status()));
        } catch (ConditionTimeoutException timeout) {
            return fail("Stack " + stackName + " reached no terminal status within ten seconds, last: " + last.get());
        }
    }

    /** One DescribeStacks; anything but 200 fails at once with the error body. */
    private static StackState describe(String stackName, String authorization) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName);
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        Response response = request.when().post("/");
        if (response.statusCode() != 200) {
            fail("DescribeStacks " + stackName + " answered " + response.statusCode() + ": " + response.asString());
        }
        XmlPath xml = response.xmlPath();
        String status = xml.getString("**.find { it.name() == 'StackStatus' }");
        String reason = xml.getString("**.find { it.name() == 'StackStatusReason' }");
        return new StackState(status == null || status.isEmpty() ? null : status, reason == null ? "" : reason);
    }

    /**
     * Waits until DescribeStacks reports {@code expectedStatus} and returns that state. Any other
     * terminal status fails at once with its reason, as do a DescribeStacks that is not 200 and ten
     * seconds without the expected status.
     */
    public static StackState awaitStatus(String stackName, String expectedStatus) {
        return awaitStatus(stackName, expectedStatus, null);
    }

    public static StackState awaitStatus(String stackName, String expectedStatus, String authorization) {
        return awaitStatus(stackName, expectedStatus, authorization, TIMEOUT);
    }

    /** Like {@link #awaitStatus(String, String)}, with a caller-supplied timeout. */
    public static StackState awaitStatusWithin(String stackName, String expectedStatus, Duration timeout) {
        return awaitStatus(stackName, expectedStatus, null, timeout);
    }

    /** Like {@link #awaitStatusWithin(String, String, Duration)}, signing each DescribeStacks with {@code authorization}. */
    public static StackState awaitStatusWithin(String stackName, String expectedStatus, String authorization,
                                               Duration timeout) {
        return awaitStatus(stackName, expectedStatus, authorization, timeout);
    }

    private static StackState awaitStatus(String stackName, String expectedStatus, String authorization,
                                          Duration limit) {
        AtomicReference<StackState> last = new AtomicReference<>(new StackState(null, ""));
        try {
            return await("Stack " + stackName + " to reach " + expectedStatus)
                    .atMost(limit).pollDelay(Duration.ZERO).pollInterval(POLL).until(() -> {
                        last.set(describe(stackName, authorization));
                        return last.get();
                    }, state -> hasExpectedStatus(stackName, expectedStatus, state));
        } catch (ConditionTimeoutException expired) {
            return fail("Stack " + stackName + " did not reach " + expectedStatus + " within "
                    + (TIMEOUT.equals(limit) ? "ten seconds" : limit) + ", last: " + last.get());
        }
    }

    /** SDK counterpart of {@link #awaitStatus(String, String)}, retaining the complete stack response. */
    public static Stack awaitStatus(CloudFormationClient client, String stackName, String expectedStatus) {
        DescribeStacksRequest request = DescribeStacksRequest.builder().stackName(stackName).build();
        return await("Stack " + stackName + " to reach " + expectedStatus)
                .atMost(TIMEOUT).pollDelay(Duration.ZERO).pollInterval(POLL)
                .until(() -> describeStack(client, request),
                        stack -> hasExpectedStatus(stackName, expectedStatus, stateOf(stack)));
    }

    private static StackState stateOf(Stack stack) {
        return new StackState(stack.stackStatusAsString(),
                stack.stackStatusReason() == null ? "" : stack.stackStatusReason());
    }

    /**
     * Waits for state that a stack operation's executor changes after the request was answered: reads
     * until {@code settled} accepts what was read, and returns it. The first read is immediate and the
     * rest are ten milliseconds apart, on the calling thread. A read or a check that throws ends the wait
     * at once; when {@code atMost} passes first the wait fails with {@code onTimeout} of the last read.
     */
    public static <T> T awaitState(Duration atMost, Callable<T> read, Predicate<T> settled,
                                   Function<T, String> onTimeout) {
        AtomicReference<T> last = new AtomicReference<>();
        if (!settledWithin(atMost, read, settled, last)) {
            fail(onTimeout.apply(last.get()));
        }
        return last.get();
    }

    /**
     * As {@link #awaitState}, but returns the last read when {@code atMost} passes without {@code settled}
     * accepting one, for a caller that asserts on what it gets.
     */
    public static <T> T lastStateWithin(Duration atMost, Callable<T> read, Predicate<T> settled) {
        AtomicReference<T> last = new AtomicReference<>();
        settledWithin(atMost, read, settled, last);
        return last.get();
    }

    private static <T> boolean settledWithin(Duration atMost, Callable<T> read, Predicate<T> settled,
                                             AtomicReference<T> last) {
        try {
            await().pollInSameThread().atMost(atMost).pollDelay(Duration.ZERO).pollInterval(POLL).until(() -> {
                last.set(read.call());
                return settled.test(last.get());
            });
            return true;
        } catch (ConditionTimeoutException timeout) {
            return false;
        }
    }

    /** Creates {@code stackName} from {@code template} through the SDK and waits for {@code expectedStatus}. */
    public static Stack createStack(CloudFormationClient client, String stackName, String template,
                                    String expectedStatus) {
        client.createStack(request -> request.stackName(stackName).templateBody(template));
        return awaitStatus(client, stackName, expectedStatus);
    }

    /** As above with {@code DisableValidation}, so that a taken name is refused as its resource is made. */
    public static Stack createStackUnvalidated(CloudFormationClient client, String stackName, String template,
                                               String expectedStatus) {
        client.createStack(request -> request.stackName(stackName).templateBody(template).disableValidation(true));
        return awaitStatus(client, stackName, expectedStatus);
    }

    /** Updates {@code stackName} to {@code template} through the SDK and waits for {@code expectedStatus}. */
    public static Stack updateStack(CloudFormationClient client, String stackName, String template,
                                    String expectedStatus) {
        client.updateStack(request -> request.stackName(stackName).templateBody(template));
        return awaitStatus(client, stackName, expectedStatus);
    }

    /** As above with {@code DisableValidation}, so that a taken name is refused as its resource is made. */
    public static Stack updateStackUnvalidated(CloudFormationClient client, String stackName, String template,
                                               String expectedStatus) {
        client.updateStack(request -> request.stackName(stackName).templateBody(template).disableValidation(true));
        return awaitStatus(client, stackName, expectedStatus);
    }

    /** As {@link #awaitTerminal(String)}, for a stack in the account and the Region of {@code client}. */
    public static Stack awaitTerminal(CloudFormationClient client, String stackName) {
        DescribeStacksRequest request = DescribeStacksRequest.builder().stackName(stackName).build();
        return await("Stack " + stackName + " to reach a terminal status")
                .atMost(TIMEOUT).pollDelay(Duration.ZERO).pollInterval(POLL)
                .until(() -> describeStack(client, request),
                        current -> TERMINAL.contains(current.stackStatusAsString()));
    }

    /** Waits for prior work, deletes through the SDK, and follows the retained stack id until deletion completes. */
    public static void deleteStack(CloudFormationClient client, String stackName) {
        Stack stack = awaitTerminal(client, stackName);
        if ("DELETE_COMPLETE".equals(stack.stackStatusAsString())) {
            return;
        }
        String stackId = stack.stackId();
        String token = UUID.randomUUID().toString();
        client.deleteStack(DeleteStackRequest.builder().stackName(stackId).clientRequestToken(token).build());
        awaitStatus(client, stackId, "DELETE_COMPLETE");
    }

    private static Stack describeStack(CloudFormationClient client, DescribeStacksRequest request) {
        List<Stack> stacks = client.describeStacks(request).stacks();
        if (stacks.isEmpty()) {
            fail("DescribeStacks " + request.stackName() + " returned no stacks");
        }
        return stacks.getFirst();
    }

    /** What the resource of {@link #failingResourceAfter} fails with. */
    public static final String FAILING_RESOURCE_REASON =
            "The specified launch template, with template ID lt-0123456789abcdef0, does not exist.";

    /**
     * A resource to append to a template's {@code Resources}, after the one named {@code logicalId}:
     * an instance that names a launch template that does not exist, so it fails once that resource
     * is done, and an update that changed it rolls back.
     */
    public static String failingResourceAfter(String logicalId) {
        return """
                ,
                  "Later": {"Type": "AWS::EC2::Instance", "DependsOn": "%s", "Properties": {"LaunchTemplate": {
                    "LaunchTemplateId": "lt-0123456789abcdef0", "Version": "1"}}}""".formatted(logicalId);
    }

    /** The stack's events that report {@code status} for the resource {@code physicalId} names, newest first. */
    public static List<StackEvent> resourceEvents(CloudFormationClient client, String stackName, String physicalId,
                                                  ResourceStatus status) {
        return client.describeStackEvents(r -> r.stackName(stackName)).stackEvents().stream()
                .filter(event -> physicalId.equals(event.physicalResourceId()) && event.resourceStatus() == status)
                .toList();
    }

    /** The value of {@code stack}'s output {@code key}; fails when the stack has no such output. */
    public static String output(Stack stack, String key) {
        return stack.outputs().stream().filter(output -> key.equals(output.outputKey())).findFirst()
                .orElseThrow(() -> new AssertionError(
                        "Stack " + stack.stackName() + " has no output " + key + ": " + stack.outputs()))
                .outputValue();
    }

    private static boolean hasExpectedStatus(String stackName, String expectedStatus, StackState state) {
        if (expectedStatus.equals(state.status())) {
            return true;
        }
        if (state.status() != null && TERMINAL.contains(state.status())) {
            fail("Stack " + stackName + " reached " + state.status() + " instead of " + expectedStatus
                    + ": " + state.reason());
        }
        return false;
    }

    /** What a stack's reason says of the refused {@code action}, which SNS and SQS write in a form of their own. */
    public static String refusalOf(String action) {
        return "is not authorized to perform: " + spelled(action);
    }

    /** {@code action} as the service it is of writes it where it refuses a request. */
    public static String spelled(String action) {
        return action.startsWith("sqs:") ? action.toLowerCase(Locale.ROOT)
                : action.startsWith("sns:") ? "SNS:" + action.substring("sns:".length()) : action;
    }

    /**
     * The reason on the first resource event that failed since the stack's last stack-level
     * CREATE_IN_PROGRESS or UPDATE_IN_PROGRESS. A delete that failed after it counts too, so the
     * reason of a refused DeleteStack is read here when nothing failed before it. The stack's own
     * reason only names the failed resource, as on AWS, so the failure's message is read here. Fails
     * when DescribeStackEvents is not 200 or no resource failed.
     */
    public static String failedResourceReason(String stackName) {
        return failedResourceReason(stackName, null);
    }

    public static String failedResourceReason(String stackName, String authorization) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackEvents")
            .formParam("StackName", stackName);
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        Response response = request.when().post("/");
        if (response.statusCode() != 200) {
            fail("DescribeStackEvents " + stackName + " answered " + response.statusCode() + ": " + response.asString());
        }
        List<Node> newestFirst = response.xmlPath().getList("**.findAll { it.name() == 'member' }", Node.class);
        String reason = null;
        for (Node event : newestFirst) {
            String status = text(event, "ResourceStatus");
            if (text(event, "StackName").equals(text(event, "LogicalResourceId"))
                    && text(event, "StackId").equals(text(event, "PhysicalResourceId"))) {
                if (OPERATION_STARTS.contains(status)) {
                    break;
                }
            } else if ("CREATE_FAILED".equals(status) || "UPDATE_FAILED".equals(status)
                    || "DELETE_FAILED".equals(status)) {
                reason = text(event, "ResourceStatusReason");
            }
        }
        if (reason == null) {
            fail("Stack " + stackName + " has no failed resource event in its latest operation: " + response.asString());
        }
        return reason;
    }

    private static String text(Node event, String name) {
        Node child = event.getNode(name);
        return child == null ? "" : child.value();
    }

    /**
     * Deletes the stack by name, waits for the name to disappear, and checks the retained stack by ID.
     * A {@code null} authorization sends all requests unsigned.
     */
    public static void deleteStackAndVerifyStatus(String stackName, String stackId, String authorization) {
        deleteStack(stackName, authorization);
        XmlPath retained = CfnRequests.describe(stackId, authorization);
        assertThat(retained.getString("DescribeStacksResponse.DescribeStacksResult.Stacks.member.StackStatus"),
                equalTo("DELETE_COMPLETE"));
    }

    public static void deleteStack(String stackName) {
        deleteStack(stackName, null);
    }

    public static void deleteStack(String stackName, String authorization) {
        deleteStack(stackName, authorization, Duration.ofSeconds(10));
    }

    /** Deletes in the caller's account and waits up to the specified duration for the stack name to disappear. */
    public static void deleteStack(String stackName, String authorization, Duration deadline) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteStack")
            .formParam("StackName", stackName);
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        request.when().post("/").then().statusCode(200);
        awaitStackDeleted(stackName, authorization, deadline);
    }

    /**
     * Sends ContinueUpdateRollback and checks it was accepted; the caller waits for the outcome.
     * {@code authorization} may be null, and each of {@code resourcesToSkip} is sent as a
     * ResourcesToSkip member.
     */
    public static void continueUpdateRollback(String stackName, String authorization, String... resourcesToSkip) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ContinueUpdateRollback")
            .formParam("StackName", stackName);
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        for (int i = 0; i < resourcesToSkip.length; i++) {
            request.formParam("ResourcesToSkip.member." + (i + 1), resourcesToSkip[i]);
        }
        request.when().post("/").then().statusCode(200);
    }

    /**
     * Waits until DescribeStacks reports ValidationError for this missing stack. Fails on
     * other errors, DELETE_FAILED or after ten seconds.
     */
    public static void awaitStackDeleted(String stackName) {
        awaitStackDeleted(stackName, null);
    }

    public static void awaitStackDeleted(String stackName, String authorization) {
        awaitStackDeleted(stackName, authorization, Duration.ofSeconds(10));
    }

    /** Like {@link #awaitStackDeleted(String, String)}, with a caller-supplied deadline. */
    public static void awaitStackDeleted(String stackName, String authorization, Duration deadline) {
        AtomicReference<String> lastResponse = new AtomicReference<>("No completed DescribeStacks response");
        Response response;
        try {
            response = await("DescribeStacks to stop resolving " + stackName)
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(50)).atMost(deadline)
                    .until(() -> {
                        RequestSpecification request = given()
                                .contentType("application/x-www-form-urlencoded")
                                .formParam("Action", "DescribeStacks")
                                .formParam("StackName", stackName);
                        if (authorization != null) {
                            request.header("Authorization", authorization);
                        }
                        Response probe = request.when().post("/");
                        lastResponse.set(probe.asString());
                        assertThat(probe.asString(), not(containsString("<StackStatus>DELETE_FAILED</StackStatus>")));
                        return probe;
                    }, probe -> probe.statusCode() != 200);
        } catch (ConditionTimeoutException timeout) {
            throw new AssertionError("Stack " + stackName + " was not deleted: " + lastResponse.get(), timeout);
        }
        response.then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message",
                        equalTo("Stack with id " + stackName + " does not exist"));
    }
}
