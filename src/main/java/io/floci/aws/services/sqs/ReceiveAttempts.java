package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.sqs.model.Message;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The receives from a FIFO queue in the last five minutes that named a {@code ReceiveRequestAttemptId}, so that a
 * client that lost the answer gets the same messages again. In memory alone, and guarded by its queue's lock.
 */
final class ReceiveAttempts {

    private static final Duration RETRYABLE = Duration.ofMinutes(5);

    /** By attempt ID, the oldest first. */
    private final Map<String, Attempt> attempts = new LinkedHashMap<>();

    /**
     * @param handles   the receipt handles the receive answered, by message ID, in the order of its answer
     * @param visibleAt when its messages are visible again, unless a request changes that
     */
    private record Attempt(Map<String, String> handles, Instant visibleAt, Instant retryableUntil) {
    }

    void add(String attemptId, List<Message> received, Instant now) {
        Map<String, String> handles = new LinkedHashMap<>();
        received.forEach(message -> handles.put(message.getMessageId(), message.getReceiptHandle()));
        attempts.remove(attemptId);
        attempts.put(attemptId, new Attempt(handles, received.getFirst().getVisibleAt(), now.plus(RETRYABLE)));
    }

    /**
     * The messages of the receive {@code attemptId} while they are in flight. None when there was no such receive or
     * its messages timed out: the request is then a receive like any other.
     *
     * @throws AwsException when one of the messages was deleted or its visibility was changed
     */
    List<Message> inFlight(String attemptId, Function<String, Message> messageById, Instant now) {
        Iterator<Attempt> oldest = attempts.values().iterator();
        while (oldest.hasNext() && !now.isBefore(oldest.next().retryableUntil())) {
            oldest.remove();
        }
        Attempt attempt = attempts.get(attemptId);
        if (attempt == null || !now.isBefore(attempt.visibleAt())) {
            attempts.remove(attemptId);
            return List.of();
        }
        List<Message> inFlight = new ArrayList<>();
        attempt.handles().forEach((messageId, handle) -> {
            Message message = messageById.apply(messageId);
            if (message == null || !handle.equals(message.getReceiptHandle())
                    || !attempt.visibleAt().equals(message.getVisibleAt())) {
                throw new AwsException("InvalidParameterValue", "Value " + attemptId
                        + " for parameter ReceiveRequestAttemptId is invalid. Reason: The receiveRequestAttemptId is"
                        + " not valid anymore since the receive call is not retryable.", 400);
            }
            inFlight.add(message);
        });
        return inFlight;
    }

    void extend(String attemptId, Instant visibleAt) {
        attempts.computeIfPresent(attemptId, (id, attempt) ->
                new Attempt(attempt.handles(), visibleAt, attempt.retryableUntil()));
    }

    /** Forgets the receive that answered {@code receiptHandle}, as if it had not been made. */
    void forget(String receiptHandle) {
        attempts.values().removeIf(attempt -> attempt.handles().containsValue(receiptHandle));
    }

    void clear() {
        attempts.clear();
    }
}
