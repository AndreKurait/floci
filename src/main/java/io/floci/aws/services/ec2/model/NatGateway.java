package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class NatGateway {

    private String clientToken;
    private String creationAccountId;
    private String creationAvailabilityZone;
    private Map<String, List<String>> creationParameters = new LinkedHashMap<>();
    private String natGatewayId;
    private String subnetId;
    private String vpcId;
    private String allocationId;
    private String state = "available";
    private String connectivityType = "public";
    private String failureCode;
    private String failureMessage;
    private Instant createTime;
    private String region;
    private List<NatGatewayAddress> natGatewayAddresses = new ArrayList<>();
    private List<Tag> tags = new ArrayList<>();
    /** Null for a zonal gateway. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String availabilityMode;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String autoProvisionZones;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String autoScalingIps;
    /** The route table that is a regional gateway's own. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String routeTableId;

    public NatGateway() {}

    public NatGateway(NatGateway source) {
        natGatewayId = source.natGatewayId;
        subnetId = source.subnetId;
        vpcId = source.vpcId;
        allocationId = source.allocationId;
        state = source.state;
        connectivityType = source.connectivityType;
        failureCode = source.failureCode;
        failureMessage = source.failureMessage;
        createTime = source.createTime;
        region = source.region;
        availabilityMode = source.availabilityMode;
        autoProvisionZones = source.autoProvisionZones;
        autoScalingIps = source.autoScalingIps;
        routeTableId = source.routeTableId;
        clientToken = source.clientToken;
        creationAccountId = source.creationAccountId;
        creationAvailabilityZone = source.creationAvailabilityZone;
        source.creationParameters.forEach((name, values) ->
                creationParameters.put(name, new ArrayList<>(values)));
        for (NatGatewayAddress original : source.natGatewayAddresses) {
            NatGatewayAddress address = new NatGatewayAddress();
            address.setAllocationId(original.getAllocationId());
            address.setAssociationId(original.getAssociationId());
            address.setNetworkInterfaceId(original.getNetworkInterfaceId());
            address.setPrivateIp(original.getPrivateIp());
            address.setPublicIp(original.getPublicIp());
            address.setPrimary(original.isPrimary());
            address.setStatus(original.getStatus());
            address.setAvailabilityZone(original.getAvailabilityZone());
            address.setAvailabilityZoneId(original.getAvailabilityZoneId());
            natGatewayAddresses.add(address);
        }
        source.tags.forEach(tag -> tags.add(new Tag(tag.getKey(), tag.getValue())));
    }

    public String getClientToken() { return clientToken; }
    public void setClientToken(String clientToken) { this.clientToken = clientToken; }

    public String getCreationAccountId() { return creationAccountId; }
    public void setCreationAccountId(String creationAccountId) { this.creationAccountId = creationAccountId; }

    public String getCreationAvailabilityZone() { return creationAvailabilityZone; }
    public void setCreationAvailabilityZone(String zone) { this.creationAvailabilityZone = zone; }

    public Map<String, List<String>> getCreationParameters() { return creationParameters; }
    public void setCreationParameters(Map<String, List<String>> parameters) {
        creationParameters = new LinkedHashMap<>();
        parameters.forEach((name, values) -> creationParameters.put(name, new ArrayList<>(values)));
    }

    public String getNatGatewayId() { return natGatewayId; }
    public void setNatGatewayId(String natGatewayId) { this.natGatewayId = natGatewayId; }

    public String getSubnetId() { return subnetId; }
    public void setSubnetId(String subnetId) { this.subnetId = subnetId; }

    public String getVpcId() { return vpcId; }
    public void setVpcId(String vpcId) { this.vpcId = vpcId; }

    public String getAllocationId() { return allocationId; }
    public void setAllocationId(String allocationId) { this.allocationId = allocationId; }

    public String getState() { return state; }
    public void setState(String state) { this.state = state; }

    public String getFailureCode() { return failureCode; }
    public void setFailureCode(String failureCode) { this.failureCode = failureCode; }

    public String getFailureMessage() { return failureMessage; }
    public void setFailureMessage(String failureMessage) { this.failureMessage = failureMessage; }

    public String getConnectivityType() { return connectivityType; }
    public void setConnectivityType(String connectivityType) { this.connectivityType = connectivityType; }

    public Instant getCreateTime() { return createTime; }
    public void setCreateTime(Instant createTime) { this.createTime = createTime; }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    public List<NatGatewayAddress> getNatGatewayAddresses() { return natGatewayAddresses; }
    public void setNatGatewayAddresses(List<NatGatewayAddress> natGatewayAddresses) { this.natGatewayAddresses = natGatewayAddresses; }

    public List<Tag> getTags() { return tags; }
    public void setTags(List<Tag> tags) { this.tags = tags; }

    public String getAvailabilityMode() { return availabilityMode; }
    public void setAvailabilityMode(String availabilityMode) { this.availabilityMode = availabilityMode; }

    public String getAutoProvisionZones() { return autoProvisionZones; }
    /** A record may hold it as a truth value, and then has none for the Elastic IPs, which follow the zones. */
    public void setAutoProvisionZones(String autoProvisionZones) {
        this.autoProvisionZones = switch (autoProvisionZones) {
            case "true" -> "enabled";
            case "false" -> "disabled";
            case null, default -> autoProvisionZones;
        };
    }

    public String getAutoScalingIps() { return autoScalingIps == null ? autoProvisionZones : autoScalingIps; }
    public void setAutoScalingIps(String autoScalingIps) { this.autoScalingIps = autoScalingIps; }

    public String getRouteTableId() { return routeTableId; }
    public void setRouteTableId(String routeTableId) { this.routeTableId = routeTableId; }

    /** Whether the gateway is one of its VPC, in none of its subnets. */
    public boolean regional() { return "regional".equals(availabilityMode); }

    /** Whether the gateway has an Elastic IP of its own in each zone where its VPC has a network interface. */
    public boolean followsItsVpc() {
        return regional() && "enabled".equals(autoProvisionZones) && !"failed".equals(state);
    }
}
