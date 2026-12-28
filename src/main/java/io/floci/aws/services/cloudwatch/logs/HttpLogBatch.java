package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The log events of one request to an HTTP ingestion endpoint of CloudWatch Logs, within the limits its page gives:
 * at most 10,000 events, none longer than {@code maxEventBytes}, and with the 26 bytes CloudWatch Logs counts for each
 * event no more than {@code maxBytes} in all. A request over one of them is refused as a whole, before it stores
 * anything.
 */
final class HttpLogBatch {

    private static final int MAX_EVENTS = 10_000;
    private static final int EVENT_OVERHEAD = 26;

    private final int maxEventBytes;
    private final long maxBytes;
    private final List<Map<String, Object>> events = new ArrayList<>();
    private long bytes;

    HttpLogBatch(int maxEventBytes, long maxBytes) {
        this.maxEventBytes = maxEventBytes;
        this.maxBytes = maxBytes;
    }

    /** @throws AwsException where the event takes the request over a limit */
    void add(long timestamp, String message) {
        int length = message.getBytes(StandardCharsets.UTF_8).length;
        if (length > maxEventBytes) {
            throw invalid("Log event too large: " + length + " bytes exceeds limit of " + maxEventBytes);
        }
        if (events.size() == MAX_EVENTS) {
            throw invalid("A request has at most " + MAX_EVENTS + " log events.");
        }
        bytes += length + EVENT_OVERHEAD;
        if (bytes > maxBytes) {
            throw tooLarge(maxBytes);
        }
        events.add(Map.of("timestamp", timestamp, "message", message));
    }

    /** The events in the order the request gives them. */
    List<Map<String, Object>> events() {
        return List.copyOf(events);
    }

    static AwsException tooLarge(long maxBytes) {
        return invalid("Request exceeds maximum size of " + maxBytes + " bytes.");
    }

    static AwsException invalid(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }
}
