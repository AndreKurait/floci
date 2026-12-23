package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.model.ProvisionedPollerConfig;
import io.floci.aws.services.lambda.model.ScalingConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EventSourceMappingSettingsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:orders";
    private static final String MSK = "arn:aws:kafka:us-east-1:000000000000:cluster/c/abcd1234-5678";
    private static final String DOCUMENT_DB = "arn:aws:rds:us-east-1:000000000000:cluster:docs";
    private static final String BROKER = "arn:aws:mq:us-east-1:000000000000:broker:shop:b-1234";
    private static final String STREAM = "arn:aws:kinesis:us-east-1:000000000000:stream/s";
    /** A self-managed Kafka mapping has no event source ARN. */
    private static final String SELF_MANAGED_KAFKA = null;

    // ─────────── ProvisionedPollerConfig ───────────

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "none", value = {
        "arn:aws:sqs:us-east-1:000000000000:orders | {'MinimumPollers':200,'MaximumPollers':10000} | 200 | 10000 | none",
        "arn:aws:sqs:us-east-1:000000000000:orders | {'MaximumPollers':2} | 2 | 2 | none",
        "arn:aws:sqs:us-east-1:000000000000:orders | {'MinimumPollers':5} | 5 | 200 | none",
        "none | {'MaximumPollers':2000,'PollerGroupName':'group_1'} | 1 | 2000 | group_1",
        "none | {'MinimumPollers':1,'MaximumPollers':1,'PollerGroupName':''} | 1 | 1 | none",
    })
    void provisionedPollersFillInWhatIsLeftOut(String source, String config, int minimum, int maximum, String group) {
        ProvisionedPollerConfig pollers = provisionedPollers(source, config);

        assertEquals(minimum, pollers.getMinimumPollers());
        assertEquals(maximum, pollers.getMaximumPollers());
        assertEquals(group, pollers.getPollerGroupName());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{}", "{'MinimumPollers':null}"})
    void provisionedModeIsOffWithoutAMember(String config) {
        assertNull(provisionedPollers(QUEUE, config));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{'MinimumPollers':1} | ProvisionedPollerConfig.MinimumPollers must be between 2 and 200 (got 1)",
        "{'MinimumPollers':201} | ProvisionedPollerConfig.MinimumPollers must be between 2 and 200 (got 201)",
        "{'MaximumPollers':10001} | ProvisionedPollerConfig.MaximumPollers must be between 2 and 10000 (got 10001)",
        "{'MinimumPollers':5,'MaximumPollers':4} "
                + "| ProvisionedPollerConfig.MaximumPollers must be greater than or equal to MinimumPollers",
        "{'PollerGroupName':'g'} | ProvisionedPollerConfig.PollerGroupName is only supported for Amazon MSK and "
                + "self-managed Apache Kafka event source mappings",
    })
    void provisionedPollersOfAQueueHaveItsLimits(String config, String message) {
        assertRefused(message, () -> provisionedPollers(QUEUE, config));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{'MinimumPollers':0}", "{'MaximumPollers':2001}", "{'PollerGroupName':'a b'}"})
    void provisionedPollersOfKafkaHaveItsLimits(String config) {
        assertThrows(AwsException.class, () -> provisionedPollers(SELF_MANAGED_KAFKA, config));
        assertThrows(AwsException.class, () -> provisionedPollers(MSK, config));
    }

    @Test
    void aStreamHasNoProvisionedMode() {
        assertRefused("ProvisionedPollerConfig is only supported for Amazon SQS, Amazon MSK, and self-managed Apache "
                + "Kafka event source mappings", () -> provisionedPollers(STREAM, "{'MinimumPollers':2}"));
    }

    @Test
    void maximumConcurrencyAndProvisionedModeExcludeEachOther() {
        ProvisionedPollerConfig provisioned = new ProvisionedPollerConfig(2, 200, null);

        assertRefused("ScalingConfig and ProvisionedPollerConfig cannot be used at the same time",
                () -> EventSourceMappingSettings.requireOneWayToScale(new ScalingConfig(5), provisioned));
        assertDoesNotThrow(() -> EventSourceMappingSettings.requireOneWayToScale(null, provisioned));
        assertDoesNotThrow(() -> EventSourceMappingSettings.requireOneWayToScale(new ScalingConfig(5), null));
    }

    private static ProvisionedPollerConfig provisionedPollers(String source, String config) {
        return EventSourceMappingSettings.provisionedPollers(request("ProvisionedPollerConfig", config), source);
    }

    // ─────────── LoggingConfig ───────────

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "none", value = {
        "{'SystemLogLevel':'DEBUG'} | DEBUG",
        "{'SystemLogLevel':'INFO'} | INFO",
        "{'SystemLogLevel':'WARN'} | WARN",
        "{'SystemLogLevel':null} | none",
        "{} | none",
        "null | none",
    })
    void aKafkaMappingHasASystemLogLevel(String config, String level) {
        assertEquals(level, systemLogLevel(SELF_MANAGED_KAFKA, config));
        assertEquals(level, systemLogLevel(MSK, config));
    }

    @Test
    void anotherLogLevelOrSourceIsRefused() {
        assertRefused("LoggingConfig.SystemLogLevel must be DEBUG, INFO or WARN",
                () -> systemLogLevel(MSK, "{'SystemLogLevel':'ERROR'}"));
        assertRefused("LoggingConfig is only supported for Amazon MSK and self-managed Apache Kafka event source "
                + "mappings", () -> systemLogLevel(QUEUE, "{'SystemLogLevel':'INFO'}"));
    }

    private static String systemLogLevel(String source, String config) {
        return EventSourceMappingSettings.systemLogLevel(request("LoggingConfig", config), source);
    }

    // ─────────── DocumentDBEventSourceConfig ───────────

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{'DatabaseName':'shop','CollectionName':'orders','FullDocument':'UpdateLookup'} "
                + "| {'DatabaseName':'shop','CollectionName':'orders','FullDocument':'UpdateLookup'}",
        "{'DatabaseName':'shop'} | {'DatabaseName':'shop','FullDocument':'Default'}",
        "{} | {'FullDocument':'Default'}",
    })
    void aDocumentDbMappingNamesItsDatabaseAndCollection(String config, String expected) {
        assertEquals(request("m", expected).get("m"), documentDb(DOCUMENT_DB, config));
        assertNull(documentDb(DOCUMENT_DB, "null"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{'DatabaseName':''}", "{'DatabaseName':'a.b'}", "{'DatabaseName':'a b'}", "{'CollectionName':''}",
        "{'CollectionName':'system.users'}", "{'CollectionName':'$cmd'}", "{'CollectionName':'a$b'}",
        "{'FullDocument':'Always'}",
        "{'DatabaseName':'d123456789012345678901234567890123456789012345678901234567890123'}",
        "{'CollectionName':'c123456789012345678901234567890123456789012345678901234567'}",
    })
    void aNameOutsideTheLimitsOfTheApiIsRefused(String config) {
        assertEquals("ValidationException", assertThrows(AwsException.class, () -> documentDb(DOCUMENT_DB, config))
                .getErrorCode());
    }

    @Test
    void anotherSourceHasNoDatabase() {
        String message = "DocumentDBEventSourceConfig is only supported for Amazon DocumentDB event source mappings";

        assertRefused(message, () -> documentDb(QUEUE, "{}"));
        assertRefused(message, () -> documentDb(SELF_MANAGED_KAFKA, "{}"));
    }

    private static Map<String, String> documentDb(String source, String config) {
        return EventSourceMappingSettings.documentDb(request("DocumentDBEventSourceConfig", config), source);
    }

    // ─────────── Queues ───────────

    @Test
    void anAmazonMqMappingConsumesOneQueue() {
        assertEquals(List.of("orders"), queues(BROKER, "['orders']"));
        assertEquals(List.of("q".repeat(1000)), queues(BROKER, "['" + "q".repeat(1000) + "']"));
        assertNull(queues(BROKER, "null"));
        assertNull(queues(QUEUE, "null"));

        assertRefused("Queues must hold exactly one queue", () -> queues(BROKER, "['a','b']"));
        assertRefused("Queues must hold exactly one queue", () -> queues(BROKER, "[]"));
        assertRefused("Queues is only supported for Amazon MQ event source mappings", () -> queues(MSK, "['a']"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "[''] | ValidationException",
        "\"orders\" | SerializationException",
        "[1] | SerializationException",
    })
    void aQueueIsAName(String queues, String code) {
        assertEquals(code, assertThrows(AwsException.class, () -> queues(BROKER, queues)).getErrorCode());
        assertThrows(AwsException.class, () -> queues(BROKER, "['" + "q".repeat(1001) + "']"));
    }

    private static List<String> queues(String source, String queues) {
        return EventSourceMappingSettings.queues(request("Queues", queues), source);
    }

    // ─────────── Helpers ───────────

    /** A request with one member, given as JSON with single quotes. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> request(String member, String json) {
        return MAPPER.readValue("{\"" + member + "\":" + json.replace('\'', '"') + "}", Map.class);
    }

    private static void assertRefused(String message, Executable call) {
        AwsException refusal = assertThrows(AwsException.class, call);
        assertEquals("InvalidParameterValueException", refusal.getErrorCode());
        assertEquals(message, refusal.getMessage());
    }
}
