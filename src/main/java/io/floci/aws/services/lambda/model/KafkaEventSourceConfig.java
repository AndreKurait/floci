package io.floci.aws.services.lambda.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * The settings of an event source mapping to a Kafka cluster: the consumer group it was created with, {@code null} for
 * one of its own, and the schema registry its records are validated against, {@code null} for none. Floci stores and
 * returns them; it does not poll Kafka.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class KafkaEventSourceConfig {

    private String consumerGroupId;
    private Map<String, Object> schemaRegistryConfig;

    public KafkaEventSourceConfig() {
    }

    public KafkaEventSourceConfig(String consumerGroupId, Map<String, Object> schemaRegistryConfig) {
        this.consumerGroupId = consumerGroupId;
        this.schemaRegistryConfig = schemaRegistryConfig;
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
}
