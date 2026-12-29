package io.floci.aws.services.iam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class SAMLProvider {
    private String arn;
    /** What GetSAMLProvider calls SAMLProviderUUID; null for providers stored before it was kept. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String uuid;
    private String entityId;
    private String certificate;
    /** The SAMLMetadataDocument exactly as uploaded; null for providers stored before it was kept. */
    private String metadataDocument;
    private Instant createDate = Instant.now();
    private Map<String, String> tags = new ConcurrentHashMap<>();
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private ContextProvider contextProvider;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String identityCenterInstanceArn;
    /** Null for {@code Allowed}, the default, and for providers stored before it was kept. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String assertionEncryptionMode;
    /** The keys encrypted assertions are read with, in the order they were added. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<SAMLPrivateKey> privateKeys = List.of();

    public SAMLProvider() {}

    public String getArn() { return arn; }
    public void setArn(String arn) { this.arn = arn; }
    public String getUuid() { return uuid; }
    public void setUuid(String uuid) { this.uuid = uuid; }
    public String getEntityId() { return entityId; }
    public void setEntityId(String entityId) { this.entityId = entityId; }
    public String getCertificate() { return certificate; }
    public void setCertificate(String certificate) { this.certificate = certificate; }
    public String getMetadataDocument() { return metadataDocument; }
    public void setMetadataDocument(String metadataDocument) { this.metadataDocument = metadataDocument; }
    public Instant getCreateDate() { return createDate; }
    public void setCreateDate(Instant createDate) { this.createDate = createDate; }
    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) {
        this.tags = tags == null ? new ConcurrentHashMap<>() : new ConcurrentHashMap<>(tags);
    }
    public ContextProvider getContextProvider() { return contextProvider; }
    public void setContextProvider(ContextProvider contextProvider) { this.contextProvider = contextProvider; }
    public String getIdentityCenterInstanceArn() { return identityCenterInstanceArn; }
    public void setIdentityCenterInstanceArn(String identityCenterInstanceArn) {
        this.identityCenterInstanceArn = identityCenterInstanceArn;
    }
    public String getAssertionEncryptionMode() { return assertionEncryptionMode; }
    public void setAssertionEncryptionMode(String assertionEncryptionMode) {
        this.assertionEncryptionMode = assertionEncryptionMode;
    }
    /** Whether the provider's assertions are taken encrypted only. */
    public boolean requiresEncryption() { return "Required".equals(assertionEncryptionMode); }
    public List<SAMLPrivateKey> getPrivateKeys() { return privateKeys; }
    public void setPrivateKeys(List<SAMLPrivateKey> privateKeys) {
        this.privateKeys = privateKeys == null ? List.of() : List.copyOf(privateKeys);
    }
}
