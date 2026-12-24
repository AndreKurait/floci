package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.KafkaEventSourceConfig;
import io.floci.aws.services.lambda.model.ProvisionedPollerConfig;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads the settings of a Kafka event source mapping out of a create or update request. The limits are those of the
 * Lambda API reference; the rules of a schema registry, and the messages for breaking them, are those of the Lambda
 * Developer Guide, "Using schema registries with Kafka event sources in Lambda", but for the ones on
 * {@code AccessConfigs}, whose wording it does not give.
 */
final class KafkaEventSourceSettings {

    private static final int MAX_CONSUMER_GROUP_ID_LENGTH = 200;
    private static final Pattern CONSUMER_GROUP_ID = Pattern.compile("[ a-zA-Z0-9-\\/*:_+=.@-]*");
    private static final int MAX_SCHEMA_REGISTRY_URI_LENGTH = 10_000;
    private static final Pattern SCHEMA_REGISTRY_URI = Pattern.compile("[a-zA-Z0-9-\\/*:_+=.@-]*");
    private static final Set<String> RECORD_FORMATS = Set.of("JSON", "SOURCE");
    private static final List<String> VALIDATED_ATTRIBUTES = List.of("KEY", "VALUE");
    private static final List<String> ACCESS_TYPES = List.of("BASIC_AUTH", "CLIENT_CERTIFICATE_TLS_AUTH",
            "SERVER_ROOT_CA_CERTIFICATE", "OAUTHBEARER_AUTH");

    private static final List<String> CONSUMPTION_MODES = List.of("Stream", "Queue");
    private static final List<String> NOT_IN_QUEUE_MODE = List.of("StartingPosition", "StartingPositionTimestamp",
            "MaximumBatchingWindowInSeconds");

    private static final String MANAGED = "AmazonManagedKafkaEventSourceConfig";
    private static final String SELF_MANAGED = "SelfManagedKafkaEventSourceConfig";

    private KafkaEventSourceSettings() {
    }

    /** The member that holds the Kafka settings of a mapping: a self-managed cluster has no event source ARN. */
    static String member(String eventSourceArn) {
        return eventSourceArn == null ? SELF_MANAGED : MANAGED;
    }

    /** The Kafka settings a create request gives a mapping, or {@code null} for none. */
    static KafkaEventSourceConfig created(Map<String, Object> request, String eventSourceArn) {
        KafkaEventSourceConfig requested = requested(request, eventSourceArn);
        if (requested == null) {
            return null;
        }
        return new KafkaEventSourceConfig(requested.getConsumerGroupId(),
                registryOrNone(requested.getSchemaRegistryConfig()), requested.getConsumptionMode());
    }

    /**
     * The Kafka settings {@code mapping} has after an update request. The request replaces the schema registry as a
     * whole, or removes it with an empty {@code SchemaRegistryConfig}; the consumer group ("you cannot update this
     * value") and the consumption mode ("You cannot change ConsumptionMode") it may only repeat.
     */
    static KafkaEventSourceConfig updated(Map<String, Object> request, EventSourceMapping mapping) {
        KafkaEventSourceConfig current = mapping.getKafkaConfig();
        KafkaEventSourceConfig requested = requested(request, mapping.getEventSourceArn());
        if (requested == null) {
            return current;
        }
        String group = requested.getConsumerGroupId();
        if (group != null && !group.equals(consumerGroupId(mapping))) {
            throw EventSourceMappingSettings.invalid("ConsumerGroupId cannot be updated after the event source "
                    + "mapping is created");
        }
        String mode = requested.getConsumptionMode();
        if (mode != null && inQueueMode(requested) != inQueueMode(current)) {
            throw EventSourceMappingSettings.invalid("ConsumptionMode cannot be changed after the event source mapping "
                    + "is created");
        }
        Map<String, Object> registry = requested.getSchemaRegistryConfig();
        if (registry == null) {
            return current;
        }
        return current == null ? new KafkaEventSourceConfig(null, registryOrNone(registry), null)
                : new KafkaEventSourceConfig(current.getConsumerGroupId(), registryOrNone(registry),
                        current.getConsumptionMode());
    }

    private static boolean inQueueMode(KafkaEventSourceConfig config) {
        return config != null && "Queue".equals(config.getConsumptionMode());
    }

    /**
     * The retries of a mapping with {@code config}, for which the request gives {@code requested}. In Queue mode "the
     * value -1 (infinite retries) is not supported and the default is 0 (no retries)".
     */
    static Integer retryAttempts(Integer requested, KafkaEventSourceConfig config) {
        if (!inQueueMode(config)) {
            return requested;
        }
        if (requested != null && requested == -1) {
            throw EventSourceMappingSettings.invalid("MaximumRetryAttempts cannot be -1 when ConsumptionMode is Queue");
        }
        return requested == null ? 0 : requested;
    }

