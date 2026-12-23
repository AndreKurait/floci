package io.floci.aws.services.apigateway.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class CustomDomain {
    private String domainName;
    private String certificateName;
    private String certificateArn;
    private String certificateUploadDate;
    private String regionalDomainName;
    private String regionalHostedZoneId;
    private String regionalCertificateName;
    private String regionalCertificateArn;
    private String distributionDomainName;
    private String distributionHostedZoneId;
    private String endpointConfigurationType; // REGIONAL or EDGE
    private String ipAddressType; // ipv4 or dualstack, null until a request sets it
    private String domainNameStatus; // AVAILABLE, UPDATING, PENDING
    private String securityPolicy;
    private String routingMode;
    private String endpointAccessMode;
    private String ownershipVerificationCertificateArn;
    private String mutualTlsTruststoreUri;
    private String mutualTlsTruststoreVersion;
    private Map<String, String> tags;

    public CustomDomain() {
        this.domainNameStatus = "AVAILABLE";
        this.endpointConfigurationType = "REGIONAL";
        this.securityPolicy = "TLS_1_2";
    }

    public String getDomainName() { return domainName; }
    public void setDomainName(String domainName) { this.domainName = domainName; }

    public String getCertificateName() { return certificateName; }
    public void setCertificateName(String certificateName) { this.certificateName = certificateName; }

    public String getCertificateArn() { return certificateArn; }
    public void setCertificateArn(String certificateArn) { this.certificateArn = certificateArn; }

    public String getCertificateUploadDate() { return certificateUploadDate; }
    public void setCertificateUploadDate(String certificateUploadDate) { this.certificateUploadDate = certificateUploadDate; }

    public String getRegionalDomainName() { return regionalDomainName; }
    public void setRegionalDomainName(String regionalDomainName) { this.regionalDomainName = regionalDomainName; }

    public String getRegionalHostedZoneId() { return regionalHostedZoneId; }
    public void setRegionalHostedZoneId(String regionalHostedZoneId) { this.regionalHostedZoneId = regionalHostedZoneId; }

    public String getRegionalCertificateName() { return regionalCertificateName; }
    public void setRegionalCertificateName(String regionalCertificateName) { this.regionalCertificateName = regionalCertificateName; }

    public String getRegionalCertificateArn() { return regionalCertificateArn; }
    public void setRegionalCertificateArn(String regionalCertificateArn) { this.regionalCertificateArn = regionalCertificateArn; }

    public String getDistributionDomainName() { return distributionDomainName; }
    public void setDistributionDomainName(String distributionDomainName) { this.distributionDomainName = distributionDomainName; }

    public String getDistributionHostedZoneId() { return distributionHostedZoneId; }
    public void setDistributionHostedZoneId(String distributionHostedZoneId) { this.distributionHostedZoneId = distributionHostedZoneId; }

    public String getEndpointConfigurationType() { return endpointConfigurationType; }
    public void setEndpointConfigurationType(String endpointConfigurationType) { this.endpointConfigurationType = endpointConfigurationType; }

    public String getIpAddressType() { return ipAddressType; }
    public void setIpAddressType(String ipAddressType) { this.ipAddressType = ipAddressType; }

    public String getDomainNameStatus() { return domainNameStatus; }
    public void setDomainNameStatus(String domainNameStatus) { this.domainNameStatus = domainNameStatus; }

    public String getSecurityPolicy() { return securityPolicy; }
    public void setSecurityPolicy(String securityPolicy) { this.securityPolicy = securityPolicy; }

    public String getRoutingMode() { return routingMode; }
    public void setRoutingMode(String routingMode) { this.routingMode = routingMode; }

    public String getEndpointAccessMode() { return endpointAccessMode; }
    public void setEndpointAccessMode(String endpointAccessMode) { this.endpointAccessMode = endpointAccessMode; }

    public String getOwnershipVerificationCertificateArn() { return ownershipVerificationCertificateArn; }
    public void setOwnershipVerificationCertificateArn(String ownershipVerificationCertificateArn) {
        this.ownershipVerificationCertificateArn = ownershipVerificationCertificateArn;
    }

    public String getMutualTlsTruststoreUri() { return mutualTlsTruststoreUri; }
    public void setMutualTlsTruststoreUri(String mutualTlsTruststoreUri) {
        this.mutualTlsTruststoreUri = mutualTlsTruststoreUri;
    }

    public String getMutualTlsTruststoreVersion() { return mutualTlsTruststoreVersion; }
    public void setMutualTlsTruststoreVersion(String mutualTlsTruststoreVersion) {
        this.mutualTlsTruststoreVersion = mutualTlsTruststoreVersion;
    }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }
}
