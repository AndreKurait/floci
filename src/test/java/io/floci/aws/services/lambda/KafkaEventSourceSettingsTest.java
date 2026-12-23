package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.KafkaEventSourceConfig;
import io.floci.aws.services.lambda.model.ProvisionedPollerConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class KafkaEventSourceSettingsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String MSK = "arn:aws:kafka:us-east-1:000000000000:cluster/c/abcd1234-5678";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:orders";
    private static final String MANAGED = "AmazonManagedKafkaEventSourceConfig";
    private static final String SELF_MANAGED = "SelfManagedKafkaEventSourceConfig";
    private static final String GLUE = "arn:aws:glue:us-east-1:000000000000:registry/r";
    private static final String SECRET = "arn:aws:secretsmanager:us-east-1:000000000000:secret:s";
    private static final String MALFORMED_URI = "Malformed SchemaRegistryURI provided. Please provide a valid URI or "
            + "ARN. For example, https://schema-registry.example.com:8081 or "
            + "arn:aws:glue:us-east-1:123456789012:registry/ExampleRegistry.";
    private static final String NO_FORMAT = "EventRecordFormat is a required field for SchemaRegistryConfig. Please "
            + "provide one of supported format types: SOURCE, JSON.";
    private static final String NO_VALIDATION = "SchemaValidationConfigs is a required field for SchemaRegistryConfig.";
    private static final String CONFLUENT = "{'SchemaRegistryURI':'https://registry.example.com:8081',"
            + "'EventRecordFormat':'JSON','AccessConfigs':[{'Type':'BASIC_AUTH','URI':'" + SECRET + "'}],"
            + "'SchemaValidationConfigs':[{'Attribute':'KEY'},{'Attribute':'VALUE'}]}";

    // ─────────── Consumer group ───────────

    @Test
    void aMappingKeepsTheConsumerGroupItIsCreatedWith() {
        EventSourceMapping mapping = mapping("{'ConsumerGroupId':'orders-group'}");

        assertEquals("orders-group", KafkaEventSourceSettings.consumerGroupId(mapping));
        assertEquals("orders-group", updated(mapping, "{'ConsumerGroupId':'orders-group'}").getConsumerGroupId());
        assertRefused("ConsumerGroupId cannot be updated after the event source mapping is created",
                () -> updated(mapping, "{'ConsumerGroupId':'another'}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{}", "{'ConsumerGroupId':null}"})
    void aMappingWithoutAConsumerGroupHasItsOwn(String config) {
        EventSourceMapping mapping = mapping(config);

        assertEquals("mapping-1", KafkaEventSourceSettings.consumerGroupId(mapping));
        assertDoesNotThrow(() -> updated(mapping, "{'ConsumerGroupId':'mapping-1'}"));
        assertThrows(AwsException.class, () -> updated(mapping, "{'ConsumerGroupId':'another'}"));
    }

    @ParameterizedTest
    @CsvSource({
        "'', ValidationException",
        "a;b, ValidationException",
        "12, SerializationException",
    })
    void aConsumerGroupHasTheLimitsOfTheApi(String group, String code) {
        String value = "12".equals(group) ? group : "'" + group + "'";

        assertEquals(code, assertThrows(AwsException.class,
                () -> created("{'ConsumerGroupId':" + value + "}")).getErrorCode());
        assertThrows(AwsException.class, () -> created("{'ConsumerGroupId':'" + "g".repeat(201) + "'}"));
        assertDoesNotThrow(() -> created("{'ConsumerGroupId':'" + "g".repeat(200) + "'}"));
    }

    // ─────────── Schema registry ───────────

    @Test
    void aSchemaRegistryIsKeptAsGiven() {
        assertEquals(read(CONFLUENT), registry(CONFLUENT));
        String glue = "{'SchemaRegistryURI':'" + GLUE + "','EventRecordFormat':'SOURCE',"
                + "'SchemaValidationConfigs':[{'Attribute':'VALUE'}]}";
        assertEquals(read(glue), registry(glue));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{'EventRecordFormat':'JSON','SchemaValidationConfigs':[{'Attribute':'KEY'}]} | " + MALFORMED_URI,
        "{'SchemaRegistryURI':'http://registry','EventRecordFormat':'JSON'} | " + MALFORMED_URI,
        "{'SchemaRegistryURI':'https://','EventRecordFormat':'JSON'} | " + MALFORMED_URI,
        "{'SchemaRegistryURI':'" + QUEUE + "','EventRecordFormat':'JSON'} | " + MALFORMED_URI,
        "{'SchemaRegistryURI':'" + GLUE + "'} | " + NO_FORMAT,
        "{'SchemaRegistryURI':'" + GLUE + "','EventRecordFormat':'AVRO'} | " + NO_FORMAT,
        "{'SchemaRegistryURI':'" + GLUE + "','EventRecordFormat':'JSON'} | " + NO_VALIDATION,
        "{'SchemaRegistryURI':'" + GLUE + "','EventRecordFormat':'JSON','SchemaValidationConfigs':[]} | "
                + NO_VALIDATION,
        "{'SchemaRegistryURI':'" + GLUE + "','EventRecordFormat':'JSON','SchemaValidationConfigs':[{'Attribute':'KEY'},"
                + "{'Attribute':'KEY'}]} | Duplicate KEY/VALUE Attribute in SchemaValidationConfigs. "
                + "SchemaValidationConfigs must contain at most one KEY/VALUE Attribute.",
        "{'SchemaRegistryURI':'" + GLUE + "','EventRecordFormat':'JSON','AccessConfigs':[{'Type':'BASIC_AUTH','URI':'"
                + SECRET + "'}]} | AccessConfigs is not supported for an AWS Glue schema registry",
        "{'SchemaRegistryURI':'https://r.example.com','EventRecordFormat':'JSON',"
                + "'AccessConfigs':[{'Type':'BASIC_AUTH'}]} "
                + "| AccessConfigs entries must have a Type and the ARN of an AWS Secrets Manager secret as URI",
    })
    void anIncompleteSchemaRegistryIsRefused(String registry, String message) {
        assertRefused(message, () -> registry(registry));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "'AccessConfigs':[{'Type':'NO_AUTH','URI':'" + SECRET + "'}]",
        "'SchemaValidationConfigs':[{'Attribute':'HEADER'}]",
    })
    void aValueTheApiDoesNotNameIsRefused(String member) {
        AwsException refusal = assertThrows(AwsException.class, () -> registry(
                "{'SchemaRegistryURI':'https://r.example.com','EventRecordFormat':'JSON'," + member + "}"));
        assertEquals("ValidationException", refusal.getErrorCode());
    }

    @Test
    void anUpdateReplacesTheSchemaRegistryOrRemovesIt() {
        EventSourceMapping mapping = mapping("{'ConsumerGroupId':'g','SchemaRegistryConfig':" + CONFLUENT + "}");
        String glue = "{'SchemaRegistryURI':'" + GLUE + "','EventRecordFormat':'JSON',"
                + "'SchemaValidationConfigs':[{'Attribute':'KEY'}]}";

        assertEquals(read(CONFLUENT), updated(mapping, "null").getSchemaRegistryConfig());
        assertEquals(read(CONFLUENT), updated(mapping, "{'ConsumerGroupId':'g'}").getSchemaRegistryConfig());
        assertEquals(read(CONFLUENT), updated(mapping, "{'SchemaRegistryConfig':null}").getSchemaRegistryConfig());
        KafkaEventSourceConfig replaced = updated(mapping, "{'SchemaRegistryConfig':" + glue + "}");
        assertEquals(read(glue), replaced.getSchemaRegistryConfig());
        KafkaEventSourceConfig removed = updated(mapping, "{'SchemaRegistryConfig':{}}");
        assertNull(removed.getSchemaRegistryConfig());
        assertEquals(List.of("g", "g"), List.of(replaced.getConsumerGroupId(), removed.getConsumerGroupId()));
    }

    @Test
    void aSchemaRegistryNeedsProvisionedMode() {
        KafkaEventSourceConfig config = created("{'SchemaRegistryConfig':" + CONFLUENT + "}");

        assertRefused("SchemaRegistryConfig is only available for Provisioned Mode. To configure Schema Registry, "
                + "please enable Provisioned Mode by specifying MinimumPollers in ProvisionedPollerConfig.",
                () -> KafkaEventSourceSettings.requireProvisionedForSchemas(config, null));
        assertDoesNotThrow(() -> KafkaEventSourceSettings.requireProvisionedForSchemas(config,
                new ProvisionedPollerConfig(1, 200, null)));
        assertDoesNotThrow(() -> KafkaEventSourceSettings.requireProvisionedForSchemas(
                created("{'SchemaRegistryConfig':{}}"), null));
    }

    // ─────────── Self-managed clusters ───────────

    @Test
    void aSelfManagedClusterHasTheSameSettingsAndAConsumptionMode() {
        EventSourceMapping mapping = selfManaged("{'ConsumerGroupId':'g','ConsumptionMode':'Queue',"
                + "'SchemaRegistryConfig':" + CONFLUENT + "}");
        assertEquals("Queue", mapping.getKafkaConfig().getConsumptionMode());
        assertEquals(read(CONFLUENT), mapping.getKafkaConfig().getSchemaRegistryConfig());

        KafkaEventSourceConfig updated = updated(mapping, "{'ConsumptionMode':'Queue','SchemaRegistryConfig':{}}");
        assertEquals(Arrays.asList("g", "Queue", null), Arrays.asList(updated.getConsumerGroupId(),
                updated.getConsumptionMode(), updated.getSchemaRegistryConfig()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{'ConsumptionMode':'Queue'} | Stream",
        "{'ConsumptionMode':'Stream'} | Queue",
        "null | Queue",
    })
    void theConsumptionModeCannotChange(String created, String other) {
        EventSourceMapping mapping = selfManaged(created);

        assertRefused("ConsumptionMode cannot be changed after the event source mapping is created",
                () -> updated(mapping, "{'ConsumptionMode':'" + other + "'}"));
    }

    @Test
    void aMappingWithoutAConsumptionModeIsInTheDefaultOne() {
        assertDoesNotThrow(() -> updated(selfManaged("null"), "{'ConsumptionMode':'Stream'}"));
        assertThrows(AwsException.class, () -> selfManaged("{'ConsumptionMode':'Batch'}"));
    }

    @Test
    void queueModeHasNoStartingPositionBatchingWindowOrEndlessRetries() {
        KafkaEventSourceConfig queue = new KafkaEventSourceConfig(null, null, "Queue");
        KafkaEventSourceConfig stream = new KafkaEventSourceConfig(null, null, "Stream");

        for (String member : List.of("StartingPosition", "StartingPositionTimestamp",
                "MaximumBatchingWindowInSeconds")) {
            assertRefused(member + " is not supported when ConsumptionMode is Queue",
                    () -> KafkaEventSourceSettings.requireSupportedInMode(Map.of(member, 1), queue));
            assertDoesNotThrow(() -> KafkaEventSourceSettings.requireSupportedInMode(Map.of(member, 1), stream));
        }
        assertRefused("MaximumRetryAttempts cannot be -1 when ConsumptionMode is Queue",
                () -> KafkaEventSourceSettings.retryAttempts(-1, queue));
        assertEquals(Arrays.asList(0, 5, null, -1), Arrays.asList(
                KafkaEventSourceSettings.retryAttempts(null, queue), KafkaEventSourceSettings.retryAttempts(5, queue),
                KafkaEventSourceSettings.retryAttempts(null, stream), KafkaEventSourceSettings.retryAttempts(-1, null)));
    }

    @Test
    void theSettingsOfOneKindOfSourceAreRefusedForAnother() {
        String managed = MANAGED + " is only supported for Amazon MSK event source mappings";
        String selfManaged = SELF_MANAGED + " is only supported for self-managed Apache Kafka event source mappings";

        assertRefused(managed, () -> KafkaEventSourceSettings.created(request(MANAGED, "{}"), QUEUE));
        assertRefused(managed, () -> KafkaEventSourceSettings.created(request(MANAGED, "{}"), null));
        assertRefused(selfManaged, () -> KafkaEventSourceSettings.created(request(SELF_MANAGED, "{}"), QUEUE));
        assertRefused(selfManaged, () -> KafkaEventSourceSettings.created(request(SELF_MANAGED, "{}"), MSK));
    }

    // ─────────── Helpers ───────────

    private static EventSourceMapping mapping(String config) {
        EventSourceMapping mapping = new EventSourceMapping();
        mapping.setUuid("mapping-1");
        mapping.setEventSourceArn(MSK);
        mapping.setKafkaConfig(created(config));
        return mapping;
    }

    private static EventSourceMapping selfManaged(String config) {
        EventSourceMapping mapping = new EventSourceMapping();
        mapping.setUuid("mapping-1");
        mapping.setKafkaConfig(KafkaEventSourceSettings.created(request(SELF_MANAGED, config), null));
        return mapping;
    }

    private static KafkaEventSourceConfig created(String config) {
        return KafkaEventSourceSettings.created(request(MANAGED, config), MSK);
    }

    private static KafkaEventSourceConfig updated(EventSourceMapping mapping, String config) {
        String member = mapping.getEventSourceArn() == null ? SELF_MANAGED : MANAGED;
        return KafkaEventSourceSettings.updated(request(member, config), mapping);
    }

    private static Map<String, Object> registry(String registry) {
        return created("{'SchemaRegistryConfig':" + registry + "}").getSchemaRegistryConfig();
    }

    private static Map<String, Object> request(String member, String config) {
        return read("{'" + member + "':" + config + "}");
    }

    /** JSON with single quotes. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> read(String json) {
        return MAPPER.readValue(json.replace('\'', '"'), Map.class);
    }

    private static void assertRefused(String message, Executable call) {
        AwsException refusal = assertThrows(AwsException.class, call);
        assertEquals("InvalidParameterValueException", refusal.getErrorCode());
        assertEquals(message, refusal.getMessage());
    }
}
