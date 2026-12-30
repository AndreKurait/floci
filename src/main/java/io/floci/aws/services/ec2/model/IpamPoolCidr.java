package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class IpamPoolCidr {

    private String cidr;
    private String state;
    /** Null for a CIDR of an earlier version. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String ipamPoolCidrId;
    /** The length asked for, where no block of it was free and {@link #cidr} is therefore null. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer netmaskLength;
    /** Idempotency token of the ProvisionIpamPoolCidr call that created this CIDR. */
    private String clientToken;
    /** Why the pool did not get the CIDR, or kept it when it was to be deprovisioned. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String failureReason;

    public IpamPoolCidr() {}

    public IpamPoolCidr(String cidr, String state) {
        this.cidr = cidr;
        this.state = state;
    }

    public String getCidr() { return cidr; }
    public void setCidr(String cidr) { this.cidr = cidr; }

    public String getState() { return state; }
    public void setState(String state) { this.state = state; }

    public String getIpamPoolCidrId() { return ipamPoolCidrId; }
    public void setIpamPoolCidrId(String ipamPoolCidrId) { this.ipamPoolCidrId = ipamPoolCidrId; }

    public Integer getNetmaskLength() { return netmaskLength; }
    public void setNetmaskLength(Integer netmaskLength) { this.netmaskLength = netmaskLength; }

    public String getClientToken() { return clientToken; }
    public void setClientToken(String clientToken) { this.clientToken = clientToken; }

    public String getFailureReason() { return failureReason; }
    public void setFailureReason(String failureReason) { this.failureReason = failureReason; }
}
