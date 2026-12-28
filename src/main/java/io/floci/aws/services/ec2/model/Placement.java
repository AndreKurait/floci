package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Placement {

    private String availabilityZone;
    private String availabilityZoneId;
    private String tenancy = "default";
    private String groupName;
    // The id of the group, which one stored before its id was lacks, and the instance's partition of a partition group.
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String groupId;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer partitionNumber;
    private String hostId;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String affinity;

    public Placement() {}

    public Placement(Placement source) {
        this.availabilityZone = source.availabilityZone;
        this.availabilityZoneId = source.availabilityZoneId;
        this.tenancy = source.tenancy;
        this.groupName = source.groupName;
        this.groupId = source.groupId;
        this.partitionNumber = source.partitionNumber;
        this.hostId = source.hostId;
        this.affinity = source.affinity;
    }

    public Placement(String availabilityZone) {
        this.availabilityZone = availabilityZone;
    }

    public String getAvailabilityZone() { return availabilityZone; }
    public void setAvailabilityZone(String availabilityZone) { this.availabilityZone = availabilityZone; }

    public String getAvailabilityZoneId() { return availabilityZoneId; }
    public void setAvailabilityZoneId(String availabilityZoneId) { this.availabilityZoneId = availabilityZoneId; }

    public String getTenancy() { return tenancy; }
    public void setTenancy(String tenancy) { this.tenancy = tenancy; }

    public String getGroupName() { return groupName; }
    public void setGroupName(String groupName) { this.groupName = groupName; }

    public String getGroupId() { return groupId; }
    public void setGroupId(String groupId) { this.groupId = groupId; }

    public Integer getPartitionNumber() { return partitionNumber; }
    public void setPartitionNumber(Integer partitionNumber) { this.partitionNumber = partitionNumber; }

    public String getHostId() { return hostId; }
    public void setHostId(String hostId) { this.hostId = hostId; }

    public String getAffinity() { return affinity; }
    public void setAffinity(String affinity) { this.affinity = affinity; }
}
