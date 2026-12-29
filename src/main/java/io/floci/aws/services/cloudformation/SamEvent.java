package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One of the {@code Events} of an {@code AWS::Serverless::Function} or {@code AWS::Serverless::StateMachine}. What SAM
 * does not know is refused, as it does: an event or a property left out in silence would leave the route it describes
 * without its authorizer.
 */
record SamEvent(Owner owner, String ownerId, String id, String type, JsonNode properties) {

    enum Owner {
        FUNCTION, STATE_MACHINE;

        /** What {@code resource} is, or {@code null} for one that has no events. */
        static Owner of(JsonNode resource) {
            return switch (JsonNodes.asText(resource.path("Type"), "")) {
                case "AWS::Serverless::Function" -> FUNCTION;
                case "AWS::Serverless::StateMachine" -> STATE_MACHINE;
                default -> null;
            };
        }
    }

    private static final Set<String> TYPES = Set.of("AlexaSkill", "Api", "CloudWatchEvent", "CloudWatchLogs",
            "Cognito", "DocumentDB", "DynamoDB", "EventBridgeRule", "HttpApi", "IoTRule", "Kinesis", "MQ", "MSK", "S3",
            "Schedule", "ScheduleV2", "SelfManagedKafka", "SNS", "SQS");

    private static final Set<String> MAPPING_PROPERTIES = Set.of("BatchSize", "StartingPosition",
            "StartingPositionTimestamp", "Enabled", "MaximumBatchingWindowInSeconds", "MaximumRetryAttempts",
            "BisectBatchOnFunctionError", "MaximumRecordAgeInSeconds", "DestinationConfig", "ParallelizationFactor",
            "Topics", "Queues", "SourceAccessConfigurations", "SecretsManagerKmsKeyId", "TumblingWindowInSeconds",
            "FunctionResponseTypes", "KafkaBootstrapServers", "FilterCriteria", "KmsKeyArn", "ConsumerGroupId",
            "ScalingConfig", "ProvisionedPollerConfig", "SchemaRegistryConfig", "MetricsConfig", "LoggingConfig",
            "ConsumptionMode");

    private static final Set<String> RULE_PROPERTIES = Set.of("EventBusName", "RuleName", "Pattern",
            "DeadLetterConfig", "RetryPolicy", "Input", "InputPath", "Target", "Enabled", "State",
            "InputTransformer");

    private static final Set<String> SCHEDULE_PROPERTIES = Set.of("PermissionsBoundary", "FlexibleTimeWindow", "Name",
            "State", "Description", "StartDate", "EndDate", "ScheduleExpressionTimezone", "GroupName", "KmsKeyArn",
            "Input", "RoleArn", "DeadLetterConfig", "RetryPolicy", "OmitName");

    /** What an event may have besides {@link #MAPPING_PROPERTIES} and {@link #REQUIRED_PROPERTIES}. */
    private static final Map<String, Set<String>> PROPERTIES = Map.ofEntries(
            Map.entry("AlexaSkill", Set.of("SkillId")),
            Map.entry("CloudWatchEvent", RULE_PROPERTIES),
            Map.entry("DocumentDB", Set.of("CollectionName", "FullDocument")),
            Map.entry("EventBridgeRule", RULE_PROPERTIES),
            Map.entry("IoTRule", Set.of("AwsIotSqlVersion")),
            Map.entry("MQ", Set.of("DynamicPolicyName")),
            Map.entry("S3", Set.of("Filter")),
            Map.entry("Schedule", Set.of("RuleName", "Input", "Enabled", "State", "Name", "Description",
                    "DeadLetterConfig", "RetryPolicy")),
            Map.entry("ScheduleV2", SCHEDULE_PROPERTIES),
            Map.entry("SNS", Set.of("Region", "FilterPolicy", "FilterPolicyScope", "SqsSubscription",
                    "RedrivePolicy")));

    private static final Map<String, List<String>> REQUIRED_PROPERTIES = Map.ofEntries(
            Map.entry("CloudWatchLogs", List.of("LogGroupName", "FilterPattern")),
            Map.entry("Cognito", List.of("UserPool", "Trigger")),
            Map.entry("DocumentDB", List.of("Cluster", "DatabaseName")),
            Map.entry("DynamoDB", List.of("Stream", "StartingPosition")),
            Map.entry("IoTRule", List.of("Sql")),
            Map.entry("Kinesis", List.of("Stream", "StartingPosition")),
            Map.entry("MQ", List.of("Broker")),
            Map.entry("MSK", List.of("Stream", "StartingPosition")),
            Map.entry("S3", List.of("Bucket", "Events")),
            Map.entry("Schedule", List.of("Schedule")),
            Map.entry("ScheduleV2", List.of("ScheduleExpression")),
            Map.entry("SNS", List.of("Topic")),
            Map.entry("SQS", List.of("Queue")));

