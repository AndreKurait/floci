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

    public ResultConfiguration() {}

    public ResultConfiguration(String outputLocation) {
        this(outputLocation, null);
    }

    public ResultConfiguration(String outputLocation, EncryptionConfiguration encryptionConfiguration) {
        this.outputLocation = outputLocation;
        this.encryptionConfiguration = encryptionConfiguration;
    }

    public String getOutputLocation() { return outputLocation; }
    public void setOutputLocation(String outputLocation) { this.outputLocation = outputLocation; }
    public EncryptionConfiguration getEncryptionConfiguration() { return encryptionConfiguration; }
    public void setEncryptionConfiguration(EncryptionConfiguration encryptionConfiguration) {
        this.encryptionConfiguration = encryptionConfiguration;
    }
}
