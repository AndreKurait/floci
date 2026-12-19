package io.floci.aws.services.ecr.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Mutable ECR repository entity for Jackson serialization/deserialization.
 *
 * @see <a href="https://docs.aws.amazon.com/AmazonECR/latest/APIReference/API_Repository.html">AWS ECR Repository</a>
 */
@RegisterForReflection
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
    private List<RepositoryCreationTemplate.ExclusionFilter> imageTagMutabilityExclusionFilters;
    private boolean scanOnPush;
    private String encryptionType = "AES256";
    private String kmsKey;
    private String lifecyclePolicyText;
    private String repositoryPolicyText;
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
                ? null : List.copyOf(source.imageTagMutabilityExclusionFilters);
        scanOnPush = source.scanOnPush;
        encryptionType = source.encryptionType;
        kmsKey = source.kmsKey;
        lifecyclePolicyText = source.lifecyclePolicyText;
        repositoryPolicyText = source.repositoryPolicyText;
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
    public void setImageTagMutabilityExclusionFilters(
            List<RepositoryCreationTemplate.ExclusionFilter> imageTagMutabilityExclusionFilters) {
        this.imageTagMutabilityExclusionFilters = imageTagMutabilityExclusionFilters;
    }

    /**
     * Whether a second write of {@code tag} is refused. {@code IMMUTABLE} refuses every tag and
     * {@code MUTABLE} none; {@code IMMUTABLE_WITH_EXCLUSION} refuses the tags no filter matches and
     * {@code MUTABLE_WITH_EXCLUSION} only the tags a filter matches. A {@code WILDCARD} filter matches
     * the whole tag, {@code *} standing for any run of characters.
     */
    public boolean isTagImmutable(String tag) {
        return switch (imageTagMutability == null ? "MUTABLE" : imageTagMutability) {
            case "IMMUTABLE" -> true;
            case "IMMUTABLE_WITH_EXCLUSION" -> !matchesExclusionFilter(tag);
            case "MUTABLE_WITH_EXCLUSION" -> matchesExclusionFilter(tag);
            default -> false;
        };
    }

    private boolean matchesExclusionFilter(String tag) {
        if (tag == null || imageTagMutabilityExclusionFilters == null) {
            return false;
        }
        return imageTagMutabilityExclusionFilters.stream()
                .anyMatch(f -> f.filter() != null && wildcard(f.filter()).matcher(tag).matches());
    }

    private static Pattern wildcard(String filter) {
        StringBuilder regex = new StringBuilder();
        for (String part : filter.split("\\*", -1)) {
            if (regex.length() > 0) {
                regex.append(".*");
            }
            regex.append(Pattern.quote(part));
        }
        return Pattern.compile(regex.toString(), Pattern.DOTALL);
    }

    public boolean isScanOnPush() { return scanOnPush; }
    public void setScanOnPush(boolean scanOnPush) { this.scanOnPush = scanOnPush; }

    public String getEncryptionType() { return encryptionType; }
    public void setEncryptionType(String encryptionType) { this.encryptionType = encryptionType; }

    public String getKmsKey() { return kmsKey; }
    public void setKmsKey(String kmsKey) { this.kmsKey = kmsKey; }

    public String getLifecyclePolicyText() { return lifecyclePolicyText; }
    public void setLifecyclePolicyText(String lifecyclePolicyText) { this.lifecyclePolicyText = lifecyclePolicyText; }

    public String getRepositoryPolicyText() { return repositoryPolicyText; }
    public void setRepositoryPolicyText(String repositoryPolicyText) { this.repositoryPolicyText = repositoryPolicyText; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags == null ? new HashMap<>() : tags; }
}
