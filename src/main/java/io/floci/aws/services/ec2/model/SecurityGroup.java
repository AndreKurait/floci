package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class SecurityGroup {

    private String groupId;
    private String groupName;
    private String description;
    private String vpcId;
    private String ownerId;
    private String region;
    private List<IpPermission> ipPermissions = new ArrayList<>();
    private List<IpPermission> ipPermissionsEgress = new ArrayList<>();
    private List<Tag> tags = new ArrayList<>();
    /** The group's own limit on its inbound or outbound rules (MaxRules); null keeps the account quota. */
    private Integer maxRules;
    /** The VPCs AssociateSecurityGroupVpc let the group be used in, beside its own. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<String> associatedVpcIds = new ArrayList<>();

    public SecurityGroup() {}

    public String getGroupId() { return groupId; }
    public void setGroupId(String groupId) { this.groupId = groupId; }

    public String getGroupName() { return groupName; }
    public void setGroupName(String groupName) { this.groupName = groupName; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getVpcId() { return vpcId; }
    public void setVpcId(String vpcId) { this.vpcId = vpcId; }

    public String getOwnerId() { return ownerId; }
    public void setOwnerId(String ownerId) { this.ownerId = ownerId; }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    public List<IpPermission> getIpPermissions() { return ipPermissions; }
    public void setIpPermissions(List<IpPermission> ipPermissions) { this.ipPermissions = ipPermissions; }

    public List<IpPermission> getIpPermissionsEgress() { return ipPermissionsEgress; }
    public void setIpPermissionsEgress(List<IpPermission> ipPermissionsEgress) { this.ipPermissionsEgress = ipPermissionsEgress; }

    public List<Tag> getTags() { return tags; }
    public void setTags(List<Tag> tags) { this.tags = tags; }

    public Integer getMaxRules() { return maxRules; }
    public void setMaxRules(Integer maxRules) { this.maxRules = maxRules; }

    public List<String> getAssociatedVpcIds() { return associatedVpcIds; }
    public void setAssociatedVpcIds(List<String> associatedVpcIds) {
        this.associatedVpcIds = associatedVpcIds == null ? new ArrayList<>() : associatedVpcIds;
    }

    /** Whether interfaces of the VPC may have the group: it was made there, or is associated with it. */
    public boolean usableIn(String vpc) {
        return Objects.equals(vpcId, vpc) || vpc != null && associatedVpcIds.contains(vpc);
    }

    /** Whether some VPC may have interfaces of both groups. */
    public boolean sharesVpcWith(SecurityGroup other) {
        return other.usableIn(vpcId) || associatedVpcIds.stream().anyMatch(other::usableIn);
    }
}
