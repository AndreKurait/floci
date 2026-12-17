package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.model.RepositoryCreationTemplate.ExclusionFilter;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::ECR::Repository}.
 *
 * <p>A create whose name already belongs to a repository fails, as it does on CloudFormation:
 * {@code RepositoryAlreadyExistsException} propagates and the stack reports the failure instead of
 * adopting a repository it does not own (and would later delete). The earlier adopt-on-conflict
 * path existed for CDK bootstrap re-runs, but a re-run is an UpdateStack of the existing
 * {@code CDKToolkit} stack, where the prior physical id already equals the fixed repository name
 * and the update path below reconciles it in place.
 */
@ApplicationScoped
public class EcrCfnProvisioner implements CfnResourceProvisioner {

    private static final String REPOSITORY = "AWS::ECR::Repository";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int REPOSITORY_NAME_MAX_LENGTH = 256;
    /** What CreateRepository applies when ImageTagMutability is omitted. */
    private static final String DEFAULT_IMAGE_TAG_MUTABILITY = "MUTABLE";
    /** Present, as "true", when the template last provisioned set EmptyOnDelete, which a stack delete acts on. */
    static final String EMPTY_ON_DELETE_ATTR = "__FlociEcrEmptyOnDelete";

    private final EcrService ecrService;

    public EcrCfnProvisioner(EcrService ecrService) {
        this.ecrService = ecrService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(REPOSITORY);
    }

    @Override
    public boolean serviceDisabled() {
        return ecrService.isDisabled();
    }

