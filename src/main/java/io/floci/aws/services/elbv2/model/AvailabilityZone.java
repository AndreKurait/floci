package io.floci.aws.services.elbv2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class AvailabilityZone {

    private String subnetId;
    private String zoneName;
    /** The address of the load balancer's node in this subnet, with addresses in the VPC on; never reported. */
    private String nodeAddress;
    /** The Elastic IP of a {@code SubnetMappings} entry, with its address and the association that EC2 reports. */
    private String allocationId;
    private String ipAddress;
    private String associationId;
    private String privateIpv4Address;
    private String ipv6Address;

    public AvailabilityZone() {}

    public String getSubnetId() { return subnetId; }
    public void setSubnetId(String subnetId) { this.subnetId = subnetId; }

    public String getZoneName() { return zoneName; }
    public void setZoneName(String zoneName) { this.zoneName = zoneName; }

    public String getNodeAddress() { return nodeAddress; }
    public void setNodeAddress(String nodeAddress) { this.nodeAddress = nodeAddress; }

    public String getAllocationId() { return allocationId; }
    public void setAllocationId(String allocationId) { this.allocationId = allocationId; }

    public String getIpAddress() { return ipAddress; }
    public void setIpAddress(String ipAddress) { this.ipAddress = ipAddress; }

    public String getAssociationId() { return associationId; }
    public void setAssociationId(String associationId) { this.associationId = associationId; }

    public String getPrivateIpv4Address() { return privateIpv4Address; }
    public void setPrivateIpv4Address(String privateIpv4Address) { this.privateIpv4Address = privateIpv4Address; }

    public String getIpv6Address() { return ipv6Address; }
    public void setIpv6Address(String ipv6Address) { this.ipv6Address = ipv6Address; }
}
