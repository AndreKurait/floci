package io.floci.aws.services.bedrockagentcorecontrol.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/** An AgentCore memory resource. Metadata registry only — no real recall. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Memory {

    private String memoryId;
    private String name;
    private String status;
    private String description;
    private Integer eventExpiryDuration;
    private String encryptionKeyArn;
    private String memoryExecutionRoleArn;
    private Instant createdAt;
    private Instant updatedAt;
    private String accountId;
    private String clientToken;
    private JsonNode indexedKeys;
    private JsonNode namespaceKeys;
    private JsonNode streamDeliveryResources;
    private volatile Map<String, String> tags = new HashMap<>();

    public String getMemoryId() {
        return memoryId;
    }

    public void setMemoryId(String memoryId) {
        this.memoryId = memoryId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public Integer getEventExpiryDuration() {
        return eventExpiryDuration;
    }

    public void setEventExpiryDuration(Integer eventExpiryDuration) {
        this.eventExpiryDuration = eventExpiryDuration;
    }

    public String getEncryptionKeyArn() {
        return encryptionKeyArn;
    }

    public void setEncryptionKeyArn(String encryptionKeyArn) {
        this.encryptionKeyArn = encryptionKeyArn;
    }

    public String getMemoryExecutionRoleArn() {
        return memoryExecutionRoleArn;
    }

    public void setMemoryExecutionRoleArn(String memoryExecutionRoleArn) {
        this.memoryExecutionRoleArn = memoryExecutionRoleArn;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public String getAccountId() {
        return accountId;
    }

    public void setAccountId(String accountId) {
        this.accountId = accountId;
    }

    public String getClientToken() {
        return clientToken;
    }

    public void setClientToken(String clientToken) {
        this.clientToken = clientToken;
    }

    public JsonNode getIndexedKeys() {
        return indexedKeys;
    }

    public void setIndexedKeys(JsonNode indexedKeys) {
        this.indexedKeys = indexedKeys;
    }

    public JsonNode getNamespaceKeys() {
        return namespaceKeys;
    }

    public void setNamespaceKeys(JsonNode namespaceKeys) {
        this.namespaceKeys = namespaceKeys;
    }

    public JsonNode getStreamDeliveryResources() {
        return streamDeliveryResources;
    }

    public void setStreamDeliveryResources(JsonNode streamDeliveryResources) {
        this.streamDeliveryResources = streamDeliveryResources;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags;
    }
}
