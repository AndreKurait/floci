package io.floci.aws.services.bedrockagentcorecontrol.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;

/** A target attached to an AgentCore gateway. Metadata only — no real routing. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class GatewayTarget {

    private String targetId;
    private String name;
    private String status;
    private JsonNode targetConfiguration;
    private String description;
    private JsonNode settings;
    private String clientToken;
    private Instant createdAt;
    private Instant updatedAt;

    public String getTargetId() {
        return targetId;
    }

    public void setTargetId(String targetId) {
        this.targetId = targetId;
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

    /** What a client speaks to the target, by the kind of its configuration. */
    public String protocolType() {
        return targetConfiguration != null && targetConfiguration.has("http") ? "HTTP" : "MCP";
    }

    public JsonNode getTargetConfiguration() {
        return targetConfiguration;
    }

    public void setTargetConfiguration(JsonNode targetConfiguration) {
        this.targetConfiguration = targetConfiguration;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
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

    /** The members a request gives that Floci keeps and returns without acting on them, by their API names. */
    public JsonNode getSettings() {
        return settings;
    }

    public void setSettings(JsonNode settings) {
        this.settings = settings;
    }

    public String getClientToken() {
        return clientToken;
    }

    public void setClientToken(String clientToken) {
        this.clientToken = clientToken;
    }
}
