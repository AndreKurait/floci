package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.sqs.GuardedMessageQueue.HandleResult;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A receive from a FIFO queue that is retried with its ReceiveRequestAttemptId, as AWS's recordings show it. */
class ReceiveAttemptsTest {

    private static final String NOT_RETRYABLE = "Value try-1 for parameter ReceiveRequestAttemptId is invalid. Reason: "
            + "The receiveRequestAttemptId is not valid anymore since the receive call is not retryable.";

    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-29T12:00:00Z"));
    private final GuardedMessageQueue queue =
            new GuardedMessageQueue(List.of(), null, null, ReceiptHandle.DEFAULT_SECRET, clock);

    @BeforeEach
    void sendThree() {
        for (String body : List.of("m0", "m1", "m2")) {
            Message message = new Message(body, clock.instant());
            message.setMessageGroupId("g");
            queue.addMessage(message);
        }
    }

    @Test
    void aRetryGetsTheSameMessagesAndCountsNoReceive() {
        List<Message> first = receive("try-1", 60);
        List<String> handles = first.stream().map(Message::getReceiptHandle).toList();

        List<Message> again = receive("try-1", 60);

        assertEquals(List.of("m0", "m1"), bodies(again));
        assertEquals(handles, again.stream().map(Message::getReceiptHandle).toList());
        assertEquals(List.of(1, 1), again.stream().map(Message::getReceiveCount).toList());
        assertEquals(List.of(), receive("try-2", 60));
        assertEquals(List.of(), receive(null, 60));
    }

    @Test
    void aRetryStartsTheVisibilityTimeoutAnew() {
        receive("try-1", 20);
        clock.advance(Duration.ofSeconds(12));
        receive("try-1", 20);
        clock.advance(Duration.ofSeconds(19));
        assertEquals(List.of("m0", "m1"), bodies(receive("try-1", 20)), "a second retry");
        clock.advance(Duration.ofSeconds(19));
        assertEquals(List.of(), receive("try-2", 20));

        clock.advance(Duration.ofSeconds(1));

        List<Message> next = receive("try-1", 20);
        assertEquals(List.of("m0", "m1"), bodies(next));
        assertEquals(List.of(2, 2), next.stream().map(Message::getReceiveCount).toList(), "a receive of its own");
    }

    @Test
    void aDeletedMessageEndsTheRetries() {
        Message deleted = receive("try-1", 60).getFirst();
        assertEquals(HandleResult.APPLIED, queue.removeByReceiptHandle(handle(deleted), true).result());

        assertNotRetryable();
        assertNotRetryable();
        assertEquals(List.of(), receive("try-2", 60), "the refusal releases nothing");

        clock.advance(Duration.ofSeconds(60));
        assertEquals(List.of("m1", "m2"), bodies(receive("try-1", 60)));
    }

    @Test
    void aChangedVisibilityEndsTheRetries() {
        List<Message> received = receive("try-1", 60);
        assertEquals(HandleResult.APPLIED, queue.changeVisibility(handle(received.getLast()), 45, true));

        assertNotRetryable();
    }

    @Test
    void anotherReceiveOfAReleasedMessageEndsTheRetries() {
        for (Message message : receive("try-1", 60)) {
            queue.changeVisibility(handle(message), 0, true);
        }
        assertEquals(List.of("m0", "m1"), bodies(receive("try-2", 60)));

        assertNotRetryable();
    }

    @Test
    void afterFiveMinutesTheIdStandsForANewReceive() {
        receive("try-1", 3600);
        clock.advance(Duration.ofMinutes(5).minusSeconds(1));
        assertEquals(List.of("m0", "m1"), bodies(receive("try-1", 3600)));

        clock.advance(Duration.ofSeconds(1));

        assertEquals(List.of(), receive("try-1", 3600));
    }

    @Test
    void messagesPutBackAreNoReceive() {
        for (Message message : receive("try-1", 60)) {
            assertEquals(HandleResult.APPLIED, queue.putBack(handle(message)));
        }

        List<Message> next = receive("try-1", 60);

        assertEquals(List.of("m0", "m1"), bodies(next));
        assertEquals(List.of(1, 1), next.stream().map(Message::getReceiveCount).toList());
    }

    @Test
    void aPurgeEndsTheAttemptsToo() {
        receive("try-1", 60);
        queue.purge();

        assertEquals(List.of(), receive("try-1", 60));
    }

    private void assertNotRetryable() {
        assertRefused("InvalidParameterValue", NOT_RETRYABLE, () -> receive("try-1", 60));
    }

    private List<Message> receive(String attemptId, int visibilityTimeout) throws AwsException {
        return queue.claimVisibleMessages(2, visibilityTimeout, true, -1, null, attemptId).claimed();
    }

    private static List<String> bodies(List<Message> messages) {
        return messages.stream().map(Message::getBody).toList();
    }

    private static ReceiptHandle handle(Message message) {
        return ReceiptHandle.parse(message.getReceiptHandle());
    }
}
