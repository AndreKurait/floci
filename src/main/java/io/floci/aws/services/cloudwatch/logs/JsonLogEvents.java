package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.JsonNodeFeature;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;

/**
 * Reads the log events of the JSON formats CloudWatch Logs' HTTP ingestion endpoints take, each as its page of the user
 * guide gives it. What a page has skipped adds no event, and an event without a time the format reads is of
 * {@code now}. The pages don't say what of an object is stored: it is all of it, with every field it was sent with.
 */
final class JsonLogEvents {

    /** Reads one value and leaves what follows it, with each number as it is written. */
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .build();
    /** A line "contains exactly one JSON value". */
    private static final ObjectMapper LINE = MAPPER.rebuild()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    /** The digits of a number of milliseconds a {@code long} always holds. */
    private static final int MILLISECOND_DIGITS = 18;

    private JsonLogEvents() {
    }

    /**
     * The HLC format of {@code /services/collector/event}: an object with an {@code event}, an array of them, or
     * several without an array around them, each with an optional {@code time} in seconds. An object whose
     * {@code event} is an array of such objects, as the page's request body is, gives each of them.
     */
    static void collector(byte[] body, long now, HttpLogBatch batch) {
        try (JsonParser parser = MAPPER.createParser(body)) {
            boolean empty = true;
            while (parser.nextToken() != null) {
                empty = false;
                JsonNode value = MAPPER.readTree(parser);
                if (value.isArray()) {
                    value.forEach(element -> collected(element, now, batch));
                } else {
                    collected(value, now, batch);
                }
            }
            if (empty) {
                throw HttpLogBatch.invalid("The request body is empty.");
            }
        } catch (JacksonException e) {
            throw unreadable();
        }
    }

    private static void collected(JsonNode value, long now, HttpLogBatch batch) {
        JsonNode event = value.isObject() ? value.get("event") : null;
        if (event == null) {
            return;
        }
        if (event.isArray() && !event.isEmpty()
                && event.valueStream().allMatch(element -> element.isObject() && element.has("event"))) {
            event.forEach(element -> collected(element, now, batch));
            return;
        }
        JsonNode time = value.path("time");
        batch.add(milliseconds(time.isString() ? time.stringValue("") : time.isNumber() ? time.asString() : "", 3,
                now), MAPPER.writeValueAsString(value));
    }

    /**
     * The NDJSON format of {@code /ingest/bulk}: a JSON value a line, an array for each of its elements. A line that is
     * no JSON is skipped, unless every line is.
     */
    static void lines(byte[] body, long now, HttpLogBatch batch) {
        int read = 0;
        int invalid = 0;
        for (String line : new String(body, StandardCharsets.UTF_8).split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            read++;
            JsonNode value;
            try {
                value = LINE.readTree(line);
            } catch (JacksonException e) {
                invalid++;
                continue;
            }
            if (value.isArray()) {
                value.forEach(element -> timestamped(element, now, batch));
            } else {
                timestamped(value, now, batch);
            }
        }
        if (read > 0 && read == invalid) {
            throw HttpLogBatch.invalid("All events were invalid");
        }
    }

    /**
     * The structured JSON of {@code /ingest/json}: an object, or an array whose objects are the events. Anything else
     * is skipped, and so is what follows the first value: "Only first object parsed".
     */
    static void structured(byte[] body, long now, HttpLogBatch batch) {
        try (JsonParser parser = MAPPER.createParser(body)) {
            if (parser.nextToken() == null) {
                throw HttpLogBatch.invalid("The request body is empty.");
            }
            JsonNode value = MAPPER.readTree(parser);
            if (value.isArray()) {
                value.valueStream().filter(JsonNode::isObject).forEach(element -> timestamped(element, now, batch));
            } else if (value.isObject()) {
                timestamped(value, now, batch);
            }
        } catch (JacksonException e) {
            throw unreadable();
        }
    }

    /** Adds {@code value} as an event of the milliseconds its {@code timestamp} gives; a string is its own message. */
    private static void timestamped(JsonNode value, long now, HttpLogBatch batch) {
        JsonNode timestamp = value.path("timestamp");
        batch.add(milliseconds(timestamp.isNumber() ? timestamp.asString() : "", 0, now),
                value.isString() ? value.stringValue("") : MAPPER.writeValueAsString(value));
    }

    /** The time {@code text} gives in units of {@code 10^digits} milliseconds, or {@code now} where it gives none. */
    private static long milliseconds(String text, int digits, long now) {
        BigDecimal time;
        try {
            time = new BigDecimal(text.trim()).movePointRight(digits);
        } catch (NumberFormatException | ArithmeticException e) {
            return now;
        }
        // Read by its size first: the digits of 1e999999999 are not to be written out.
        boolean readable = time.signum() >= 0 && (long) time.precision() - time.scale() <= MILLISECOND_DIGITS;
        return readable ? time.longValue() : now;
    }

    private static RuntimeException unreadable() {
        return HttpLogBatch.invalid("The request body is not valid JSON.");
    }
}
