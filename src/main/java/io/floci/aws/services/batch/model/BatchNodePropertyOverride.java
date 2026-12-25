package io.floci.aws.services.batch.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class BatchNodePropertyOverride {
    private String targetNodes;
    private BatchContainerOverrides containerOverrides;
    private Map<String, Object> consumableResourcePropertiesOverride;

    public String getTargetNodes() {
        return targetNodes;
    }

    public void setTargetNodes(String targetNodes) {
        this.targetNodes = targetNodes;
    }

    public BatchContainerOverrides getContainerOverrides() {
        return containerOverrides;
    }

    public void setContainerOverrides(BatchContainerOverrides containerOverrides) {
        this.containerOverrides = containerOverrides;
    }

    public Map<String, Object> getConsumableResourcePropertiesOverride() {
        return consumableResourcePropertiesOverride;
    }

    public void setConsumableResourcePropertiesOverride(Map<String, Object> consumableResourcePropertiesOverride) {
        this.consumableResourcePropertiesOverride = consumableResourcePropertiesOverride;
    }
}
