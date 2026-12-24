package io.floci.aws.services.athena.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** How the results of queries are encrypted in Amazon S3, and with which KMS key. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EncryptionConfiguration {

    @JsonProperty("EncryptionOption")
    private String encryptionOption;

    @JsonProperty("KmsKey")
    private String kmsKey;

    public EncryptionConfiguration() {}

    public EncryptionConfiguration(String encryptionOption, String kmsKey) {
        this.encryptionOption = encryptionOption;
        this.kmsKey = kmsKey;
    }

    public String getEncryptionOption() { return encryptionOption; }
    public void setEncryptionOption(String encryptionOption) { this.encryptionOption = encryptionOption; }
    public String getKmsKey() { return kmsKey; }
    public void setKmsKey(String kmsKey) { this.kmsKey = kmsKey; }
}