    @Override
    public String serviceEnabledFlag() {
        return "floci.services.ecr.enabled";
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR);
        // As on CloudFormation (measured): a replaced repository holding images is deleted, images included, when
        // the resource says EmptyOnDelete, and is otherwise left standing and untracked once the engine's retries
        // are spent, the update completing all the same.
        boolean empty = Boolean.parseBoolean(resource.getAttributes().get(EMPTY_ON_DELETE_ATTR));
        return ReplacementCleanup.complete(resource, (type, id, region) ->
                CfnDeletes.safeDelete("ECR repository", id,
                        () -> ecrService.deleteRepository(id, null, empty, region),
                        "RepositoryNotFoundException"));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * An in-place update that failed after its snapshot may already have changed the repository, so
     * the engine keeps that attempt for {@link #rollbackUpdate} instead of putting the previous
     * resource back over it.
     */
    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(CfnRollback.ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return ReplacementCleanup.rollback(resource, this::delete);
        }
        String name = resource.getPhysicalId();
        String region = snapshot.path("region").asText();
        // Only a setting the update changed is put back, and mutability, with its exclusion filters, last: a
        // refused one leaves the rest restored.
        Repository current = ecrService.describeRepositories(List.of(name), null, region).getFirst();
        boolean scanOnPush = snapshot.path("scanOnPush").asBoolean();
        if (scanOnPush != current.isScanOnPush()) {
            ecrService.putImageScanningConfiguration(name, null, scanOnPush, region);
        }
        putOrDeleteLifecyclePolicy(name, CfnRollback.snapshotText(snapshot, "lifecyclePolicy"), true, region);
        putOrDeleteRepositoryPolicy(name, CfnRollback.snapshotText(snapshot, "repositoryPolicy"), true, region);
        CfnRollback.reconcileTags(CfnRollback.snapshotTagKeys(snapshot), CfnRollback.snapshotTags(snapshot),
                keys -> ecrService.untagResource(name, null, keys, region),
                tags -> ecrService.tagResource(name, null, tags, region));
        String mutability = snapshot.path("mutability").asText();
        List<ExclusionFilter> filters = snapshotExclusionFilters(snapshot);
        List<ExclusionFilter> currentFilters = current.getImageTagMutabilityExclusionFilters() == null
                ? List.of() : current.getImageTagMutabilityExclusionFilters();
        if (!mutability.equals(current.getImageTagMutability()) || !filters.equals(currentFilters)) {
            putImageTagMutability(name, mutability, filters, region);
        }
        resource.getAttributes().remove(CfnRollback.ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(CfnRollback.ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            // Rolling this update back undoes it alone; only ContinueUpdateRollback retries the
            // delete the last rollback could not make.
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        // The engine's change decides whether the update replaces the repository: RepositoryName and
        // EncryptionConfiguration are create-only in the registry. A named repository cannot be
        // replaced under the same name. CDK bootstrap requires lower-case repository names, and
        // CFN-generated suffixes can include upper-case characters, so the name is lower-cased.
        NamedChange change = ctx.changes(REPOSITORY, props, ctx.resolveOptional(props, "RepositoryName"),
                r.getLogicalId(), REPOSITORY_NAME_MAX_LENGTH, true, String::toLowerCase);
        String repoName = change.name();

        String mutability = ctx.resolveOptional(props, "ImageTagMutability");
        List<ExclusionFilter> exclusionFilters = exclusionFilters(props, ctx);
        Boolean scanOnPush = scanOnPush(props, ctx);
        Map<String, String> tags = parseCfnTags(props != null ? props.get("Tags") : null, ctx);
        String region = ctx.region();
        String lifecyclePolicy = lifecyclePolicyText(props, ctx);
        if (lifecyclePolicy != null) {
            EcrService.validateLifecyclePolicyDocument(lifecyclePolicy);
        }

        // provision is also the update path. Only the repository this resource already owns is
        // reconciled in place; a replacing update derives a different name and creates, and a name
        // that already belongs to another repository fails the create as on CloudFormation.
        boolean reusing = ctx.reusesPriorEntity(repoName);
        // EncryptionConfiguration is create-only, so it is read only when the repository is created.
        JsonNode encryption = props != null ? props.get("EncryptionConfiguration") : null;
        Repository repo = reusing
                ? reconcileExisting(r, repoName, mutability, exclusionFilters, scanOnPush, tags, region)
                : createRepository(repoName, mutability, exclusionFilters, scanOnPush,
                        ctx.resolveOptional(encryption, "EncryptionType"), ctx.resolveOptional(encryption, "KmsKey"),
                        tags, region);
        if (!reusing) {
            r.setPhysicalId(repoName);
        }

        // A repository this provision created and could not finish setting up is removed, or left
        // to the create rollback or the next cleanup when that fails too.
        CfnRollback.guarded(r, ctx, !reusing, () -> ecrService.deleteRepository(repoName, null, true, region),
                () -> { }, () -> {
            // Both policies are updatable: a template that declares one sets it, and on the update
            // path a template that no longer declares one deletes it, tolerating "none set".
            putOrDeleteLifecyclePolicy(repoName, lifecyclePolicy, reusing, region);
            putOrDeleteRepositoryPolicy(repoName, repositoryPolicyText(props, ctx), reusing, region);
        });

        r.setPhysicalId(repoName);
        if (emptyOnDelete(props, ctx)) {
            r.getAttributes().put(EMPTY_ON_DELETE_ATTR, "true");
        } else {
            r.getAttributes().remove(EMPTY_ON_DELETE_ATTR);
        }
        r.getAttributes().put("Arn", repo.getRepositoryArn());
        r.getAttributes().put("RepositoryUri", repo.getRepositoryUri());
        // The repository the prior physical id named is deleted once the update commits: images included when
        // this resource says EmptyOnDelete, otherwise only when it is empty (completeUpdate; measured on
        // CloudFormation). Which template's EmptyOnDelete counts, the old one or the new one, was not told apart
        // by that measurement (both said the same), so the resource as the update left it decides. Rolling back a
        // failed update deletes the repository that update created, which is never the one that held images, so
        // that delete does force. A create under an existing name fails, so a replacement here is always one this
        // update created.
        ReplacementCleanup.record(r, ctx, attributesBefore, change.replaces());
    }

    /** Sets the policy, or deletes it when {@code text} is null and {@code deleteWhenAbsent}, tolerating "none set". */
    private void putOrDeleteLifecyclePolicy(String repoName, String text, boolean deleteWhenAbsent, String region) {
        if (text != null) {
            ecrService.putLifecyclePolicy(repoName, null, text, region);
        } else if (deleteWhenAbsent) {
            CfnDeletes.safeDelete("ECR lifecycle policy", repoName,
                    () -> ecrService.deleteLifecyclePolicy(repoName, null, region),
                    "LifecyclePolicyNotFoundException");
        }
    }

    /** Sets the policy, or deletes it when {@code text} is null and {@code deleteWhenAbsent}, tolerating "none set". */
    private void putOrDeleteRepositoryPolicy(String repoName, String text, boolean deleteWhenAbsent, String region) {
        if (text != null) {
            ecrService.setRepositoryPolicy(repoName, null, text, region);
        } else if (deleteWhenAbsent) {
            CfnDeletes.safeDelete("ECR repository policy", repoName,
                    () -> ecrService.deleteRepositoryPolicy(repoName, null, region),
                    "RepositoryPolicyNotFoundException");
        }
    }

    /**
     * A stack delete empties the repository only when the template said {@code EmptyOnDelete: true}; otherwise a
     * repository that still holds images fails the delete with ECR's {@code RepositoryNotEmptyException}, as
     * CloudFormation reports it ({@code DELETE_FAILED}), and the repository is left as it was.
     */
    @Override
    public void delete(StackResource resource, String region) {
        boolean empty = Boolean.parseBoolean(resource.getAttributes().get(EMPTY_ON_DELETE_ATTR));
        String id = resource.getPhysicalId();
        CfnDeletes.safeDelete("ECR repository", id, () -> ecrService.deleteRepository(id, null, empty, region),
                "RepositoryNotFoundException");
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("ECR repository", physicalId,
                () -> ecrService.deleteRepository(physicalId, null, true, region),
                "RepositoryNotFoundException");
    }

    /**
     * The update path for the repository this resource already owns. Tags are driven to the
     * template's desired state (TagResource alone leaves unspecified tags in place, so dropped
     * keys are untagged first), and so is ImageTagMutability: a template that no longer declares
     * it means the MUTABLE default the API applies when the parameter is omitted, not "keep the
     * previous value". ImageScanningConfiguration is applied only when declared, leaving the
     * stored setting intact if an update drops it.
     */
    private Repository reconcileExisting(StackResource r, String repoName, String mutability,
                                         List<ExclusionFilter> exclusionFilters, Boolean scanOnPush,
                                         Map<String, String> tags, String region) {
        Map<String, String> currentTags = ecrService.listTagsForResource(repoName, null, region);
        Repository current = ecrService.describeRepositories(List.of(repoName), null, region).getFirst();
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("mutability", current.getImageTagMutability());
        ArrayNode filtersSnapshot = snapshot.putArray("exclusionFilters");
        if (current.getImageTagMutabilityExclusionFilters() != null) {
            current.getImageTagMutabilityExclusionFilters().forEach(f -> filtersSnapshot.addObject()
                    .put("filterType", f.filterType()).put("filter", f.filter()));
        }
        snapshot.put("scanOnPush", current.isScanOnPush());
        snapshot.put("lifecyclePolicy", current.getLifecyclePolicyText());
        snapshot.put("repositoryPolicy", current.getRepositoryPolicyText());
        Set<String> touchedKeys = new HashSet<>(currentTags.keySet());
        touchedKeys.addAll(tags.keySet());
        CfnRollback.putTagSnapshot(snapshot, touchedKeys, currentTags);
        r.getAttributes().put(CfnRollback.ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
        List<String> stale = ProvisionContext.staleTagKeys(currentTags, tags);
        if (!stale.isEmpty()) {
            ecrService.untagResource(repoName, null, stale, region);
        }
        if (!tags.isEmpty()) {
            ecrService.tagResource(repoName, null, tags, region);
        }
        Repository repo = putImageTagMutability(repoName,
                mutability != null ? mutability : DEFAULT_IMAGE_TAG_MUTABILITY, exclusionFilters, region);
        if (scanOnPush != null) {
            repo = ecrService.putImageScanningConfiguration(repoName, null, scanOnPush, region);
        }
        return repo;
    }

    /**
     * {@code ImageTagMutabilityExclusionFilters} as the API takes them, or null when the template declares none. With
     * {@code MUTABLE} or {@code IMMUTABLE} an update then clears the stored ones, as PutImageTagMutability does; with
     * an exclusion mode ECR refuses the request, and so does the update (as on CloudFormation, which fails the
     * resource and rolls the stack back with the repository unchanged).
     */
    private static List<ExclusionFilter> exclusionFilters(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("ImageTagMutabilityExclusionFilters")) {
            return null;
        }
        JsonNode node = ctx.engine().resolveNode(props.get("ImageTagMutabilityExclusionFilters"));
        if (node == null || node.isNull() || node.isMissingNode() || !node.isArray()) {
            return null;
        }
        List<ExclusionFilter> filters = new ArrayList<>();
        for (JsonNode item : node) {
            JsonNode resolved = ctx.engine().resolveNode(item);
            filters.add(new ExclusionFilter(
                    ctx.resolveOptional(resolved, "ImageTagMutabilityExclusionFilterType"),
                    ctx.resolveOptional(resolved, "ImageTagMutabilityExclusionFilterValue")));
        }
        return filters.isEmpty() ? null : filters;
    }

    private static List<ExclusionFilter> snapshotExclusionFilters(JsonNode snapshot) {
        List<ExclusionFilter> filters = new ArrayList<>();
        for (JsonNode f : snapshot.path("exclusionFilters")) {
            filters.add(new ExclusionFilter(f.path("filterType").asText(), f.path("filter").asText()));
        }
        return filters;
    }

    /** The overloads without filters are kept for a repository that has none. */
    private Repository createRepository(String repoName, String mutability, List<ExclusionFilter> exclusionFilters,
                                        Boolean scanOnPush, String encryptionType, String kmsKey,
                                        Map<String, String> tags, String region) {
        return exclusionFilters == null || exclusionFilters.isEmpty()
                ? ecrService.createRepository(repoName, null, mutability, scanOnPush, encryptionType, kmsKey, tags,
                        region)
                : ecrService.createRepository(repoName, null, mutability, exclusionFilters, scanOnPush, encryptionType,
                        kmsKey, tags, region);
    }

    private Repository putImageTagMutability(String repoName, String mutability, List<ExclusionFilter> exclusionFilters,
                                             String region) {
        return exclusionFilters == null || exclusionFilters.isEmpty()
                ? ecrService.putImageTagMutability(repoName, null, mutability, region)
                : ecrService.putImageTagMutability(repoName, null, mutability, exclusionFilters, region);
    }

    /** {@code EmptyOnDelete}, false when the template does not declare it, as in the resource schema. */
    private static boolean emptyOnDelete(JsonNode props, ProvisionContext ctx) {
        return Boolean.parseBoolean(ctx.resolveOptional(props, "EmptyOnDelete"));
    }

    /** {@code ImageScanningConfiguration.ScanOnPush}, or null when the template declares none. */
    private static Boolean scanOnPush(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("ImageScanningConfiguration")) {
            return null;
        }
        JsonNode config = ctx.engine().resolveNode(props.get("ImageScanningConfiguration"));
        if (config == null || config.isNull() || config.isMissingNode() || !config.has("ScanOnPush")) {
            return null;
        }
        JsonNode value = ctx.engine().resolveNode(config.get("ScanOnPush"));
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        if (value.isBoolean()) {
            return value.booleanValue();
        }
        String text = JsonNodes.asText(value, null);
        if (text == null || text.isBlank()) {
            return null;
        }
        if ("true".equalsIgnoreCase(text)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(text)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /** {@code LifecyclePolicy.LifecyclePolicyText}, or null when the template declares none. */
    private static String lifecyclePolicyText(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("LifecyclePolicy")) {
            return null;
        }
        JsonNode lp = ctx.engine().resolveNode(props.get("LifecyclePolicy"));
        String policyText = JsonNodes.asText(lp.path("LifecyclePolicyText"), null);
        return policyText;
    }

    /** {@code RepositoryPolicyText} as a JSON string, or null when the template declares none. */
    private static String repositoryPolicyText(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("RepositoryPolicyText")) {
            return null;
        }
        String policyText = ctx.engine().resolveJsonAttribute(props.get("RepositoryPolicyText"));
        return policyText == null || policyText.isEmpty() ? null : policyText;
    }

    /** See {@code KmsCfnProvisioner#parseCfnTags} for why this is copied rather than shared. */
    private Map<String, String> parseCfnTags(JsonNode tagsNode, ProvisionContext ctx) {
        tagsNode = ctx.engine().resolveNode(tagsNode);
        Map<String, String> out = new HashMap<>();
        if (tagsNode == null || tagsNode.isNull() || !tagsNode.isArray()) {
            return out;
        }
        for (JsonNode entry : tagsNode) {
            JsonNode resolved = ctx.engine().resolveNode(entry);
            String key = JsonNodes.asText(resolved.path("Key"), null);
            String value = JsonNodes.asText(resolved.path("Value"), "");
            if (key != null) {
                out.put(key, value);
            }
        }
        return out;
    }
}
