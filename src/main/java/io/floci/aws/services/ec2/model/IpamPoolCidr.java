package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class IpamPoolCidr {

    /** Null for a CIDR provisioned before these had an ID. */
    private String ipamPoolCidrId;
    private String cidr;
    private String state;
    /** Idempotency token of the ProvisionIpamPoolCidr call that created this CIDR. */
    private String clientToken;

    public IpamPoolCidr() {}

    public IpamPoolCidr(String cidr, String state) {
        this.cidr = cidr;
        this.state = state;
    }

    public String getIpamPoolCidrId() { return ipamPoolCidrId; }
    public void setIpamPoolCidrId(String ipamPoolCidrId) { this.ipamPoolCidrId = ipamPoolCidrId; }

    public String getCidr() { return cidr; }
    public void setCidr(String cidr) { this.cidr = cidr; }

    public String getState() { return state; }
    public void setState(String state) { this.state = state; }

    public String getClientToken() { return clientToken; }
    public void setClientToken(String clientToken) { this.clientToken = clientToken; }
}
