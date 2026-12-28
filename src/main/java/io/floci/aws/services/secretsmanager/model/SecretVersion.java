package io.floci.aws.services.secretsmanager.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class SecretVersion {

    private String versionId;
    private String secretString;
    private String secretBinary;
    private List<String> versionStages;
    private Instant createdDate;
    private Instant lastAccessedDate;
    @JsonAlias("encryptionKeyArn")
    private String kmsKey;
    private String previousKmsKey;

    public SecretVersion() {
    }

    public String getVersionId() {
        return versionId;
    }

    public void setVersionId(String versionId) {
        this.versionId = versionId;
    }

    public String getSecretString() {
        return secretString;
    }

    public void setSecretString(String secretString) {
        this.secretString = secretString;
    }

    public String getSecretBinary() {
        return secretBinary;
    }

    public void setSecretBinary(String secretBinary) {
        this.secretBinary = secretBinary;
    }

    public List<String> getVersionStages() {
        return versionStages;
    }

    public void setVersionStages(List<String> versionStages) {
        this.versionStages = versionStages;
    }

    public Instant getCreatedDate() {
        return createdDate;
    }

    public void setCreatedDate(Instant createdDate) {
        this.createdDate = createdDate;
    }

    public Instant getLastAccessedDate() {
        return lastAccessedDate;
    }

    public void setLastAccessedDate(Instant lastAccessedDate) {
        this.lastAccessedDate = lastAccessedDate;
    }

    /**
     * The key the value was encrypted with as it was stored, by its ARN, or {@code alias/aws/secretsmanager} for the
     * AWS managed key; null for a version with no value, or one stored before its key was recorded.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getKmsKey() {
        return kmsKey;
    }

    public void setKmsKey(String kmsKey) {
        this.kmsKey = kmsKey;
    }

    /**
     * The key the value was encrypted with before the secret's key changed and it was encrypted again with
     * {@link #getKmsKey}, which decrypts it still: "To avoid locking you out of the secret, Secrets Manager keeps all
     * existing versions encrypted with the previous key". Null for a value encrypted once.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getPreviousKmsKey() {
        return previousKmsKey;
    }

    public void setPreviousKmsKey(String previousKmsKey) {
        this.previousKmsKey = previousKmsKey;
    }
}
