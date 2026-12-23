package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.EventSourceMapping.ShardWindow;
import io.floci.aws.services.lambda.model.InvokeResult;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.ToLongFunction;

/**
 * The rules of {@code TumblingWindowInSeconds} that the Kinesis and the DynamoDB Streams poller share: which window a
 * record is in, when a window is over, and what a windowed event and its response carry.
 *
 * <p>The window a shard is in is kept in the mapping next to the shard's checkpoint and saved with it, so a retried
 * batch gets the state its first attempt got, and an aggregation goes on after a restart.
 */
final class TumblingWindows {

    /** "Your state can be a maximum of 1 MB for each shard. If it exceeds that size, Lambda terminates the window early." */
    static final int MAX_STATE_BYTES = 1024 * 1024;

    private static final String EMPTY_STATE = "{}";

    private TumblingWindows() {
    }

    static boolean configured(EventSourceMapping esm) {
        return esm.getTumblingWindowInSeconds() != null && esm.getTumblingWindowInSeconds() > 0;
    }

    /** The window of a record written at {@code recordMillis}, before the function has returned a state for it. */
    static ShardWindow startingWith(EventSourceMapping esm, long recordMillis) {
        long length = lengthMillis(esm);
        long start = Math.floorDiv(recordMillis, length) * length;
        return new ShardWindow(start, start + length, EMPTY_STATE, false);
    }

    /**
     * The window the shard is in, if it is in one. An update that changed the length of the windows, or switched them
     * off, leaves one of another length behind: it is forgotten.
     */
    static Optional<ShardWindow> current(EventSourceMapping esm, String shardId) {
        ShardWindow window = esm.getShardWindows().get(shardId);
        if (window == null) {
            return Optional.empty();
        }
        if (!configured(esm) || window.getEndMillis() - window.getStartMillis() != lengthMillis(esm)) {
            esm.getShardWindows().remove(shardId);
            return Optional.empty();
        }
        return Optional.of(window);
    }

    /**
     * Whether the function is due its final invocation for {@code window}. The shard was read at {@code readAt} and
     * {@code next} is when its next record was written, empty when it had none. A shard that had none is given
     * {@code graceMillis} past the end of the window, for a record stamped but not yet stored at that moment.
     */
    static boolean isOver(ShardWindow window, OptionalLong next, boolean shardEnded, long readAt, long graceMillis) {
        if (window.isTerminatedEarly()) {
            return true;
        }
        if (next.isPresent()) {
            return next.getAsLong() >= window.getEndMillis();
        }
        return shardEnded || readAt >= window.getEndMillis() + graceMillis;
    }

    /** The records before the first one of a later window. */
    static <R> List<R> recordsOf(ShardWindow window, List<R> records, ToLongFunction<R> writtenAt) {
        int end = 0;
        while (end < records.size() && writtenAt.applyAsLong(records.get(end)) < window.getEndMillis()) {
            end++;
        }
        return records.subList(0, end);
    }

    /** The {@code state} the function returned as an object, or empty when its response has none. */
    static Optional<String> returnedState(ObjectMapper objectMapper, InvokeResult result) {
        byte[] payload = result.getPayload();
        if (payload == null || payload.length == 0) {
            return Optional.empty();
        }
        try {
            JsonNode response = objectMapper.readTree(payload);
            JsonNode state = response == null ? null : response.get("state");
            return state == null || !state.isObject()
                    ? Optional.empty() : Optional.of(objectMapper.writeValueAsString(state));
        } catch (JacksonException e) {
            return Optional.empty();
        }
    }

    static ShardWindow withState(ShardWindow window, String state) {
        return new ShardWindow(window.getStartMillis(), window.getEndMillis(), state,
                state.getBytes(StandardCharsets.UTF_8).length > MAX_STATE_BYTES);
    }

    /** Adds what a windowed event has beside its {@code Records}. */
    static void describe(ObjectMapper objectMapper, ObjectNode event, ShardWindow window, String shardId,
                         String eventSourceArn, boolean finalInvoke) {
        ObjectNode bounds = event.putObject("window");
        bounds.put("start", timestamp(window.getStartMillis()));
        bounds.put("end", timestamp(window.getEndMillis()));
        event.set("state", objectMapper.readTree(window.getState()));
        event.put("shardId", shardId);
        event.put("eventSourceARN", eventSourceArn);
        event.put("isFinalInvokeForWindow", finalInvoke);
        event.put("isWindowTerminatedEarly", finalInvoke && window.isTerminatedEarly());
    }

    private static String timestamp(long millis) {
        return DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(millis));
    }

    private static long lengthMillis(EventSourceMapping esm) {
        return esm.getTumblingWindowInSeconds() * 1_000L;
    }
}
