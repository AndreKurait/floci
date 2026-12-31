package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ChangeSet {
    private String changeSetId;
    private String changeSetName;
    private String stackName;
    private String stackId;
    private String status = "CREATE_COMPLETE";
    private String executionStatus = "AVAILABLE";
    private String statusReason;
    private String templateBody;
    /** The transform result captured when this change set was created; absent for older stored change sets. */
    private String processedTemplateBody;
    /** A requested execution-role change is applied only when this change set executes. */
    private String roleArn;
    private String includedTemplateBody;
    private Map<String, String> parameters;
    private List<String> capabilities;
    // The resource types the request said it works with (ResourceTypes): a template resource of any other type fails
    // the stack when the change set executes. Empty for every type, as when the request names none.
    private List<String> resourceTypes;
    private Map<String, String> tags;
    private String changeSetType; // CREATE, UPDATE or IMPORT
    private List<ResourceToImport> resourcesToImport = List.of();
    private Map<String, String> importPhysicalIds = Map.of();
    private Instant creationTime = Instant.now();
    // AWS change sets carry no stack policy; this is the policy a CreateStack or UpdateStack
    // applies with its change set.
    private String stackPolicyBody;
    /** CreateChangeSet's own operation; null on the change set a CreateStack or UpdateStack runs. */
    private StackOperation creation;
    /** Whether the request left the validation before the operation out. */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    private boolean disableValidation;
    /** What the request asks of the stack beside the template; null on a change set stored before it was kept. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private StackSettings settings;
    /** How the change set is executed, unless its execution says otherwise; null as above. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private DeploymentConfig deploymentConfig;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String description;
    /** What becomes of the stack when the execution fails, ROLLBACK, DELETE or DO_NOTHING; null where not asked. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String onStackFailure;
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    private boolean includeNestedStacks;
    /** The request's ClientToken, by which a repeated request is known. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String clientToken;
    /** The permissions boundary the delegation of whoever made the change set puts on the roles it makes, or null. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String delegatedRoleBoundaryArn;
    /** The operation executing the change set began, for the answer of the CreateStack or UpdateStack it runs. */
    private volatile String executionOperationId;

    public String getChangeSetId() { return changeSetId; }
    public void setChangeSetId(String changeSetId) { this.changeSetId = changeSetId; }
    public StackOperation getCreation() { return creation; }
    public void setCreation(StackOperation creation) { this.creation = creation; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getOnStackFailure() { return onStackFailure; }
    public void setOnStackFailure(String onStackFailure) { this.onStackFailure = onStackFailure; }
    public boolean isIncludeNestedStacks() { return includeNestedStacks; }
    public void setIncludeNestedStacks(boolean includeNestedStacks) { this.includeNestedStacks = includeNestedStacks; }
    public String getClientToken() { return clientToken; }
    public void setClientToken(String clientToken) { this.clientToken = clientToken; }
    public StackSettings getSettings() { return settings; }
    public void setSettings(StackSettings settings) { this.settings = settings; }
    public DeploymentConfig getDeploymentConfig() { return deploymentConfig; }
    public void setDeploymentConfig(DeploymentConfig deploymentConfig) { this.deploymentConfig = deploymentConfig; }
    public boolean isDisableValidation() { return disableValidation; }
    public void setDisableValidation(boolean disableValidation) { this.disableValidation = disableValidation; }
    public String getDelegatedRoleBoundaryArn() { return delegatedRoleBoundaryArn; }
    public void setDelegatedRoleBoundaryArn(String delegatedRoleBoundaryArn) {
        this.delegatedRoleBoundaryArn = delegatedRoleBoundaryArn;
    }
    @JsonIgnore
    public String getExecutionOperationId() { return executionOperationId; }
    @JsonIgnore
    public void setExecutionOperationId(String operationId) { this.executionOperationId = operationId; }
    public String getChangeSetName() { return changeSetName; }
    public void setChangeSetName(String changeSetName) { this.changeSetName = changeSetName; }
    public String getStackName() { return stackName; }
    public void setStackName(String stackName) { this.stackName = stackName; }
    public String getStackId() { return stackId; }
    public void setStackId(String stackId) { this.stackId = stackId; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getExecutionStatus() { return executionStatus; }
    public void setExecutionStatus(String executionStatus) { this.executionStatus = executionStatus; }
    public String getStatusReason() { return statusReason; }
    public void setStatusReason(String statusReason) { this.statusReason = statusReason; }
    public String getTemplateBody() { return templateBody; }
    public void setTemplateBody(String templateBody) { this.templateBody = templateBody; }
    public String getProcessedTemplateBody() { return processedTemplateBody; }
    public void setProcessedTemplateBody(String processedTemplateBody) { this.processedTemplateBody = processedTemplateBody; }
    public String getRoleArn() { return roleArn; }
    public void setRoleArn(String roleArn) { this.roleArn = roleArn; }
    public String getIncludedTemplateBody() { return includedTemplateBody; }
    public void setIncludedTemplateBody(String includedTemplateBody) { this.includedTemplateBody = includedTemplateBody; }


    public String templateForExecution() {
        return includedTemplateBody != null ? includedTemplateBody : templateBody;
    }

    public Map<String, String> getParameters() { return parameters; }
    public void setParameters(Map<String, String> parameters) { this.parameters = parameters; }
    public List<String> getCapabilities() { return capabilities; }
    public void setCapabilities(List<String> capabilities) { this.capabilities = capabilities; }
    public List<String> getResourceTypes() { return resourceTypes == null ? List.of() : resourceTypes; }
    public void setResourceTypes(List<String> resourceTypes) {
        this.resourceTypes = resourceTypes == null ? null : List.copyOf(resourceTypes);
    }
    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags == null ? null : new LinkedHashMap<>(tags); }
    public String getChangeSetType() { return changeSetType; }
    public void setChangeSetType(String changeSetType) { this.changeSetType = changeSetType; }
    public List<ResourceToImport> getResourcesToImport() { return resourcesToImport; }
    public Map<String, String> getImportPhysicalIds() { return importPhysicalIds; }
    public void setImportPhysicalIds(Map<String, String> importPhysicalIds) {
        this.importPhysicalIds = Map.copyOf(importPhysicalIds);
    }
    public void setResourcesToImport(List<ResourceToImport> resourcesToImport) {
        this.resourcesToImport = List.copyOf(resourcesToImport);
    }
    public Instant getCreationTime() { return creationTime; }
    public void setCreationTime(Instant creationTime) { this.creationTime = creationTime; }
    public String getStackPolicyBody() { return stackPolicyBody; }
    public void setStackPolicyBody(String stackPolicyBody) { this.stackPolicyBody = stackPolicyBody; }
}
