package io.floci.aws.services.sqs;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static io.floci.aws.testing.SqsRedrivePolicies.permissionRefusal;
import static io.floci.aws.testing.SqsRedrivePolicies.storedRedrivePolicy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A dead-letter queue's RedriveAllowPolicy says which queues may name it. The answers are the ones AWS gives. */
class SqsRedrivePermissionTest {

    private static final String REGION = "us-west-2";
    private static final String ACCOUNT = "000000000000";

    private final InMemoryStorage<String, Queue> queues = new InMemoryStorage<>();
    private final SqsService sqs = new SqsService(queues, new InMemoryStorage<>(), new InMemoryStorage<>(), 30, 1048576,
            "http://floci.test:4566", new RegionResolver(REGION, ACCOUNT));
    private final String deadLetterUrl = sqs.createQueue("dead-letters", null, REGION).getQueueUrl();
    private final String allowedUrl = sqs.createQueue("allowed", null, REGION).getQueueUrl();
    private final String otherUrl = sqs.createQueue("other", null, REGION).getQueueUrl();
    private final String redrivePolicy = storedRedrivePolicy(arn("dead-letters"), 2);

    @Test
    void onlyAQueueThePolicyNamesMayUseTheDeadLetterQueue() {
        allow("{\"redrivePermission\":\"byQueue\",\"sourceQueueArns\":[\"" + arn("allowed") + "\"]}");

        redrive(allowedUrl);
        assertRedriveRefused(otherUrl);

        assertEquals(redrivePolicy, attribute(allowedUrl, "RedrivePolicy"));
        assertNull(attribute(otherUrl, "RedrivePolicy"));
    }

    @Test
    void denyAllRefusesNewSourcesAndLeavesTheOnesThereAre() {
        redrive(allowedUrl);
        allow("{\"redrivePermission\":\"denyAll\"}");

        assertRedriveRefused(otherUrl);
        assertEquals(redrivePolicy, attribute(allowedUrl, "RedrivePolicy"));

        allow("{\"redrivePermission\":\"allowAll\"}");
        redrive(otherUrl);
        assertEquals(redrivePolicy, attribute(otherUrl, "RedrivePolicy"));
    }

    @Test
    void aQueueIsNotCreatedWithADeadLetterQueueThatRefusesIt() {
        allow("{\"redrivePermission\":\"denyAll\"}");

        assertRefused("InvalidParameterValue", permissionRefusal(arn("dead-letters"), 2),
                () -> sqs.createQueue("created", Map.of("RedrivePolicy", redrivePolicy), REGION));
        assertFalse(sqs.hasQueue("created", REGION));

        allow("{\"redrivePermission\":\"byQueue\",\"sourceQueueArns\":[\"" + arn("created") + "\"]}");
        sqs.createQueue("created", Map.of("RedrivePolicy", redrivePolicy), REGION);
        assertEquals(List.of(url("created")), sqs.listDeadLetterSourceQueues(deadLetterUrl, REGION));
    }

    @Test
    void anEmptyValueRemovesThePolicy() {
        allow("{\"redrivePermission\":\"denyAll\"}");
        allow("");

        redrive(otherUrl);
        assertNull(attribute(deadLetterUrl, "RedriveAllowPolicy"));
    }

    /** An earlier version stored any value. One that names no permission lets no further queue in. */
    @Test
    void aStoredPolicyThatCannotBeReadAllowsNoQueue() {
        Queue stored = queues.scan(key -> key.endsWith("/dead-letters")).getFirst();
        stored.getAttributes().put("RedriveAllowPolicy", "{\"redrivePermission\":\"DenyAll\"}");

        assertRedriveRefused(otherUrl);
    }

    /** The dead-letter queue is asked at each move, so a source it lets in no more keeps its messages. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"redrivePermission\":\"denyAll\"}", "{\"redrivePermission\":\"byQueue\","
            + "\"sourceQueueArns\":[\"arn:aws:sqs:us-west-2:000000000000:other\"]}"})
    void aSourceTheDeadLetterQueueLetsInNoMoreKeepsItsMessages(String policy) {
        redrive(allowedUrl);
        sqs.sendMessage(allowedUrl, "stuck", 0, REGION);
        allow(policy);

        for (int receive = 0; receive < 4; receive++) {
            assertEquals(List.of("stuck"), receive(allowedUrl));
        }
        assertEquals(List.of(), receive(deadLetterUrl));

        allow("{\"redrivePermission\":\"byQueue\",\"sourceQueueArns\":[\"" + arn("allowed") + "\"]}");
        assertEquals(List.of(), receive(allowedUrl));
        assertEquals(List.of("stuck"), receive(deadLetterUrl));
    }

    @Test
    void aStoredPolicyThatCannotBeReadStillTakesTheMessagesOfAQueueThatUsesTheDeadLetterQueue() {
        redrive(allowedUrl);
        sqs.sendMessage(allowedUrl, "stuck", 0, REGION);
        Queue stored = queues.scan(key -> key.endsWith("/dead-letters")).getFirst();
        stored.getAttributes().put("RedriveAllowPolicy", "{\"redrivePermission\":\"DenyAll\"}");

        assertEquals(List.of("stuck"), receive(allowedUrl));
        assertEquals(List.of("stuck"), receive(allowedUrl));
        assertEquals(List.of(), receive(allowedUrl));
        assertEquals(List.of("stuck"), receive(deadLetterUrl));
    }

    /** A stack update that failed puts back what the source queue had, whatever the dead-letter queue says by now. */
    @Test
    void puttingBackAPolicyDoesNotAskTheDeadLetterQueueAgain() {
        allow("{\"redrivePermission\":\"denyAll\"}");

        sqs.restoreQueueAttributes(otherUrl, Map.of("RedrivePolicy", redrivePolicy), REGION);

        assertEquals(redrivePolicy, attribute(otherUrl, "RedrivePolicy"));
    }

