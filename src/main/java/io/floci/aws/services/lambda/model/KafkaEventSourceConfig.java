package io.floci.aws.services.lambda.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * The settings of an event source mapping to a Kafka cluster: the consumer group it was created with, {@code null} for
 * one of its own, the schema registry its records are validated against, {@code null} for none, and for a self-managed
 * cluster the mode it consumes them in, {@code null} for the default. Floci stores and returns them; it does not poll
 * Kafka.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class KafkaEventSourceConfig {

    private String consumerGroupId;
    private Map<String, Object> schemaRegistryConfig;
    private String consumptionMode;

    public KafkaEventSourceConfig() {
    }

    public KafkaEventSourceConfig(String consumerGroupId, Map<String, Object> schemaRegistryConfig,
                                  String consumptionMode) {
        this.consumerGroupId = consumerGroupId;
        this.schemaRegistryConfig = schemaRegistryConfig;
        this.consumptionMode = consumptionMode;
    }

    public String getConsumerGroupId() {
        return consumerGroupId;
    }

    public void setConsumerGroupId(String consumerGroupId) {
        this.consumerGroupId = consumerGroupId;
    }

    public Map<String, Object> getSchemaRegistryConfig() {
        return schemaRegistryConfig;
    }

    public void setSchemaRegistryConfig(Map<String, Object> schemaRegistryConfig) {
        this.schemaRegistryConfig = schemaRegistryConfig;
    }

    public String getConsumptionMode() {
        return consumptionMode;
    }

    public void setConsumptionMode(String consumptionMode) {
        this.consumptionMode = consumptionMode;
    }
}
