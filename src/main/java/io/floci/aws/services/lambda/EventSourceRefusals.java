package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * What CreateEventSourceMapping answers a function whose execution role may not make the request Lambda makes first
 * for an Amazon MQ broker, an Amazon MSK cluster or an Amazon DocumentDB cluster, as AWS's own fidelity checks recorded
 * it: {@code lambda/event-source-refusals.json}, which {@code tools/aws/fetch_lambda_source_refusals.py} vendors from
 * AWS's emulator evaluation suite and nothing else writes.
 */
final class EventSourceRefusals {

    private static final String RESOURCE_NAME = "lambda/event-source-refusals.json";
    private static final List<SourceRefusal> REFUSALS = load();

    /**
     * The recorded refusal of a source of {@code service} and {@code resource}, a resource type as its ARN spells it.
     *
     * @param actions the sets of actions, as {@code <namespace>:<Action>}, each of which is enough for the role
     */
    record SourceRefusal(String service, String resource, String code, String message, List<List<String>> actions) {

        AwsException exception(String eventSourceArn) {
            return new AwsException(code, message.replace("{EventSourceArn}", eventSourceArn), 400);
        }
    }

    private EventSourceRefusals() {
    }

    /** The refusal recorded for a source of the kind of {@code eventSourceArn}, or empty when none is. */
    static Optional<SourceRefusal> of(String eventSourceArn) {
        return REFUSALS.stream()
                .filter(refusal -> AwsArnUtils.isArnFor(eventSourceArn, refusal.service(), refusal.resource()))
                .findFirst();
    }

    private static List<SourceRefusal> load() {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(RESOURCE_NAME)) {
            if (in == null) {
                throw new IllegalStateException("Event source refusals resource not found: " + RESOURCE_NAME);
            }
            return parse(JacksonConfig.jsonMapper().readTree(in));
        } catch (IOException | JacksonException e) {
            throw new IllegalStateException("Failed to read the event source refusals " + RESOURCE_NAME, e);
        }
    }

    /** The refusals {@code document} holds; one without its actions would refuse nobody, or everybody. */
    static List<SourceRefusal> parse(JsonNode document) {
        List<SourceRefusal> refusals = new ArrayList<>();
        for (JsonNode node : document.path("refusals")) {
            List<List<String>> actions = new ArrayList<>();
            node.path("actions").forEach(enough -> actions.add(
                    enough.valueStream().map(JsonNodes::asText).toList()));
            if (actions.isEmpty() || actions.stream().anyMatch(List::isEmpty)) {
                throw new IllegalStateException(RESOURCE_NAME + " holds a refusal without its actions: " + node);
            }
            refusals.add(new SourceRefusal(JsonNodes.asText(node.path("service")),
                    JsonNodes.asText(node.path("resource")), JsonNodes.asText(node.path("code")),
                    JsonNodes.asText(node.path("message")), List.copyOf(actions)));
        }
        if (refusals.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " holds no refusal");
        }
        return List.copyOf(refusals);
    }
}
