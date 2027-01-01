package io.floci.aws.services.ecr.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Mutable ECR repository entity for Jackson serialization/deserialization.
 *
 * @see <a href="https://docs.aws.amazon.com/AmazonECR/latest/APIReference/API_Repository.html">AWS ECR Repository</a>
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Repository {
    private String repositoryGeneration;
    private LifecyclePolicyPreview lifecyclePolicyPreview;
    private String repositoryArn;
    private String registryId;
    private String repositoryName;
    private String repositoryUri;
    private String registryRepositoryName;
    private Instant createdAt;
    private String imageTagMutability = "MUTABLE";
    private List<RepositoryCreationTemplate.ExclusionFilter> imageTagMutabilityExclusionFilters = List.of();
    private boolean scanOnPush;
    private String encryptionType = "AES256";
    private String kmsKey;
    private List<String> kmsGrantIds = List.of();
    private String lifecyclePolicyText;
    private String repositoryPolicyText;
    /** The unique id of each role, user and role session the repository's policy names, by the ARN it names it by. */
    private Map<String, String> policyPrincipalIds;
    private volatile Map<String, String> tags = new HashMap<>();

    public Repository() {}

    public Repository(Repository source) {
        repositoryGeneration = source.repositoryGeneration;
        lifecyclePolicyPreview = source.lifecyclePolicyPreview;
        repositoryArn = source.repositoryArn;
        registryId = source.registryId;
        repositoryName = source.repositoryName;
        repositoryUri = source.repositoryUri;
        registryRepositoryName = source.registryRepositoryName;
        createdAt = source.createdAt;
        imageTagMutability = source.imageTagMutability;
        imageTagMutabilityExclusionFilters = source.imageTagMutabilityExclusionFilters == null
                ? List.of() : List.copyOf(source.imageTagMutabilityExclusionFilters);
        scanOnPush = source.scanOnPush;
        encryptionType = source.encryptionType;
        kmsKey = source.kmsKey;
        kmsGrantIds = List.copyOf(source.kmsGrantIds);
        lifecyclePolicyText = source.lifecyclePolicyText;
        repositoryPolicyText = source.repositoryPolicyText;
        policyPrincipalIds = source.policyPrincipalIds;
        tags = source.tags == null ? new HashMap<>() : new HashMap<>(source.tags);
    }

    public String getRepositoryGeneration() { return repositoryGeneration; }
    public void setRepositoryGeneration(String generation) { repositoryGeneration = generation; }
    public LifecyclePolicyPreview getLifecyclePolicyPreview() { return lifecyclePolicyPreview; }
    public void setLifecyclePolicyPreview(LifecyclePolicyPreview preview) { lifecyclePolicyPreview = preview; }

    public String getRepositoryArn() { return repositoryArn; }
    public void setRepositoryArn(String repositoryArn) { this.repositoryArn = repositoryArn; }

    public String getRegistryId() { return registryId; }
    public void setRegistryId(String registryId) { this.registryId = registryId; }

    public String getRepositoryName() { return repositoryName; }
    public void setRepositoryName(String repositoryName) { this.repositoryName = repositoryName; }

    public String getRepositoryUri() { return repositoryUri; }
    public void setRepositoryUri(String repositoryUri) { this.repositoryUri = repositoryUri; }

    public String getRegistryRepositoryName() { return registryRepositoryName; }
    public void setRegistryRepositoryName(String registryRepositoryName) {
        this.registryRepositoryName = registryRepositoryName;
    }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public String getImageTagMutability() { return imageTagMutability; }
    public void setImageTagMutability(String imageTagMutability) { this.imageTagMutability = imageTagMutability; }

    public List<RepositoryCreationTemplate.ExclusionFilter> getImageTagMutabilityExclusionFilters() {
        return imageTagMutabilityExclusionFilters;
    }

    public void setImageTagMutabilityExclusionFilters(List<RepositoryCreationTemplate.ExclusionFilter> filters) {
        imageTagMutabilityExclusionFilters = filters == null ? List.of() : List.copyOf(filters);
    }

    public boolean isScanOnPush() { return scanOnPush; }
    public void setScanOnPush(boolean scanOnPush) { this.scanOnPush = scanOnPush; }

    public String getEncryptionType() { return encryptionType; }
    public void setEncryptionType(String encryptionType) { this.encryptionType = encryptionType; }

    public String getKmsKey() { return kmsKey; }
    public void setKmsKey(String kmsKey) { this.kmsKey = kmsKey; }

    /** The ids of the grants ECR made on the customer managed key; empty without one, and for an earlier version's. */
    public List<String> getKmsGrantIds() { return kmsGrantIds; }
    public void setKmsGrantIds(List<String> kmsGrantIds) {
        this.kmsGrantIds = kmsGrantIds == null ? List.of() : List.copyOf(kmsGrantIds);
    }

    public String getLifecyclePolicyText() { return lifecyclePolicyText; }
    public void setLifecyclePolicyText(String lifecyclePolicyText) { this.lifecyclePolicyText = lifecyclePolicyText; }

    public String getRepositoryPolicyText() { return repositoryPolicyText; }
    public void setRepositoryPolicyText(String repositoryPolicyText) { this.repositoryPolicyText = repositoryPolicyText; }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Map<String, String> getPolicyPrincipalIds() { return policyPrincipalIds; }
    public void setPolicyPrincipalIds(Map<String, String> policyPrincipalIds) {
        this.policyPrincipalIds = policyPrincipalIds;
    }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags == null ? new HashMap<>() : tags; }
}
