package io.floci.aws.services.iam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/** A key a SAML provider's encrypted assertions are read with. IAM returns its ID and the time, never the key. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class SAMLPrivateKey {
    private String keyId;
    private String privateKey;
    private Instant timestamp;

    public SAMLPrivateKey() {}

    public SAMLPrivateKey(String keyId, String privateKey, Instant timestamp) {
        this.keyId = keyId;
        this.privateKey = privateKey;
        this.timestamp = timestamp;
    }

    public String getKeyId() { return keyId; }
    public void setKeyId(String keyId) { this.keyId = keyId; }
    public String getPrivateKey() { return privateKey; }
    public void setPrivateKey(String privateKey) { this.privateKey = privateKey; }
    public Instant getTimestamp() { return timestamp; }
    public void setTimestamp(Instant timestamp) { this.timestamp = timestamp; }
}
