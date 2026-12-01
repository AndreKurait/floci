package io.floci.aws.services.opensearch.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * Encryption-at-rest control-plane options. The native OpenSearch service establishes an authorized,
 * domain-constrained KMS grant and retains the selected key ARN. The underlying Docker volume is not
 * encrypted; real AWS backs the domain with encrypted storage. Once enabled, encryption cannot be disabled
 * or switched to another key.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class EncryptionAtRestOptions {

    @JsonProperty("Enabled")
    private boolean enabled = false;

    @JsonProperty("KmsKeyId")
    private String kmsKeyId;

    public EncryptionAtRestOptions() {}

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getKmsKeyId() {
        return kmsKeyId;
    }

    public void setKmsKeyId(String kmsKeyId) {
        this.kmsKeyId = kmsKeyId;
    }
}
