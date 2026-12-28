package io.floci.aws.services.batch.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public class BatchNodeRangeProperty {
    private String targetNodes;
    private BatchContainerProperties container;
    private Map<String, Object> consumableResourceProperties;
    private List<String> instanceTypes = new ArrayList<>();

    public String getTargetNodes() {
        return targetNodes;
    }

    public void setTargetNodes(String targetNodes) {
        this.targetNodes = targetNodes;
    }

    public BatchContainerProperties getContainer() {
        return container;
    }

    public void setContainer(BatchContainerProperties container) {
        this.container = container;
    }

    public Map<String, Object> getConsumableResourceProperties() {
        return consumableResourceProperties;
    }

    public void setConsumableResourceProperties(Map<String, Object> consumableResourceProperties) {
        this.consumableResourceProperties = consumableResourceProperties;
    }

    public List<String> getInstanceTypes() {
        return instanceTypes;
    }

    public void setInstanceTypes(List<String> instanceTypes) {
        this.instanceTypes = instanceTypes != null ? instanceTypes : new ArrayList<>();
    }
}
