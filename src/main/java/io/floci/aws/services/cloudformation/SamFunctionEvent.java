package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One of the {@code Events} of an {@code AWS::Serverless::Function}. What SAM does not know is refused, as it does:
 * an event or a property left out in silence would leave the route it describes without its authorizer.
 */
record SamFunctionEvent(String functionId, String id, String type, JsonNode properties) {

    private static final Set<String> TYPES = Set.of("AlexaSkill", "Api", "CloudWatchEvent", "CloudWatchLogs",
            "Cognito", "DocumentDB", "DynamoDB", "EventBridgeRule", "HttpApi", "IoTRule", "Kinesis", "MQ", "MSK", "S3",
            "Schedule", "ScheduleV2", "SelfManagedKafka", "SNS", "SQS");

    private static final Map<String, Set<String>> ROUTE_PROPERTIES = Map.of(
            "Api", Set.of("Path", "Method", "RestApiId", "Stage", "Auth", "RequestModel", "RequestParameters",
                    "TimeoutInMillis", "ResponseTransferMode"),
            "HttpApi", Set.of("Path", "Method", "ApiId", "Stage", "Auth", "TimeoutInMillis", "RouteSettings",
                    "PayloadFormatVersion"));

    /** The events of {@code function}, whose logical ID is {@code functionId}. */
    static List<SamFunctionEvent> of(String functionId, JsonNode function) {
        JsonNode declared = function.path("Properties").path("Events");
        if (declared.isMissingNode() || declared.isNull()) {
            return List.of();
        }
        if (!declared.isObject()) {
            throw SamTransformProcessor.invalidResource(functionId, "Type of property 'Events' is invalid.");
        }
        List<SamFunctionEvent> events = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : declared.properties()) {
            JsonNode event = entry.getValue();
            SamFunctionEvent read = new SamFunctionEvent(functionId, entry.getKey(),
                    event.path("Type").isString() ? JsonNodes.asText(event.path("Type")) : null,
                    event.path("Properties"));
            read.requireKnown();
            events.add(read);
        }
        return events;
    }

    private void requireKnown() {
        if (type == null || !TYPES.contains(type)) {
            throw invalid("Resource dict has missing or invalid value for key Type. Event Type is: "
                    + (type == null ? "None" : type) + ".");
        }
        Set<String> known = ROUTE_PROPERTIES.get(type);
        if (known == null || properties.isMissingNode()) {
            return;
        }
        if (!properties.isObject()) {
            throw invalid("Properties should be a map.");
        }
        for (String property : properties.propertyNames()) {
            if (!known.contains(property)) {
                throw SamTransformProcessor.invalidResource(functionId + id,
                        "property " + property + " not defined for resource of type " + type);
            }
        }
    }

    /** The text of a property SAM requires, from {@code value}, in which parameters are resolved. */
    String requiredText(String property, JsonNode value) {
        if (!SamTransformProcessor.isTruthy(value)) {
            throw invalid("Property '" + property + "' is required.");
        }
        if (!value.isString()) {
            throw invalid("Property '" + property + "' should be a string.");
        }
        return JsonNodes.asText(value);
    }

    AwsException invalid(String reason) {
        return SamTransformProcessor.invalidResource(functionId,
                "Event with id [" + id + "] is invalid. " + reason);
    }
}
