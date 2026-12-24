package io.floci.aws.services.athena.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
public class ResultConfigurationUpdates {

    @JsonProperty("OutputLocation")
    private String outputLocation;

    @JsonProperty("RemoveOutputLocation")
    private Boolean removeOutputLocation;

    @JsonProperty("EncryptionConfiguration")
    private EncryptionConfiguration encryptionConfiguration;

    @JsonProperty("RemoveEncryptionConfiguration")
    private Boolean removeEncryptionConfiguration;

    @JsonProperty("ExpectedBucketOwner")
    private String expectedBucketOwner;

    @JsonProperty("RemoveExpectedBucketOwner")
    private Boolean removeExpectedBucketOwner;

    @JsonProperty("AclConfiguration")
    private AclConfiguration aclConfiguration;

    @JsonProperty("RemoveAclConfiguration")
    private Boolean removeAclConfiguration;

    public ResultConfigurationUpdates() {}

    public String getOutputLocation() { return outputLocation; }
    public void setOutputLocation(String outputLocation) { this.outputLocation = outputLocation; }
    public Boolean getRemoveOutputLocation() { return removeOutputLocation; }
    public void setRemoveOutputLocation(Boolean removeOutputLocation) {
        this.removeOutputLocation = removeOutputLocation;
    }
    public EncryptionConfiguration getEncryptionConfiguration() { return encryptionConfiguration; }
    public void setEncryptionConfiguration(EncryptionConfiguration encryptionConfiguration) {
        this.encryptionConfiguration = encryptionConfiguration;
    }
    public Boolean getRemoveEncryptionConfiguration() { return removeEncryptionConfiguration; }
    public void setRemoveEncryptionConfiguration(Boolean removeEncryptionConfiguration) {
        this.removeEncryptionConfiguration = removeEncryptionConfiguration;
    }
    public String getExpectedBucketOwner() { return expectedBucketOwner; }
    public void setExpectedBucketOwner(String expectedBucketOwner) { this.expectedBucketOwner = expectedBucketOwner; }
    public Boolean getRemoveExpectedBucketOwner() { return removeExpectedBucketOwner; }
    public void setRemoveExpectedBucketOwner(Boolean removeExpectedBucketOwner) {
        this.removeExpectedBucketOwner = removeExpectedBucketOwner;
    }
    public AclConfiguration getAclConfiguration() { return aclConfiguration; }
    public void setAclConfiguration(AclConfiguration aclConfiguration) { this.aclConfiguration = aclConfiguration; }
    public Boolean getRemoveAclConfiguration() { return removeAclConfiguration; }
    public void setRemoveAclConfiguration(Boolean removeAclConfiguration) {
        this.removeAclConfiguration = removeAclConfiguration;
    }
}