    /** The stable template of a stack can name another dead-letter queue by now, so that one is asked. */
    @Test
    void aStackThatGoesBackAsksTheDeadLetterQueueAgain() {
        allow("{\"redrivePermission\":\"denyAll\"}");

        assertRefused("InvalidParameterValue", permissionRefusal(arn("dead-letters"), 2),
                () -> sqs.setFormerQueueAttributes(otherUrl, Map.of("RedrivePolicy", redrivePolicy), REGION));
        assertRefused("InvalidParameterValue", permissionRefusal(arn("dead-letters"), 2),
                () -> sqs.recreateQueue("created", Map.of("RedrivePolicy", redrivePolicy), null, REGION));

        assertNull(attribute(otherUrl, "RedrivePolicy"));
        assertFalse(sqs.hasQueue("created", REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-json", "{}", "[]", "{\"redrivePermission\":\"ALLOWALL\"}"})
    void aPolicyWithoutAPermissionIsRefused(String policy) {
        assertRefused("InvalidAttributeValue", "Invalid value for the parameter RedriveAllowPolicy. Reason: "
                + "Amazon SQS can't create the redrive allow policy, as it\u2019s in an unsupported format.",
                () -> allow(policy));
        assertNull(attribute(deadLetterUrl, "RedriveAllowPolicy"));
    }

    @Test
    void theSourceQueuesHaveToFitThePermission() {
        String none = "{\"redrivePermission\":\"byQueue\",\"sourceQueueArns\":[]}";
        assertPolicyRefused(none, "When you specify the byQueue permission type, you must also specify one or more "
                + "sourceQueueArns values.");

        String allowAll = "{\"redrivePermission\":\"allowAll\",\"sourceQueueArns\":[\"" + arn("allowed") + "\"]}";
        assertPolicyRefused(allowAll,
                "To specify one or more source queue ARNs, you must set redrivePermission to byQueue.");

        assertPolicyRefused(byQueue(11), "The maximum number of source queue ARNs you can specify is 10.");
        allow(byQueue(10));
        assertEquals(byQueue(10), attribute(deadLetterUrl, "RedriveAllowPolicy"));
    }

    private void assertPolicyRefused(String policy, String reason) {
        assertRefused("InvalidParameterValue", "Value " + policy + " for parameter RedriveAllowPolicy is invalid. "
                + "Reason: Amazon SQS can't create the redrive allow policy. " + reason, () -> allow(policy));
    }

    private static String byQueue(int sources) {
        return "{\"redrivePermission\":\"byQueue\",\"sourceQueueArns\":[" + IntStream.range(0, sources)
                .mapToObj(i -> "\"" + arn("source-" + i) + "\"").collect(Collectors.joining(",")) + "]}";
    }

    private void assertRedriveRefused(String sourceUrl) {
        assertRefused("InvalidParameterValue", permissionRefusal(arn("dead-letters"), 2), () -> redrive(sourceUrl));
    }

    private void redrive(String sourceUrl) {
        sqs.setQueueAttributes(sourceUrl, Map.of("RedrivePolicy", redrivePolicy), REGION);
    }

    /** The bodies of what one receive returns, which the next may return again. */
    private List<String> receive(String queueUrl) {
        return sqs.receiveMessage(queueUrl, 10, 0, 0, REGION).stream().map(Message::getBody).toList();
    }

    private void allow(String policy) {
        sqs.setQueueAttributes(deadLetterUrl, Map.of("RedriveAllowPolicy", policy), REGION);
    }

    private String attribute(String queueUrl, String name) {
        return sqs.getQueueAttributes(queueUrl, List.of(name), REGION).get(name);
    }

    private static String url(String name) {
        return "http://floci.test:4566/" + ACCOUNT + "/" + name;
    }

    private static String arn(String name) {
        return "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + name;
    }
}
