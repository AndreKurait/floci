package io.floci.aws.services.ec2.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

/**
 * The {@code DnsOptions} of a VPC endpoint: what {@code CreateVpcEndpoint} and
 * {@code ModifyVpcEndpoint} take as {@code DnsOptionsSpecification} and
 * {@code DescribeVpcEndpoints} returns as {@code DnsOptions}. Floci stores the choices and reports
 * them back; it creates no private hosted zones from them.
 *
 * @see <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DnsOptionsSpecification.html">DnsOptionsSpecification</a>
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class VpcEndpointDnsOptions {

    private String dnsRecordIpType;
    private Boolean privateDnsOnlyForInboundResolverEndpoint;
    private String privateDnsPreference;
    private List<String> privateDnsSpecifiedDomains = new ArrayList<>();

    public VpcEndpointDnsOptions() {}

    public String getDnsRecordIpType() { return dnsRecordIpType; }
    public void setDnsRecordIpType(String dnsRecordIpType) { this.dnsRecordIpType = dnsRecordIpType; }

    public Boolean getPrivateDnsOnlyForInboundResolverEndpoint() { return privateDnsOnlyForInboundResolverEndpoint; }
    public void setPrivateDnsOnlyForInboundResolverEndpoint(Boolean privateDnsOnlyForInboundResolverEndpoint) {
        this.privateDnsOnlyForInboundResolverEndpoint = privateDnsOnlyForInboundResolverEndpoint;
    }

    public String getPrivateDnsPreference() { return privateDnsPreference; }
    public void setPrivateDnsPreference(String privateDnsPreference) { this.privateDnsPreference = privateDnsPreference; }

    public List<String> getPrivateDnsSpecifiedDomains() { return privateDnsSpecifiedDomains; }
    public void setPrivateDnsSpecifiedDomains(List<String> privateDnsSpecifiedDomains) {
        this.privateDnsSpecifiedDomains = privateDnsSpecifiedDomains;
    }

    /** True when the caller named none of the four members. */
    @JsonIgnore
    public boolean isEmpty() {
        return dnsRecordIpType == null && privateDnsOnlyForInboundResolverEndpoint == null
                && privateDnsPreference == null && privateDnsSpecifiedDomains.isEmpty();
    }
}
