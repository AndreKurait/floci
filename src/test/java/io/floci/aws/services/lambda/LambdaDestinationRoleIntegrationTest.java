package io.floci.aws.services.lambda;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.SqsTestQueue;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforced, Lambda sends a record to a destination or dead-letter target as the function's execution role:
 * the role needs the send action on the target, and for a target in another account the target's own policy has to
 * allow it as well. A record the role may not send is dropped, and nothing is raised to the caller. The poller's
 * and the executor's threads, as this test's, have no caller of their own.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaDestinationRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";
    private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(5);
    private static final StreamBatchFailures.DiscardedBatch BATCH = new StreamBatchFailures.DiscardedBatch(
            "DDBStreamBatchInfo", "shardId-000000000000", "s1", "s1",
            "2026-10-20T12:07:26Z", "2026-10-20T12:07:26Z", 1,
            "arn:aws:dynamodb:us-east-1:000000000000:table/t/stream/2026-08-01T00:00:00.000", () -> "{\"Records\":[]}");

    @Inject
    StreamBatchFailures failures;

    @Inject
    AsyncInvokeDestinationRouter router;

    @Inject
    LambdaService lambdaService;

    @Inject
    LambdaFunctionStore functions;

    @Inject
    IamService iam;

    @Inject
    SqsService sqsService;

    @Inject
    SnsService snsService;

    private final String name = "destination-role-" + UUID.randomUUID();
    private LambdaFunction function;

    @BeforeEach
    void createFunctionAndRole() {
        function = new LambdaFunction();
        function.setFunctionName(name);
        function.setFunctionArn("arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":function:" + name);
        function.setAccountId(ACCOUNT);
        function.setVersion("$LATEST");
        function.setRole(iam.createRole(name, "/", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                "Principal":{"Service":"lambda.amazonaws.com"}}]}""", null, 3600, null).getArn());
        functions.saveForAccount(ACCOUNT, REGION, function);
    }

    @AfterEach
    void remove() {
        functions.delete(REGION, name);
        iam.deleteRolePolicy(name, "Write");
        iam.deleteRole(name);
    }

    @Test
    void streamFailureToAQueueInTheSameAccountNeedsTheRoleToSendMessage() throws Exception {
        SqsTestQueue queue = SqsTestQueue.create(sqsService, ACCOUNT, REGION, "esm-failures-");
        allow("sqs:ReceiveMessage");

        boolean refused = failures.sendToOnFailureDestination(mappingTo(queue.arn()), function.getRole(), BATCH,
                new InvokeResult(), 1, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED);

        assertFalse(refused);
        assertTrue(queue.receive().isEmpty());

        allow("sqs:SendMessage");
        boolean sent = failures.sendToOnFailureDestination(mappingTo(queue.arn()), function.getRole(), BATCH,
                new InvokeResult(), 1, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED);

        assertTrue(sent);
        assertEquals("RetryAttemptsExhausted",
                queue.awaitJson(DELIVERY_TIMEOUT).at("/requestContext/condition").asString());
    }

    @Test
    void streamFailureToAQueueInAnotherAccountNeedsTheQueuesPolicyToo() throws Exception {
        SqsTestQueue queue = SqsTestQueue.create(sqsService, OTHER_ACCOUNT, REGION, "esm-failures-");
        allow("sqs:SendMessage");

        boolean withoutPolicy = failures.sendToOnFailureDestination(mappingTo(queue.arn()), function.getRole(), BATCH,
                new InvokeResult(), 1, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED);

        assertFalse(withoutPolicy);
        assertTrue(queue.receive().isEmpty());

        queue.addPermission("allow-the-function-account", ACCOUNT, "SendMessage");
        boolean withPolicy = failures.sendToOnFailureDestination(mappingTo(queue.arn()), function.getRole(), BATCH,
                new InvokeResult(), 1, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED);

        assertTrue(withPolicy);
        assertEquals("RetryAttemptsExhausted",
                queue.awaitJson(DELIVERY_TIMEOUT).at("/requestContext/condition").asString());
    }

    @Test
    void streamFailureToAQueueInAnotherAccountThatAllowsItStillNeedsTheRoleToSendMessage() {
        SqsTestQueue queue = SqsTestQueue.create(sqsService, OTHER_ACCOUNT, REGION, "esm-failures-");
        queue.addPermission("allow-the-function-account", ACCOUNT, "SendMessage");
        allow("sqs:ReceiveMessage");

        boolean sent = failures.sendToOnFailureDestination(mappingTo(queue.arn()), function.getRole(), BATCH,
                new InvokeResult(), 1, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED);

        assertFalse(sent);
        assertTrue(queue.receive().isEmpty());
    }

    @Test
    void streamFailureToATopicNeedsTheRoleToPublishAndAnotherAccountsTopicItsPolicy() {
        String sameAccount = createTopic(ACCOUNT);
        String otherAccount = createTopic(OTHER_ACCOUNT);
        allow("sns:Subscribe");

        assertFalse(failures.sendToOnFailureDestination(mappingTo(sameAccount), function.getRole(), BATCH,
                new InvokeResult(), 1, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED));

        allow("sns:Publish");

        assertTrue(failures.sendToOnFailureDestination(mappingTo(sameAccount), function.getRole(), BATCH,
                new InvokeResult(), 1, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED));
        assertFalse(failures.sendToOnFailureDestination(mappingTo(otherAccount), function.getRole(), BATCH,
                new InvokeResult(), 1, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED));

        RequestScopes.runAs(OTHER_ACCOUNT, () -> snsService.addPermission(otherAccount, "allow-the-function-account",
                List.of(ACCOUNT), List.of("Publish"), REGION));

        assertTrue(failures.sendToOnFailureDestination(mappingTo(otherAccount), function.getRole(), BATCH,
                new InvokeResult(), 1, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED));
    }

    @Test
    void deadLetterQueueInTheSameAccountNeedsTheRoleToSendMessage() throws Exception {
        SqsTestQueue queue = SqsTestQueue.create(sqsService, ACCOUNT, REGION, "dead-letter-");
        function.setDeadLetterTargetArn(queue.arn());
        allow("sqs:ReceiveMessage");

        router.route(function, request(), failure(), 0);

        assertTrue(queue.receive().isEmpty());

        allow("sqs:SendMessage");
        router.route(function, request(), failure(), 0);

        assertEquals("BANK-PawnShop", queue.awaitJson(DELIVERY_TIMEOUT).path("bankId").asString());
    }

    @Test
    void deadLetterQueueInAnotherAccountNeedsTheQueuesPolicyToo() throws Exception {
        SqsTestQueue queue = SqsTestQueue.create(sqsService, OTHER_ACCOUNT, REGION, "dead-letter-");
        function.setDeadLetterTargetArn(queue.arn());
        allow("sqs:SendMessage");

        router.route(function, request(), failure(), 0);

        assertTrue(queue.receive().isEmpty());

        queue.addPermission("allow-the-function-account", ACCOUNT, "SendMessage");
        router.route(function, request(), failure(), 0);

        assertEquals("BANK-PawnShop", queue.awaitJson(DELIVERY_TIMEOUT).path("bankId").asString());
    }

    @Test
    void onFailureQueueInAnotherAccountNeedsTheRoleAndTheQueuesPolicy() throws Exception {
        SqsTestQueue queue = SqsTestQueue.create(sqsService, OTHER_ACCOUNT, REGION, "on-failure-");
        queue.addPermission("allow-the-function-account", ACCOUNT, "SendMessage");
        allow("sqs:SendMessage");
        lambdaService.putEventInvokeConfig(REGION, name, null, Map.of(
                "DestinationConfig", Map.of("OnFailure", Map.of("Destination", queue.arn()))));
        queue.setPolicy("");

        router.route(function, request(), failure(), 0);

        assertTrue(queue.receive().isEmpty());

        queue.addPermission("allow-the-function-account", ACCOUNT, "SendMessage");
        router.route(function, request(), failure(), 0);

        assertEquals("RetriesExhausted",
                queue.awaitJson(DELIVERY_TIMEOUT).at("/requestContext/condition").asString());
    }

    /** Floci finds the queue by the account, Region and name an ARN gives or leaves out, whatever its partition. */
    @ParameterizedTest
    @CsvSource({"arn:aws:, arn:aws-cn:", ":us-east-1:, ::"})
    void aDenyOfTheQueueHoldsHoweverTheTargetSpellsItsArn(String part, String spelled) {
        SqsTestQueue queue = SqsTestQueue.create(sqsService, ACCOUNT, REGION, "denied-");
        String target = queue.arn().replace(part, spelled);
        function.setDeadLetterTargetArn(target);
        iam.putRolePolicy(name, "Write", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"},
                {"Effect":"Deny","Action":"sqs:SendMessage","Resource":"%s"}]}""".formatted(queue.arn()));

        router.route(function, request(), failure(), 0);
        boolean sent = failures.sendToOnFailureDestination(mappingTo(target), function.getRole(), BATCH,
                new InvokeResult(), 1, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED);

        assertFalse(sent);
        assertTrue(queue.receive().isEmpty());
    }

    @Test
    void onSuccessQueueWhoseSendTheRoleMayNotMakeDropsTheRecordWithoutRaising() {
        SqsTestQueue queue = SqsTestQueue.create(sqsService, ACCOUNT, REGION, "on-success-");
        allow("sqs:SendMessage");
        lambdaService.putEventInvokeConfig(REGION, name, null, Map.of(
                "DestinationConfig", Map.of("OnSuccess", Map.of("Destination", queue.arn()))));
        allow("sqs:ReceiveMessage");

        router.route(function, request(), new InvokeResult(200, null, "{}".getBytes(), null, "req-1"), 0);

        assertTrue(queue.receive().isEmpty());
    }

    private String createTopic(String account) {
        return RequestScopes.callAs(account, () -> snsService.createTopic(
                "destination-role-" + UUID.randomUUID().toString().substring(0, 8), Map.of(), null, REGION)
                .getTopicArn());
    }

    private void allow(String action) {
        iam.putRolePolicy(name, "Write", """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"%s","Resource":"*"}]}""".formatted(action));
    }

    private EventSourceMapping mappingTo(String destinationArn) {
        EventSourceMapping mapping = new EventSourceMapping();
        mapping.setUuid("esm-1");
        mapping.setAccountId(ACCOUNT);
        mapping.setRegion(REGION);
        mapping.setFunctionName(name);
        mapping.setEventSourceArn(BATCH.streamArn());
        EventSourceMapping.OnFailure onFailure = new EventSourceMapping.OnFailure();
        onFailure.setDestination(destinationArn);
        EventSourceMapping.DestinationConfig destinations = new EventSourceMapping.DestinationConfig();
        destinations.setOnFailure(onFailure);
        mapping.setDestinationConfig(destinations);
        return mapping;
    }

    private static byte[] request() {
        return "{\"bankId\":\"BANK-PawnShop\",\"amount\":100000}".getBytes();
    }

    private static InvokeResult failure() {
        return new InvokeResult(200, "Unhandled", "{\"errorMessage\":\"always fails\"}".getBytes(), null, "req-1");
    }
}
