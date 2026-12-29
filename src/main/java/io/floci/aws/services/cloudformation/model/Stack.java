package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * A stack is shared state: it lives in the service's {@code stacks} map and is handed to every
 * request that names it, while a background executor provisions it. Its collections are therefore
 * thread-safe by construction, and every one keeps insertion order because the wire responses
 * (DescribeStacks outputs and parameters, DescribeStackEvents, ListChangeSets) reproduce it:
 * {@link Collections#synchronizedMap} over a {@link LinkedHashMap} for the maps and a
 * {@link CopyOnWriteArrayList} for the append-mostly event log. A single get, put, remove or add
 * on the live collection is safe; iterating one is not (the synchronized-map contract), so
 * callers that walk or copy a collection use the {@code *Snapshot()} accessors, which hold the
 * map's own monitor while copying. Jackson serializes through those snapshots too, so persisting
 * a stack mid-deploy never races the deploy.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Stack {
    private String stackId;
    private String stackName;
    /** AWS account that owns this stack; absent only on legacy records. */
    private String accountId;
    private String region;
    /** CloudFormation's execution role, retained for subsequent operations. */
    private volatile String roleArn;
    /**
     * ExecuteChangeSet hands deployment to a background executor and returns without waiting for
     * it, so a caller (DescribeStacks) observes this field from a different thread than the one
     * that sets it. It is always the last field a deploy writes, after resources, exports and
     * outputs; {@code volatile} gives that ordering a happens-before edge, so a reader that
     * observes a terminal status is guaranteed to also see every write that preceded it, such as a
     * nested stack's resolved {@code Outputs.*} attributes.
     */
    private volatile String status = "CREATE_IN_PROGRESS";
    private String statusReason;
    /** The stack that nests this one; null for a root stack. */
    private String parentId;
    /**
     * The ClientRequestToken of this stack's current operation, null when it was given none. A nested
     * stack never has one. Set before the operation's first record and read on its worker thread.
     */
    private volatile String clientRequestToken;
    private Instant creationTime = Instant.now();
    /** When the stack's last update began; null on a stack CreateStack made and nothing updated since. */
    private Instant lastUpdatedTime;
    /** The change set ExecuteChangeSet ran last on the stack; null where it ran none. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String changeSetId;
    /** Set once the stack reaches DELETE_COMPLETE; null for every stack that is still there. */
    private Instant deletionTime;
    private String templateBody;
    private String originalTemplateBody;
    /** Read from the template once, and again when it is another one. */
    private volatile StackDescriptions descriptions;
    private List<String> capabilities = new ArrayList<>();
    private Map<String, String> parameters = orderedMap();
    // Parameters after AWS::SSM::Parameter::Value<String> and list-form resolution, as last
    // applied by executeTemplate — used to detect drift in the live SSM value between deploys even
    // when the referencing parameter (name) is unchanged, so change-set previews agree with
    // execution.
    private Map<String, String> resolvedParameters = orderedMap();
    // A keyed digest of what each string holding a dynamic reference resolved to when the stack's
    // last operation committed, keyed by the string as the comparison of an update sees it. An
    // update compares what the string resolves to now against it, so a stored value that moved is a
    // change, as on AWS; the digest keeps a secret the reference resolves to out of the stored stack.
    private Map<String, String> dynamicReferenceDigests = orderedMap();
    /**
     * What each {@code {{resolve:ssm:...}}} reference of the stack's template resolved to when its last operation
     * committed, keyed by the reference, for an update that finds the parameter gone. Never the value of a
     * {@code ssm-secure} or {@code secretsmanager} reference. Empty on a stack stored before they were kept.
     */
    private Map<String, String> ssmReferenceValues = orderedMap();
    // The stack's own random key for the digests of its dynamic references.
    private String dynamicReferenceKey;
    private Map<String, String> outputs = orderedMap();
    private Map<String, String> exports = orderedMap();
    // Maps output key to its export name (when Export.Name is defined on an output)
    private Map<String, String> outputExportNames = orderedMap();
    /**
     * The names of the exports the stack's deployed template imports, as of its last committed operation. No
     * stack can change or remove an export named here while this stack imports it. Empty on a stack stored
     * before they were kept.
     */
    private volatile Set<String> importedExports = Set.of();
    private Map<String, StackResource> resources = orderedMap();
    /**
     * What an update made, its rollback could not delete and no logical ID of the stack names any more. The next
     * update or the delete of the stack deletes it. One whose logical ID is free is still among the resources.
     */
    private List<StackResource> undeletedResources = new CopyOnWriteArrayList<>();
    private List<StackEvent> events = new CopyOnWriteArrayList<>();
    /** The stack's operations in the order they ran; one stored before they were kept has none of the earlier. */
    private List<StackOperation> operations = new CopyOnWriteArrayList<>();
    private Map<String, ChangeSet> changeSets = orderedMap();
    private Map<String, String> tags = orderedMap();
    private boolean enableTerminationProtection = false;
    private boolean disableRollback = false;
    /** The mode of the last operation where it was not STANDARD. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String deploymentMode;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile StackSettings settings;
    /** What the update in progress asks for; the stack has it from the update's end on. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile StackSettings upcomingSettings;
    /** CreateStack asked with {@code OnFailure} for the stack to be deleted should its creation fail. */
    private boolean deleteOnCreateFailure = false;
    private volatile String stackPolicyBody;
    private volatile String delegatedRoleBoundaryArn;
    /**
     * Set when an update rollback fails, and kept until a rollback completes or the stack is
     * deleted: the state from before the failed update, and the logical ids whose rollback has not
     * succeeded yet. A ContinueUpdateRollback retry reads them in UPDATE_ROLLBACK_IN_PROGRESS, so
     * that transition must keep them. Absent on a stack stored before they were kept.
     */
    private StackUpdateSnapshot updateRollbackSnapshot;
    private List<String> updateRollbackResourceIds;
    /**
     * Set when an update fails and is not undone, and kept until one succeeds: the template each resource is deployed
     * from, which is not that of the failed update for the resources it did not reach.
     */
    private String deployedTemplateBody;
    /**
     * What a RollbackStack goes back to: the state from before the first of the updates that failed and were not
     * undone, kept as long as {@code deployedTemplateBody}. Absent where the stack's create failed, which has none.
     */
    private StackUpdateSnapshot lastStableState;
    /**
     * The {@code RetainResources} of the last DeleteStack that started a delete. A DeleteStack
     * repeated while that delete runs must name the same list, in the same order.
     */
    private List<String> retainResources = List.of();

    public String getStackId() { return stackId; }
    public void setStackId(String stackId) { this.stackId = stackId; }
    public String getStackName() { return stackName; }
    public void setStackName(String stackName) { this.stackName = stackName; }
    public String getAccountId() { return accountId; }
    public void setAccountId(String accountId) { this.accountId = accountId; }
    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }
    public String getRoleArn() { return roleArn; }
    public void setRoleArn(String roleArn) { this.roleArn = roleArn; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public boolean isDisableRollback() { return disableRollback; }
    public void setDisableRollback(boolean disableRollback) { this.disableRollback = disableRollback; }
    public String getDeploymentMode() { return deploymentMode; }
    public void setDeploymentMode(String deploymentMode) { this.deploymentMode = deploymentMode; }
    public StackSettings getSettings() { return settings == null ? StackSettings.NONE : settings; }
    public void setSettings(StackSettings settings) { this.settings = settings; }
    public StackSettings getUpcomingSettings() { return upcomingSettings; }
    public void setUpcomingSettings(StackSettings upcomingSettings) { this.upcomingSettings = upcomingSettings; }
    /** What the operation in progress deploys with: the stack's, under what an update asks for. */
    public StackSettings settingsOfTheOperation() {
        return upcomingSettings == null ? getSettings() : upcomingSettings.over(getSettings());
    }
    /** Gives the stack what the update that ends here asked for. */
    public void adoptUpcomingSettings() {
        if (upcomingSettings != null) {
            settings = settingsOfTheOperation();
            upcomingSettings = null;
        }
    }
    public boolean isDeleteOnCreateFailure() { return deleteOnCreateFailure; }
    public void setDeleteOnCreateFailure(boolean deleteOnCreateFailure) { this.deleteOnCreateFailure = deleteOnCreateFailure; }
    public String getStatusReason() { return statusReason; }
    public void setStatusReason(String statusReason) { this.statusReason = statusReason; }
    public String getParentId() { return parentId; }
    public void setParentId(String parentId) { this.parentId = parentId; }
    @JsonIgnore
    public String getClientRequestToken() { return clientRequestToken; }
    @JsonIgnore
    public void setClientRequestToken(String clientRequestToken) { this.clientRequestToken = clientRequestToken; }
    public Instant getCreationTime() { return creationTime; }
    public void setCreationTime(Instant creationTime) { this.creationTime = creationTime; }
    @JsonIgnore
    public StackDescriptions getDescriptions() { return descriptions; }
    @JsonIgnore
    public void setDescriptions(StackDescriptions descriptions) { this.descriptions = descriptions; }
    public String getChangeSetId() { return changeSetId; }
    public void setChangeSetId(String changeSetId) { this.changeSetId = changeSetId; }
    public Instant getLastUpdatedTime() { return lastUpdatedTime; }
    public void setLastUpdatedTime(Instant lastUpdatedTime) { this.lastUpdatedTime = lastUpdatedTime; }
    public Instant getDeletionTime() { return deletionTime; }
    public void setDeletionTime(Instant deletionTime) { this.deletionTime = deletionTime; }
    public String getTemplateBody() { return templateBody; }
    public void setTemplateBody(String templateBody) { this.templateBody = templateBody; }
    public String getOriginalTemplateBody() { return originalTemplateBody; }
    public void setOriginalTemplateBody(String originalTemplateBody) { this.originalTemplateBody = originalTemplateBody; }
    public List<String> getCapabilities() { return capabilities; }
    public void setCapabilities(List<String> capabilities) { this.capabilities = capabilities; }
    @JsonIgnore
    public Map<String, String> getParameters() { return parameters; }
    @JsonProperty("parameters")
    public void setParameters(Map<String, String> parameters) { this.parameters = orderedMap(parameters); }
    @JsonProperty("parameters")
    public Map<String, String> parametersSnapshot() { return snapshot(parameters); }
    @JsonIgnore
    public Map<String, String> getResolvedParameters() { return resolvedParameters; }
    @JsonProperty("resolvedParameters")
    public void setResolvedParameters(Map<String, String> resolvedParameters) { this.resolvedParameters = orderedMap(resolvedParameters); }
    @JsonProperty("resolvedParameters")
    public Map<String, String> resolvedParametersSnapshot() { return snapshot(resolvedParameters); }
    public void replaceDynamicReferenceDigests(Map<String, String> source) { replace(dynamicReferenceDigests, source); }
    @JsonProperty("dynamicReferenceDigests")
    public void setDynamicReferenceDigests(Map<String, String> dynamicReferenceDigests) {
        this.dynamicReferenceDigests = orderedMap(dynamicReferenceDigests);
    }
    @JsonProperty("dynamicReferenceDigests")
    public Map<String, String> dynamicReferenceDigestsSnapshot() { return snapshot(dynamicReferenceDigests); }
    public void replaceSsmReferenceValues(Map<String, String> source) { replace(ssmReferenceValues, source); }
    @JsonProperty("ssmReferenceValues")
    public void setSsmReferenceValues(Map<String, String> ssmReferenceValues) {
        this.ssmReferenceValues = orderedMap(ssmReferenceValues);
    }
    @JsonProperty("ssmReferenceValues")
    public Map<String, String> ssmReferenceValuesSnapshot() { return snapshot(ssmReferenceValues); }
    /** The key of the stack's dynamic reference digests, made the first time one is needed. */
    @JsonProperty("dynamicReferenceKey")
    public synchronized String dynamicReferenceKey() {
        if (dynamicReferenceKey == null) {
            dynamicReferenceKey = UUID.randomUUID().toString();
        }
        return dynamicReferenceKey;
    }
    @JsonProperty("dynamicReferenceKey")
    public synchronized void setDynamicReferenceKey(String dynamicReferenceKey) {
        this.dynamicReferenceKey = dynamicReferenceKey;
    }
    @JsonIgnore
    public Map<String, String> getOutputs() { return outputs; }
    @JsonProperty("outputs")
    public void setOutputs(Map<String, String> outputs) { this.outputs = orderedMap(outputs); }
    @JsonProperty("outputs")
    public Map<String, String> outputsSnapshot() { return snapshot(outputs); }
    @JsonIgnore
    public Map<String, String> getExports() { return exports; }
    @JsonProperty("exports")
    public void setExports(Map<String, String> exports) { this.exports = orderedMap(exports); }
    @JsonProperty("exports")
    public Map<String, String> exportsSnapshot() { return snapshot(exports); }
    @JsonIgnore
    public Map<String, String> getOutputExportNames() { return outputExportNames; }
    @JsonProperty("outputExportNames")
    public void setOutputExportNames(Map<String, String> outputExportNames) { this.outputExportNames = orderedMap(outputExportNames); }
    @JsonProperty("outputExportNames")
    public Map<String, String> outputExportNamesSnapshot() { return snapshot(outputExportNames); }
    public Set<String> getImportedExports() { return importedExports; }
    public void setImportedExports(Set<String> importedExports) {
        this.importedExports = importedExports == null
                ? Set.of() : Collections.unmodifiableSet(new TreeSet<>(importedExports));
    }
    @JsonIgnore
    public Map<String, StackResource> getResources() { return resources; }
    @JsonProperty("resources")
    public void setResources(Map<String, StackResource> resources) { this.resources = orderedMap(resources); }
    @JsonProperty("resources")
    public Map<String, StackResource> resourcesSnapshot() { return snapshot(resources); }

    /**
     * What {@code read} makes of the resources, in order, without the copy {@link #resourcesSnapshot} takes: for a
     * lookup made once for each resource. The map's monitor is held throughout, so {@code read} must not call a
     * service, nor return anything still backed by the collection it is given.
     */
    public <T> T readResources(Function<Collection<StackResource>, T> read) {
        Map<String, StackResource> current = resources;
        synchronized (current) {
            return read.apply(current.values());
        }
    }

    @JsonIgnore
    public List<StackResource> getUndeletedResources() { return undeletedResources; }
    @JsonProperty("undeletedResources")
    public void setUndeletedResources(List<StackResource> undeletedResources) {
        this.undeletedResources = new CopyOnWriteArrayList<>(
                undeletedResources != null ? undeletedResources : List.of());
    }
    @JsonProperty("undeletedResources")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<StackResource> undeletedResourcesSnapshot() { return new ArrayList<>(undeletedResources); }
    @JsonIgnore
    public List<StackEvent> getEvents() { return events; }
    @JsonProperty("events")
    public void setEvents(List<StackEvent> events) {
        this.events = new CopyOnWriteArrayList<>(events != null ? events : List.of());
    }
    /** The events in order; a copy-on-write list iterates a snapshot, so this is always consistent. */
    @JsonProperty("events")
    public List<StackEvent> eventsSnapshot() { return new ArrayList<>(events); }
    @JsonIgnore
    public List<StackOperation> getOperations() { return operations; }
    @JsonProperty("operations")
    public void setOperations(List<StackOperation> operations) {
        this.operations = new CopyOnWriteArrayList<>(operations != null ? operations : List.of());
    }
    @JsonProperty("operations")
    public List<StackOperation> operationsSnapshot() { return new ArrayList<>(operations); }
    @JsonIgnore
    public Map<String, ChangeSet> getChangeSets() { return changeSets; }
    @JsonProperty("changeSets")
    public void setChangeSets(Map<String, ChangeSet> changeSets) { this.changeSets = orderedMap(changeSets); }
    @JsonProperty("changeSets")
    public Map<String, ChangeSet> changeSetsSnapshot() { return snapshot(changeSets); }
    @JsonIgnore
    public Map<String, String> getTags() { return tags; }
    @JsonProperty("tags")
    public void setTags(Map<String, String> tags) { this.tags = orderedMap(tags); }
    @JsonProperty("tags")
    public Map<String, String> tagsSnapshot() { return snapshot(tags); }

    /**
     * Replace a whole map as one step. {@code clear()} and {@code putAll()} are two separately
     * locked operations on a synchronized map, so a snapshot taken between them copies an empty
     * map: a DescribeStacks mid-update reporting no Outputs. Holding the map's monitor across the
     * pair makes the replace atomic to {@link #snapshot}, which takes the same monitor.
     */
    public void replaceParameters(Map<String, String> source) { replace(parameters, source); }
    public void replaceResolvedParameters(Map<String, String> source) { replace(resolvedParameters, source); }
    public void replaceOutputs(Map<String, String> source) { replace(outputs, source); }
    public void replaceExports(Map<String, String> source) { replace(exports, source); }
    public void replaceOutputExportNames(Map<String, String> source) { replace(outputExportNames, source); }
    public void replaceTags(Map<String, String> source) { replace(tags, source); }

    private static <V> void replace(Map<String, V> target, Map<String, V> source) {
        synchronized (target) {
            target.clear();
            target.putAll(source);
        }
    }

    private static <V> Map<String, V> orderedMap() {
        return Collections.synchronizedMap(new LinkedHashMap<>());
    }

    private static <V> Map<String, V> orderedMap(Map<String, V> source) {
        Map<String, V> map = orderedMap();
        if (source != null) {
            map.putAll(source);
        }
        return map;
    }

    /** A consistent, insertion-ordered copy; the map's monitor guards the walk (synchronizedMap contract). */
    private static <V> Map<String, V> snapshot(Map<String, V> map) {
        synchronized (map) {
            return new LinkedHashMap<>(map);
        }
    }
    public boolean isEnableTerminationProtection() { return enableTerminationProtection; }
    public void setEnableTerminationProtection(boolean enableTerminationProtection) { this.enableTerminationProtection = enableTerminationProtection; }
    public String getStackPolicyBody() { return stackPolicyBody; }
    public void setStackPolicyBody(String stackPolicyBody) { this.stackPolicyBody = stackPolicyBody; }

    /**
     * The permissions boundary a delegation registered for whoever created or last updated this
     * stack, or null for every other stack. A role this stack provisions carries it, the partner
     * guide limiting roles "created or managed through temporary access": provisioning runs after
     * the request that asked for it, so the cap has to travel with the stack to reach the role.
     */
    public String getDelegatedRoleBoundaryArn() { return delegatedRoleBoundaryArn; }
    public void setDelegatedRoleBoundaryArn(String delegatedRoleBoundaryArn) {
        this.delegatedRoleBoundaryArn = delegatedRoleBoundaryArn;
    }
    public StackUpdateSnapshot getUpdateRollbackSnapshot() { return updateRollbackSnapshot; }
    public void setUpdateRollbackSnapshot(StackUpdateSnapshot updateRollbackSnapshot) { this.updateRollbackSnapshot = updateRollbackSnapshot; }
    public List<String> getUpdateRollbackResourceIds() { return updateRollbackResourceIds; }
    public void setUpdateRollbackResourceIds(List<String> updateRollbackResourceIds) { this.updateRollbackResourceIds = updateRollbackResourceIds; }
    public String getDeployedTemplateBody() { return deployedTemplateBody; }
    public void setDeployedTemplateBody(String deployedTemplateBody) {
        this.deployedTemplateBody = deployedTemplateBody;
    }
    public StackUpdateSnapshot getLastStableState() { return lastStableState; }
    public void setLastStableState(StackUpdateSnapshot lastStableState) { this.lastStableState = lastStableState; }
    public List<String> getRetainResources() { return retainResources; }
    public void setRetainResources(List<String> retainResources) { this.retainResources = retainResources; }
}
