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
}
