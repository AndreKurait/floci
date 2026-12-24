package io.floci.aws.services.athena.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ResultConfiguration {

    @JsonProperty("OutputLocation")
    private String outputLocation;

    @JsonProperty("EncryptionConfiguration")
    private EncryptionConfiguration encryptionConfiguration;

    @JsonProperty("ExpectedBucketOwner")
    private String expectedBucketOwner;

    @JsonProperty("AclConfiguration")
    private AclConfiguration aclConfiguration;

    public ResultConfiguration() {}

    public ResultConfiguration(String outputLocation) {
        this(outputLocation, null);
    }

    public ResultConfiguration(String outputLocation, EncryptionConfiguration encryptionConfiguration) {
        this(outputLocation, encryptionConfiguration, null, null);
    }

    public ResultConfiguration(String outputLocation, EncryptionConfiguration encryptionConfiguration,
                               String expectedBucketOwner, AclConfiguration aclConfiguration) {
        this.outputLocation = outputLocation;
        this.encryptionConfiguration = encryptionConfiguration;
        this.expectedBucketOwner = expectedBucketOwner;
        this.aclConfiguration = aclConfiguration;
    }

    public String getOutputLocation() { return outputLocation; }
    public void setOutputLocation(String outputLocation) { this.outputLocation = outputLocation; }
    public EncryptionConfiguration getEncryptionConfiguration() { return encryptionConfiguration; }
    public void setEncryptionConfiguration(EncryptionConfiguration encryptionConfiguration) {
        this.encryptionConfiguration = encryptionConfiguration;
    }
    public String getExpectedBucketOwner() { return expectedBucketOwner; }
    public void setExpectedBucketOwner(String expectedBucketOwner) { this.expectedBucketOwner = expectedBucketOwner; }
    public AclConfiguration getAclConfiguration() { return aclConfiguration; }
    public void setAclConfiguration(AclConfiguration aclConfiguration) { this.aclConfiguration = aclConfiguration; }
}