    private static final Set<String> MAPPED_TYPES = Set.of("DocumentDB", "DynamoDB", "Kinesis", "MQ", "MSK",
            "SelfManagedKafka", "SQS");

    private static final Map<String, Set<String>> ROUTE_PROPERTIES = Map.of(
            "Api", Set.of("Path", "Method", "RestApiId", "Stage", "Auth", "RequestModel", "RequestParameters",
                    "TimeoutInMillis", "ResponseTransferMode"),
            "HttpApi", Set.of("Path", "Method", "ApiId", "Stage", "Auth", "TimeoutInMillis", "RouteSettings",
                    "PayloadFormatVersion"));

    private static final Set<String> STATE_MACHINE_RULE_PROPERTIES = Set.of("EventBusName", "RuleName", "Pattern",
            "DeadLetterConfig", "RetryPolicy", "Input", "InputPath", "Target", "State", "InputTransformer");

    /** What an event of a state machine may have besides {@link #REQUIRED_PROPERTIES}. */
    private static final Map<String, Set<String>> STATE_MACHINE_PROPERTIES = Map.of(
            "Api", Set.of("Path", "Method", "RestApiId", "Stage", "Auth", "UnescapeMappingTemplate"),
            "CloudWatchEvent", STATE_MACHINE_RULE_PROPERTIES,
            "EventBridgeRule", STATE_MACHINE_RULE_PROPERTIES,
            "Schedule", Set.of("Input", "Enabled", "State", "Name", "Description", "DeadLetterConfig", "RetryPolicy",
                    "Target", "RoleArn"),
            "ScheduleV2", SCHEDULE_PROPERTIES);

    /** The events of {@code resource}, whose logical ID is {@code ownerId}. */
    static List<SamEvent> of(String ownerId, JsonNode resource) {
        Owner owner = Owner.of(resource);
        JsonNode declared = resource.path("Properties").path("Events");
        if (owner == null || declared.isMissingNode() || declared.isNull()) {
            return List.of();
        }
        if (!declared.isObject()) {
            throw SamTransformProcessor.invalidResource(ownerId, "Type of property 'Events' is invalid.");
        }
        List<SamEvent> events = new ArrayList<>();
        for (Map.Entry<String, JsonNode> entry : declared.properties()) {
            JsonNode event = entry.getValue();
            SamEvent read = new SamEvent(owner, ownerId, entry.getKey(),
                    event.path("Type").isString() ? JsonNodes.asText(event.path("Type")) : null,
                    event.path("Properties"));
            read.requireKnown();
            events.add(read);
        }
        return events;
    }

    private void requireKnown() {
        if (type == null || !(owner == Owner.FUNCTION ? TYPES : STATE_MACHINE_PROPERTIES.keySet()).contains(type)) {
            throw invalid("Resource dict has missing or invalid value for key Type. Event Type is: "
                    + (type == null ? "None" : type) + ".");
        }
        List<String> required = REQUIRED_PROPERTIES.getOrDefault(type, List.of());
        if (!properties.isObject() && !properties.isMissingNode()) {
            throw invalid("Properties should be a map.");
        }
        Set<String> known = owner == Owner.STATE_MACHINE ? STATE_MACHINE_PROPERTIES.get(type)
                : ROUTE_PROPERTIES.getOrDefault(type, PROPERTIES.getOrDefault(type, Set.of()));
        for (String property : properties.propertyNames()) {
            if (!known.contains(property) && !required.contains(property)
                    && !(MAPPED_TYPES.contains(type) && MAPPING_PROPERTIES.contains(property))) {
                throw SamTransformProcessor.invalidResource(resourceId(),
                        "property " + property + " not defined for resource of type " + type);
            }
        }
        for (String property : required) {
            if (!properties.hasNonNull(property)) {
                throw SamTransformProcessor.invalidResource(resourceId(),
                        "Missing required property '" + property + "'.");
            }
        }
    }

    /** The logical ID of the resource the event becomes, unless it is a route. */
    String resourceId() {
        return ownerId + id;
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
        return invalid(id, reason);
    }

    /** As {@link #invalid}, naming the resource the event becomes, as SAM does for its dead-letter queue. */
    AwsException invalidResource(String reason) {
        return invalid(resourceId(), reason);
    }

    private AwsException invalid(String named, String reason) {
        return SamTransformProcessor.invalidResource(ownerId,
                "Event with id [" + named + "] is invalid. " + reason);
    }
}
