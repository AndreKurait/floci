package io.floci.aws.services.memorydb.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/** The subnets a cluster's nodes may be placed in, all in one VPC. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class SubnetGroup {

    private String name;
    private String arn;
    private String description;
    /** Taken from the subnets, as the request names none. */
    private String vpcId;
    /** Subnet id to Availability Zone name, in the order the subnets were given. */
    private Map<String, String> subnetAvailabilityZones = new LinkedHashMap<>();
    private Map<String, String> tags = new LinkedHashMap<>();

    public SubnetGroup() {}

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getArn() { return arn; }
    public void setArn(String arn) { this.arn = arn; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getVpcId() { return vpcId; }
    public void setVpcId(String vpcId) { this.vpcId = vpcId; }

    public Map<String, String> getSubnetAvailabilityZones() { return subnetAvailabilityZones; }
    public void setSubnetAvailabilityZones(Map<String, String> subnetAvailabilityZones) {
        this.subnetAvailabilityZones = subnetAvailabilityZones != null
                ? new LinkedHashMap<>(subnetAvailabilityZones) : new LinkedHashMap<>();
    }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) {
        this.tags = tags != null ? tags : new LinkedHashMap<>();
    }
}