    static void requireSupportedInMode(Map<String, Object> request, KafkaEventSourceConfig config) {
        for (String member : NOT_IN_QUEUE_MODE) {
            if (inQueueMode(config) && request.get(member) != null) {
                throw EventSourceMappingSettings.invalid(member + " is not supported when ConsumptionMode is Queue");
            }
        }
    }

    /** The consumer group of a Kafka mapping: the one it was created with, or its own, which is named after it. */
    static String consumerGroupId(EventSourceMapping mapping) {
        KafkaEventSourceConfig config = mapping.getKafkaConfig();
        return config == null || config.getConsumerGroupId() == null ? mapping.getUuid() : config.getConsumerGroupId();
    }

    /**
     * Whether two self-managed mappings read the same topics of the same servers, neither with a consumer group it
     * names. AWS wants every group named to be unique, so two that name one are not taken for the same.
     */
    static boolean readTheSameTopics(EventSourceMapping one, EventSourceMapping other) {
        return !namesConsumerGroup(one) && !namesConsumerGroup(other)
                && Set.copyOf(bootstrapServers(one)).equals(Set.copyOf(bootstrapServers(other)))
                && one.getTopics().equals(other.getTopics());
    }

    /** A self-managed mapping as the refusal of a second one describes it. */
    static String describe(EventSourceMapping mapping) {
        return "event source (\"" + String.join(",", bootstrapServers(mapping)) + "\"), function (\""
                + mapping.getFunctionArn() + "\"), topics (\"" + String.join(",", mapping.getTopics()) + "\")";
    }

    private static boolean namesConsumerGroup(EventSourceMapping mapping) {
        return mapping.getKafkaConfig() != null && mapping.getKafkaConfig().getConsumerGroupId() != null;
    }

    /** The servers of a self-managed cluster, none for another source. */
    private static List<String> bootstrapServers(EventSourceMapping mapping) {
        if (mapping.getSelfManagedEventSource() == null
                || !(mapping.getSelfManagedEventSource().get("Endpoints") instanceof Map<?, ?> endpoints)
                || !(endpoints.get("KAFKA_BOOTSTRAP_SERVERS") instanceof List<?> servers)) {
            return List.of();
        }
        return servers.stream().map(String::valueOf).toList();
    }

    /**
     * A schema registry needs provisioned mode, so a mapping can neither get one without it nor leave it with one.
     */
    static void requireProvisionedForSchemas(KafkaEventSourceConfig config, ProvisionedPollerConfig provisioned) {
        if (config != null && config.getSchemaRegistryConfig() != null && provisioned == null) {
            throw EventSourceMappingSettings.invalid("SchemaRegistryConfig is only available for Provisioned Mode. To "
                    + "configure Schema Registry, please enable Provisioned Mode by specifying MinimumPollers in "
                    + "ProvisionedPollerConfig.");
        }
    }

    /** What the request says of its Kafka settings; an empty {@code SchemaRegistryConfig} is an empty map. */
    private static KafkaEventSourceConfig requested(Map<String, Object> request, String eventSourceArn) {
        if (request.get(MANAGED) != null && !AwsArnUtils.isArnFor(eventSourceArn, "kafka")) {
            throw EventSourceMappingSettings.invalid(MANAGED + " is only supported for Amazon MSK event source "
                    + "mappings");
        }
        if (request.get(SELF_MANAGED) != null && eventSourceArn != null) {
            throw EventSourceMappingSettings.invalid(SELF_MANAGED + " is only supported for self-managed Apache Kafka "
                    + "event source mappings");
        }
        String member = member(eventSourceArn);
        Map<String, Object> config = LambdaService.structureMember(request, member);
        if (config == null) {
            return null;
        }
        String path = Character.toLowerCase(member.charAt(0)) + member.substring(1);
        String group = EventSourceMappingSettings.text(config, "ConsumerGroupId", member + ".ConsumerGroupId");
        LambdaService.validateNonEmpty(group, path + ".consumerGroupId", false);
        LambdaService.validateMaxLength(group, path + ".consumerGroupId", MAX_CONSUMER_GROUP_ID_LENGTH);
        LambdaService.validatePattern(group, path + ".consumerGroupId", CONSUMER_GROUP_ID);
        String mode = null;
        if (SELF_MANAGED.equals(member)) {
            mode = EventSourceMappingSettings.text(config, "ConsumptionMode", member + ".ConsumptionMode");
            LambdaService.validateEnum(mode, path + ".consumptionMode", CONSUMPTION_MODES);
        }
        return new KafkaEventSourceConfig(group, schemaRegistry(config, path + ".schemaRegistryConfig"), mode);
    }

