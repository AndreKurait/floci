package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

/**
 * The tag keys a flow log adds to its records for one kind of resource
 * ({@code TagFieldSpecification} of {@code CreateFlowLogs}).
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class FlowLogTagFieldSpecification {

    private String resourceType;     // network-interface | instance | auto-scaling-group
    private List<String> tagKeys = new ArrayList<>();

    public FlowLogTagFieldSpecification() {
    }

    public FlowLogTagFieldSpecification(String resourceType, List<String> tagKeys) {
        this.resourceType = resourceType;
        this.tagKeys = new ArrayList<>(tagKeys);
    }

    public String getResourceType() { return resourceType; }
    public void setResourceType(String resourceType) { this.resourceType = resourceType; }

    public List<String> getTagKeys() { return tagKeys; }
    public void setTagKeys(List<String> tagKeys) { this.tagKeys = tagKeys; }
}
