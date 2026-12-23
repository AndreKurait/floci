package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A VPC endpoint service (AWS PrivateLink, provider side): the configuration an account offers
 * through its Network or Gateway Load Balancers, and the principals allowed to connect to it.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class VpcEndpointServiceConfiguration {

    private String serviceId;
    private String serviceName;
    /** {@code Interface} for a Network Load Balancer service, {@code GatewayLoadBalancer} otherwise. */
    private String serviceType;
    private String serviceState = "Available";
    private String region;
    private String ownerId;
    private boolean acceptanceRequired;
    private List<String> networkLoadBalancerArns = new ArrayList<>();
    private List<String> gatewayLoadBalancerArns = new ArrayList<>();
    private List<String> availabilityZones = new ArrayList<>();
    private List<String> supportedIpAddressTypes = new ArrayList<>();
    private List<String> supportedRegions = new ArrayList<>();
    private String privateDnsName;
    /** The TXT record name and value the provider would publish to verify {@link #privateDnsName}. */
    private String privateDnsVerificationName;
    private String privateDnsVerificationValue;
    @JsonDeserialize(using = VpcEndpointServicePermissionsDeserializer.class)
    private List<VpcEndpointServicePermission> allowedPrincipals = new ArrayList<>();
    /**
     * The principals allowed to create transit gateway attachments to the service, kept apart from
     * {@link #allowedPrincipals}: no check of who may connect to the service reads this list.
     */
    @JsonDeserialize(using = VpcEndpointServicePermissionsDeserializer.class)
    private List<VpcEndpointServicePermission> transitGatewayAttachmentPrincipals = new ArrayList<>();
    /** {@code ServiceOwner} once the provider has taken over the endpoint costs; absent while the endpoint owner pays. */
    private String payerResponsibility;
    private String clientToken;
    private Instant creationTime;

    public VpcEndpointServiceConfiguration() {}

    public VpcEndpointServiceConfiguration(String serviceId, boolean acceptanceRequired,
                                            List<String> networkLoadBalancerArns,
                                            List<String> gatewayLoadBalancerArns,
                                            List<String> supportedIpAddressTypes, List<String> supportedRegions,
                                            String privateDnsName, String privateDnsVerificationName,
                                            String privateDnsVerificationValue, Map<String, String> allowedPrincipals,
                                            String clientToken, Instant creationTime) {
        this.serviceId = serviceId;
        this.acceptanceRequired = acceptanceRequired;
        this.networkLoadBalancerArns = new ArrayList<>(networkLoadBalancerArns);
        this.gatewayLoadBalancerArns = new ArrayList<>(gatewayLoadBalancerArns);
        this.supportedIpAddressTypes = new ArrayList<>(supportedIpAddressTypes);
        this.supportedRegions = new ArrayList<>(supportedRegions);
        this.privateDnsName = privateDnsName;
        this.privateDnsVerificationName = privateDnsVerificationName;
        this.privateDnsVerificationValue = privateDnsVerificationValue;
        this.allowedPrincipals = VpcEndpointServicePermissionsDeserializer.fromMap(allowedPrincipals);
        this.clientToken = clientToken;
        this.creationTime = creationTime;
    }

    public String getServiceId() { return serviceId; }
    public void setServiceId(String serviceId) { this.serviceId = serviceId; }

    public String getServiceName() { return serviceName; }
    public void setServiceName(String serviceName) { this.serviceName = serviceName; }

    public String getServiceType() { return serviceType; }
    public void setServiceType(String serviceType) { this.serviceType = serviceType; }

    public String getServiceState() { return serviceState; }
    public void setServiceState(String serviceState) { this.serviceState = serviceState; }

    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }

    public String getOwnerId() { return ownerId; }
    public void setOwnerId(String ownerId) { this.ownerId = ownerId; }

    public boolean isAcceptanceRequired() { return acceptanceRequired; }
    public void setAcceptanceRequired(boolean acceptanceRequired) { this.acceptanceRequired = acceptanceRequired; }

    public List<String> getNetworkLoadBalancerArns() { return networkLoadBalancerArns; }
    public void setNetworkLoadBalancerArns(List<String> networkLoadBalancerArns) {
        this.networkLoadBalancerArns = networkLoadBalancerArns;
    }

    public List<String> getGatewayLoadBalancerArns() { return gatewayLoadBalancerArns; }
    public void setGatewayLoadBalancerArns(List<String> gatewayLoadBalancerArns) {
        this.gatewayLoadBalancerArns = gatewayLoadBalancerArns;
    }

    public List<String> getAvailabilityZones() { return availabilityZones; }
    public void setAvailabilityZones(List<String> availabilityZones) { this.availabilityZones = availabilityZones; }

    public List<String> getSupportedIpAddressTypes() { return supportedIpAddressTypes; }
    public void setSupportedIpAddressTypes(List<String> supportedIpAddressTypes) {
        this.supportedIpAddressTypes = supportedIpAddressTypes;
    }

    public List<String> getSupportedRegions() { return supportedRegions; }
    public void setSupportedRegions(List<String> supportedRegions) { this.supportedRegions = supportedRegions; }

    public String getPrivateDnsName() { return privateDnsName; }
    public void setPrivateDnsName(String privateDnsName) { this.privateDnsName = privateDnsName; }

    public String getPrivateDnsVerificationName() { return privateDnsVerificationName; }
    public void setPrivateDnsVerificationName(String privateDnsVerificationName) {
        this.privateDnsVerificationName = privateDnsVerificationName;
    }

    public String getPrivateDnsVerificationValue() { return privateDnsVerificationValue; }
    public void setPrivateDnsVerificationValue(String privateDnsVerificationValue) {
        this.privateDnsVerificationValue = privateDnsVerificationValue;
    }

    public List<VpcEndpointServicePermission> getAllowedPrincipals() { return allowedPrincipals; }
    public void setAllowedPrincipals(List<VpcEndpointServicePermission> allowedPrincipals) {
        this.allowedPrincipals = allowedPrincipals;
    }

    public List<VpcEndpointServicePermission> getTransitGatewayAttachmentPrincipals() {
        return transitGatewayAttachmentPrincipals;
    }
    public void setTransitGatewayAttachmentPrincipals(List<VpcEndpointServicePermission> principals) {
        this.transitGatewayAttachmentPrincipals = principals;
    }

    public String getPayerResponsibility() { return payerResponsibility; }
    public void setPayerResponsibility(String payerResponsibility) { this.payerResponsibility = payerResponsibility; }

    public String getClientToken() { return clientToken; }
    public void setClientToken(String clientToken) { this.clientToken = clientToken; }

    public Instant getCreationTime() { return creationTime; }
    public void setCreationTime(Instant creationTime) { this.creationTime = creationTime; }

    public String serviceId() { return serviceId; }
    public boolean acceptanceRequired() { return acceptanceRequired; }
    public List<String> networkLoadBalancerArns() { return List.copyOf(networkLoadBalancerArns); }
    public List<String> gatewayLoadBalancerArns() { return List.copyOf(gatewayLoadBalancerArns); }
    public List<String> supportedIpAddressTypes() { return List.copyOf(supportedIpAddressTypes); }
    public List<String> supportedRegions() { return List.copyOf(supportedRegions); }
    public String privateDnsName() { return privateDnsName; }
    public String privateDnsVerificationName() { return privateDnsVerificationName; }
    public String privateDnsVerificationValue() { return privateDnsVerificationValue; }
    public String clientToken() { return clientToken; }
    public Instant creationTime() { return creationTime; }

    public Map<String, String> allowedPrincipals() {
        Map<String, String> result = new LinkedHashMap<>();
        for (VpcEndpointServicePermission permission : allowedPrincipals) {
            result.put(permission.getPrincipal(), permission.permissionId(serviceId));
        }
        return Collections.unmodifiableMap(result);
    }
}