    private static Map<String, Object> registryOrNone(Map<String, Object> registry) {
        return registry == null || registry.isEmpty() ? null : registry;
    }

    private static Map<String, Object> schemaRegistry(Map<String, Object> config, String path) {
        Map<String, Object> requested = LambdaService.structureMember(config, "SchemaRegistryConfig");
        if (requested == null) {
            return null;
        }
        Map<String, Object> registry = new LinkedHashMap<>();
        if (requested.values().stream().allMatch(Objects::isNull)) {
            return registry;
        }
        String uri = EventSourceMappingSettings.text(requested, "SchemaRegistryURI", "SchemaRegistryURI");
        LambdaService.validateMaxLength(uri, path + ".schemaRegistryURI", MAX_SCHEMA_REGISTRY_URI_LENGTH);
        boolean glue = AwsArnUtils.isArnFor(uri, "glue", "registry");
        if (uri == null || !SCHEMA_REGISTRY_URI.matcher(uri).matches() || !glue && !isHttpsUrl(uri)) {
            throw EventSourceMappingSettings.invalid("Malformed SchemaRegistryURI provided. Please provide a valid "
                    + "URI or ARN. For example, https://schema-registry.example.com:8081 or "
                    + "arn:aws:glue:us-east-1:123456789012:registry/ExampleRegistry."); // partition-literal: AWS's message text
        }
        registry.put("SchemaRegistryURI", uri);
        String format = EventSourceMappingSettings.text(requested, "EventRecordFormat", "EventRecordFormat");
        if (format == null || !RECORD_FORMATS.contains(format)) {
            throw EventSourceMappingSettings.invalid("EventRecordFormat is a required field for SchemaRegistryConfig. "
                    + "Please provide one of supported format types: SOURCE, JSON.");
        }
        registry.put("EventRecordFormat", format);
        List<Map<String, Object>> access = access(requested, path, glue);
        if (!access.isEmpty()) {
            registry.put("AccessConfigs", access);
        }
        registry.put("SchemaValidationConfigs", validated(requested, path));
        return registry;
    }

    private static List<Map<String, Object>> access(Map<String, Object> registry, String path, boolean glue) {
        List<Map<String, Object>> access = new ArrayList<>();
        for (Map<String, Object> entry : structures(registry, "AccessConfigs")) {
            String type = EventSourceMappingSettings.text(entry, "Type", "AccessConfigs.Type");
            LambdaService.validateEnum(type, path + ".accessConfigs.member.type", ACCESS_TYPES);
            String uri = EventSourceMappingSettings.text(entry, "URI", "AccessConfigs.URI");
            if (type == null || !AwsArnUtils.isArnFor(uri, "secretsmanager")) {
                throw EventSourceMappingSettings.invalid("AccessConfigs entries must have a Type and the ARN of an AWS "
                        + "Secrets Manager secret as URI");
            }
            access.add(Map.of("Type", type, "URI", uri));
        }
        if (glue && !access.isEmpty()) {
            throw EventSourceMappingSettings.invalid("AccessConfigs is not supported for an AWS Glue schema registry");
        }
        return access;
    }

    private static List<Map<String, Object>> validated(Map<String, Object> registry, String path) {
        List<Map<String, Object>> validated = new ArrayList<>();
        Set<String> attributes = new HashSet<>();
        for (Map<String, Object> entry : structures(registry, "SchemaValidationConfigs")) {
            String attribute = EventSourceMappingSettings.text(entry, "Attribute", "SchemaValidationConfigs.Attribute");
            LambdaService.validateEnum(attribute, path + ".schemaValidationConfigs.member.attribute",
                    VALIDATED_ATTRIBUTES);
            if (attribute == null) {
                continue;
            }
            if (!attributes.add(attribute)) {
                throw EventSourceMappingSettings.invalid("Duplicate KEY/VALUE Attribute in SchemaValidationConfigs. "
                        + "SchemaValidationConfigs must contain at most one KEY/VALUE Attribute.");
            }
            validated.add(Map.of("Attribute", attribute));
        }
        if (validated.isEmpty()) {
            throw EventSourceMappingSettings.invalid("SchemaValidationConfigs is a required field for "
                    + "SchemaRegistryConfig.");
        }
        return validated;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> structures(Map<String, Object> registry, String member) {
        Object value = registry.get(member);
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list) || !list.stream().allMatch(Map.class::isInstance)) {
            throw new AwsException("SerializationException", member + " must be a list of JSON objects or null", 400);
        }
        return (List<Map<String, Object>>) list;
    }

    private static boolean isHttpsUrl(String uri) {
        try {
            URI url = URI.create(uri);
            return "https".equalsIgnoreCase(url.getScheme()) && url.getHost() != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
