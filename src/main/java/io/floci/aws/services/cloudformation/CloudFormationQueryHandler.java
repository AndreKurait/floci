package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsQueryBooleans;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.AwsRequestIds;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.DeploymentConfig;
import io.floci.aws.services.cloudformation.model.OperationEvent;
import io.floci.aws.services.cloudformation.model.ResourceToImport;
import io.floci.aws.services.cloudformation.model.RollbackConfiguration;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackDescriptions;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackInstance;
import io.floci.aws.services.cloudformation.model.StackOperation;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.model.StackSet;
import io.floci.aws.services.cloudformation.model.StackSetAutoDeploymentTarget;
import io.floci.aws.services.cloudformation.model.StackSetOperation;
import io.floci.aws.services.cloudformation.model.StackSetOperationPreferences;
import io.floci.aws.services.cloudformation.model.StackSetOperationResult;
import io.floci.aws.services.cloudformation.model.StackSettings;
import io.floci.aws.services.cloudformation.model.StackUpdateSnapshot;
import io.floci.aws.services.cloudformation.model.TemplateSummary;
import io.floci.aws.services.cloudformation.model.ValidationFinding;
import io.floci.aws.services.iam.IamService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Handles CloudFormation Query-protocol API calls (form-encoded POST, XML response).
 */
@ApplicationScoped
public class CloudFormationQueryHandler {

    private static final Logger LOG = Logger.getLogger(CloudFormationQueryHandler.class);
    private static final int MAX_STACK_SET_RESULTS = 100;
    private static final String NOT_CHECKED = "NOT_CHECKED";
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_INSTANT;
    private static final String CF_NS = "http://cloudformation.amazonaws.com/doc/2010-05-15/";

    @Inject
    Instance<CloudFormationDriftHandler> driftHandler;

    @Inject
    CloudFormationTypes cfnTypes;

    private final CloudFormationService cfnService;
    /** Reads the delegation a caller holds, for the cap a stack's roles have to carry. */
    private final IamService iamService;
    /** The caller this request signed as, which says whether a delegation caps what it creates. */
    private final RequestContext requestContext;
    private final IamEnforcementFilter enforcement;
    private final StackSetService stackSetService;

    public CloudFormationQueryHandler(CloudFormationService cfnService, StackSetService stackSetService) {
        this(cfnService, stackSetService, null, null, null);
    }

    @Inject
    public CloudFormationQueryHandler(CloudFormationService cfnService, StackSetService stackSetService,
                                      IamService iamService, RequestContext requestContext,
                                      IamEnforcementFilter enforcement) {
        this.cfnService = cfnService;
        this.stackSetService = stackSetService;
        this.iamService = iamService;
        this.requestContext = requestContext;
        this.enforcement = enforcement;
    }

    /**
     * The permissions boundary a delegation registered for this caller, or null for any other
     * caller. Read here because provisioning runs after the request returns: the stack remembers
     * it so a role the deployment creates carries the cap, which the partner guide puts on roles
     * "created or managed through temporary access".
     */
    private String delegatedRoleBoundary() {
        if (iamService == null || requestContext == null) {
            return null;
        }
        return iamService.delegatedRoleBoundaryArn(requestContext.getAccessKeyId()).orElse(null);
    }

    /**
     * What IAM asks CloudFormation of the resources a request names, the stack or the stack set a name names, reading
     * only: for a state machine's task, which has no HTTP request of its own.
     */
    public StoredResourceArns storedResourceArns() {
        return new CloudFormationStoredResourceArns(cfnService, stackSetService);
    }

    /**
     * As {@link #handle}, for a request a state machine's task makes as {@code roleArn}, whose permissions the stack
     * operation it starts has where the stack has no service role.
     */
    public Response handleAsRole(String action, MultivaluedMap<String, String> params, String region,
                                 String roleArn) {
        return cfnService.servedAsRole(roleArn, region, () -> handle(action, params, region));
    }

    public Response handle(String action, MultivaluedMap<String, String> sent, String region) {
        try {
            CloudFormationRequestShapes.check(action, sent);
        } catch (AwsException e) {
            return error(sent, e);
        }
        MultivaluedMap<String, String> params = namingTheStackSet(action, sent);
        if (asksForJson(params)
                && ("DescribeStackResource".equals(action) || "SignalResource".equals(action))) {
            return jsonAnswer(action, params, region);
        }
        return switch (action) {
            case "DetectStackDrift", "DetectStackResourceDrift",
                    "DescribeStackDriftDetectionStatus", "DescribeStackResourceDrifts" ->
                    driftHandler.get().handle(action, params, region);
            case "DescribeStacks" -> describeStacks(params, region);
            case "CreateStack" -> createStack(params, region);
            case "UpdateStack" -> updateStack(params, region);
            case "SignalResource" -> signalResource(params, region);
            case "DeleteStack" -> deleteStack(params, region);
            case "ContinueUpdateRollback" -> continueUpdateRollback(params, region);
            case "RollbackStack" -> rollbackStack(params, region);
            case "UpdateTerminationProtection" -> updateTerminationProtection(params, region);
            case "CreateChangeSet" -> createChangeSet(params, region);
            case "DescribeChangeSet" -> describeChangeSet(params, region);
            case "ExecuteChangeSet" -> executeChangeSet(params, region);
            case "DeleteChangeSet" -> deleteChangeSet(params, region);
            case "ListChangeSets" -> listChangeSets(params, region);
            case "DescribeStackEvents" -> describeStackEvents(params, region);
            case "DescribeEvents" -> describeEvents(params, region);
            case "DescribeStackResources" -> describeStackResources(params, region);
            case "ListStackResources" -> listStackResources(params, region);
            case "GetTemplate" -> getTemplate(params, region);
            case "GetTemplateSummary" -> getTemplateSummary(params, region);
            case "ValidateTemplate" -> validateTemplate(params, region);
            case "ListStacks" -> listStacks(params, region);
            case "ListExports" -> listExports(params, region);
            case "SetStackPolicy" -> setStackPolicy(params, region);
            case "GetStackPolicy" -> getStackPolicy(params, region);
            case "DescribeStackResource" -> describeStackResource(params, region);
            case "DescribeOrganizationsAccess" -> describeOrganizationsAccess();
            case "ActivateOrganizationsAccess" -> activateOrganizationsAccess();
            case "CreateStackSet" -> createStackSet(params, region);
            case "DescribeStackSet" -> describeStackSet(params, region);
            case "ListStackSets" -> listStackSets(params);
            case "UpdateStackSet" -> updateStackSet(params, region);
            case "DeleteStackSet" -> deleteStackSet(params);
            case "CreateStackInstances" -> createStackInstances(params);
            case "UpdateStackInstances" -> updateStackInstances(params);
            case "ListStackInstances" -> listStackInstances(params);
            case "DescribeStackInstance" -> describeStackInstance(params);
            case "DeleteStackInstances" -> deleteStackInstances(params);
            case "ListStackSetOperations" -> listStackSetOperations(params);
            case "DescribeStackSetOperation" -> describeStackSetOperation(params);
            case "StopStackSetOperation" -> stopStackSetOperation(params);
            case "ListStackSetOperationResults" -> listStackSetOperationResults(params);
            case "ListStackSetAutoDeploymentTargets" -> listStackSetAutoDeploymentTargets(params);
            case "ListTypes" -> listTypes(params, region);
            case "DescribeType" -> describeType(params, region);
            default -> xmlError("UnknownAction", "Action " + action + " is not supported.", 400);
        };
    }

    // ── DescribeStacks ────────────────────────────────────────────────────────

    private Response describeStacks(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        try {
            List<Stack> stacks = cfnService.describeStacks(stackName, region);
            XmlBuilder xml = new XmlBuilder()
                    .start("DescribeStacksResponse", CF_NS)
                    .start("DescribeStacksResult")
                    .start("Stacks");
            for (Stack s : stacks) {
                xml.raw(stackToXml(s, region));
            }
            xml.end("Stacks").end("DescribeStacksResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("DescribeStacksResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── CreateStack ───────────────────────────────────────────────────────────

    private Response createStack(MultivaluedMap<String, String> params, String region) {
        OnFailure onFailure = OnFailure.from(params.getFirst("OnFailure"));
        if (params.containsKey("DisableRollback") && params.containsKey("OnFailure")) {
            throw new AwsException("ValidationError",
                    "You can specify either DisableRollback or OnFailure, but not both.", 400);
        }
        DeploymentConfig deployment = StackSettingsRequest.deployment(params);
        if (deployment.disableRollback() && !params.containsKey("OnFailure")) {
            onFailure = OnFailure.DO_NOTHING;
        }
        String stackName = params.getFirst("StackName");
        String templateBody = params.getFirst("TemplateBody");
        String templateUrl = params.getFirst("TemplateURL");
        Map<String, String> parameters = extractParameters(params);
        List<String> capabilities = extractList(params, "Capabilities.member.");
        List<String> resourceTypes = resourceTypes(params);
        Map<String, String> tags = stackTags(params);
        String stackPolicy = cfnService.resolveStackPolicy(params.getFirst("StackPolicyBody"),
                params.getFirst("StackPolicyURL"), " to be applied after stack creation", region);

        boolean terminationProtection = Boolean.parseBoolean(params.getFirst("EnableTerminationProtection"));
        ChangeSet initial = cfnService.createChangeSetForCreateStack(stackName, "initial-create",
                templateBody, templateUrl, parameters, capabilities, resourceTypes, tags, region,
                params.getFirst("RoleARN"), terminationProtection, stackPolicy,
                ChangeSetOptions.of(StackSettingsRequest.settings(params), deployment));
        initial.setDisableValidation(disablesValidation(params));
        cfnService.recordDelegatedRoleBoundary(initial.getStackId(), region, delegatedRoleBoundary());
        try {
            cfnService.executeCreateChangeSet(initial.getStackId(), initial.getChangeSetId(), region, onFailure,
                    params.getFirst("ClientRequestToken"));
        } catch (AwsException e) {
            if (terminationProtection) {
                cfnService.clearProtectionAfterRejectedCreate(stackName, initial, region);
            }
            throw e;
        }

        String xml = new XmlBuilder()
                .start("CreateStackResponse", CF_NS)
                .start("CreateStackResult")
                .elem("StackId", initial.getStackId())
                .elem("OperationId", initial.getExecutionOperationId())
                .end("CreateStackResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("CreateStackResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    /** Whether the request leaves out what CloudFormation validates before it provisions anything. */
    private static boolean disablesValidation(MultivaluedMap<String, String> params) {
        return Boolean.parseBoolean(params.getFirst("DisableValidation"));
    }

    /** An optional boolean, false when absent; a value that is not a boolean is refused, not read as false. */
    private static boolean booleanParam(MultivaluedMap<String, String> params, String name) {
        String value = params.getFirst(name);
        return value != null && AwsQueryBooleans.parse(value);
    }

    private Response signalResource(MultivaluedMap<String, String> params, String region) {
        cfnService.signalResource(params.getFirst("StackName"), params.getFirst("LogicalResourceId"),
                params.getFirst("UniqueId"), params.getFirst("Status"), region);
        return Response.ok(emptyResult("SignalResourceResponse")).type("text/xml").build();
    }

    // ── UpdateStack ───────────────────────────────────────────────────────────

    private Response updateStack(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        String templateBody = params.getFirst("TemplateBody");
        String templateUrl = params.getFirst("TemplateURL");
        boolean usePreviousTemplate = Boolean.parseBoolean(params.getFirst("UsePreviousTemplate"));
        cfnService.validateTemplateSource(templateBody, templateUrl, usePreviousTemplate);
        DeploymentConfig deployment = StackSettingsRequest.deployment(params);
        cfnService.requireDisableRollbackWhenPaused(stackName, region, deployment.disableRollback());
        Map<String, String> parameters =
                extractParameters(params, cfnService.currentParameters(stackName, region));
        List<String> capabilities = extractList(params, "Capabilities.member.");
        List<String> resourceTypes = resourceTypes(params);
        Map<String, String> tags = stackTags(params);
        String stackPolicy = cfnService.resolveStackPolicy(params.getFirst("StackPolicyBody"),
                params.getFirst("StackPolicyURL"), " to be applied after stack update", region);

        ChangeSetOptions options = ChangeSetOptions.of(StackSettingsRequest.settings(params), deployment);
        String changeSetName = "update-" + UUID.randomUUID().toString().substring(0, 8);
        ChangeSet cs = usePreviousTemplate
                ? cfnService.createChangeSetFromPreviousTemplate(stackName, changeSetName,
                        parameters, capabilities, resourceTypes, tags, region, params.getFirst("RoleARN"), stackPolicy,
                        options)
                : cfnService.createChangeSetForUpdateStack(stackName, changeSetName,
                        templateBody, templateUrl, parameters, capabilities, resourceTypes, tags, region,
                        params.getFirst("RoleARN"), stackPolicy, options);
        // An update that submits what the stack already has is refused, and leaves no change set
        // behind, as UpdateStack does on AWS.
        if (CloudFormationService.NO_CHANGES_REASON.equals(cs.getStatusReason())) {
            cfnService.deleteChangeSet(stackName, cs.getChangeSetName(), region);
            return xmlError("ValidationError", "No updates are to be performed.", 400);
        }
        cs.setDisableValidation(disablesValidation(params));
        // An update is managing the stack's roles, which the guide caps the same way as creating
        // them, so the cap this caller's delegation registers travels with the stack from here too.
        cfnService.recordDelegatedRoleBoundary(cs.getStackId(), region, delegatedRoleBoundary());
        cfnService.executeChangeSetWithToken(cs.getStackId(), cs.getChangeSetId(), region,
                deployment.disableRollback(), params.getFirst("ClientRequestToken"));

        String xml = new XmlBuilder()
                .start("UpdateStackResponse", CF_NS)
                .start("UpdateStackResult")
                .elem("StackId", cs.getStackId())
                .elem("OperationId", cs.getExecutionOperationId())
                .end("UpdateStackResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("UpdateStackResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── DeleteStack ───────────────────────────────────────────────────────────

    private Response deleteStack(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        List<String> retainResources = extractList(params, "RetainResources.member.");
        try {
            cfnService.deleteStackWithRole(stackName, retainResources, region, params.getFirst("RoleARN"),
                    params.getFirst("ClientRequestToken"));
            String xml = new XmlBuilder()
                    .start("DeleteStackResponse", CF_NS)
                    .raw(AwsQueryResponse.responseMetadata())
                    .end("DeleteStackResponse")
                    .build();
            return Response.ok(xml).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── ContinueUpdateRollback ───────────────────────────────────────────────

    private Response continueUpdateRollback(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        List<String> resourcesToSkip = extractList(params, "ResourcesToSkip.member.");
        boolean forceRollback = Boolean.parseBoolean(params.getFirst("ForceRollback"));
        // ClientRequestToken is accepted; retried requests are not deduplicated.
        try {
            cfnService.continueUpdateRollback(stackName, resourcesToSkip, forceRollback, region,
                    params.getFirst("RoleARN"), params.getFirst("ClientRequestToken"));
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
        String xml = new XmlBuilder()
                .start("ContinueUpdateRollbackResponse", CF_NS)
                .raw("<ContinueUpdateRollbackResult/>")
                .raw(AwsQueryResponse.responseMetadata())
                .end("ContinueUpdateRollbackResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── RollbackStack ─────────────────────────────────────────────────────────

    private Response rollbackStack(MultivaluedMap<String, String> params, String region) {
        CloudFormationService.ClaimedRollback rollback;
        try {
            rollback = cfnService.rollbackStack(params.getFirst("StackName"),
                    booleanParam(params, "RetainExceptOnCreate"), region, params.getFirst("RoleARN"),
                    params.getFirst("ClientRequestToken"), delegatedRoleBoundary());
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
        String xml = new XmlBuilder()
                .start("RollbackStackResponse", CF_NS)
                .start("RollbackStackResult")
                .elem("StackId", rollback.stackId())
                .elem("OperationId", rollback.operationId())
                .end("RollbackStackResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("RollbackStackResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── UpdateTerminationProtection ─────────────────────────────────────────────

    private Response updateTerminationProtection(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        boolean enabled = Boolean.parseBoolean(params.getFirst("EnableTerminationProtection"));
        try {
            Stack stack = cfnService.updateTerminationProtection(stackName, enabled, region);
            String xml = new XmlBuilder()
                    .start("UpdateTerminationProtectionResponse", CF_NS)
                    .start("UpdateTerminationProtectionResult")
                    .elem("StackId", stack.getStackId())
                    .end("UpdateTerminationProtectionResult")
                    .raw(AwsQueryResponse.responseMetadata())
                    .end("UpdateTerminationProtectionResponse")
                    .build();
            return Response.ok(xml).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── SetStackPolicy / GetStackPolicy ─────────────────────────────────────────

    private Response setStackPolicy(MultivaluedMap<String, String> params, String region) {
        try {
            cfnService.setStackPolicy(params.getFirst("StackName"), params.getFirst("StackPolicyBody"),
                    params.getFirst("StackPolicyURL"), region);
            return Response.ok(emptyResult("SetStackPolicyResponse")).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response getStackPolicy(MultivaluedMap<String, String> params, String region) {
        try {
            String policy = cfnService.getStackPolicy(params.getFirst("StackName"), region);
            String xml = new XmlBuilder()
                    .start("GetStackPolicyResponse", CF_NS)
                    .start("GetStackPolicyResult")
                    .elem("StackPolicyBody", policy)
                    .end("GetStackPolicyResult")
                    .raw(AwsQueryResponse.responseMetadata())
                    .end("GetStackPolicyResponse")
                    .build();
            return Response.ok(xml).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── CreateChangeSet ───────────────────────────────────────────────────────

    private Response createChangeSet(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        String changeSetName = params.getFirst("ChangeSetName");
        String changeSetType = params.getFirst("ChangeSetType");
        String templateBody = params.getFirst("TemplateBody");
        String templateUrl = params.getFirst("TemplateURL");
        boolean usePreviousTemplate = Boolean.parseBoolean(params.getFirst("UsePreviousTemplate"));
        if (usePreviousTemplate && "CREATE".equalsIgnoreCase(changeSetType)) {
            throw new AwsException("ValidationError",
                    "UsePreviousTemplate cannot be specified for a CREATE change set", 400);
        }
        cfnService.validateTemplateSource(templateBody, templateUrl, usePreviousTemplate);
        Map<String, String> parameters =
                extractParameters(params, cfnService.currentParameters(stackName, region));
        List<String> capabilities = extractList(params, "Capabilities.member.");
        List<String> resourceTypes = resourceTypes(params);
        Map<String, String> tags = stackTags(params);

        String onStackFailure = params.getFirst("OnStackFailure");
        if ("DELETE".equals(onStackFailure) && !"CREATE".equalsIgnoreCase(changeSetType)) {
            throw new AwsException("ValidationError",
                    "OnStackFailure parameter can only be specified to DELETE when ChangeSetType is CREATE.", 400);
        }
        ChangeSetOptions options = new ChangeSetOptions(StackSettingsRequest.settings(params),
                StackSettingsRequest.deployment(params), params.getFirst("Description"), onStackFailure,
                Boolean.parseBoolean(params.getFirst("IncludeNestedStacks")), params.getFirst("ClientToken"),
                false);
        // The CreateChangeSet operation, unlike the change sets CreateStack/UpdateStack build
        // internally, may attach a CREATE change set to a stack still in REVIEW_IN_PROGRESS.
        ChangeSet cs = usePreviousTemplate
                ? cfnService.createChangeSetForRequestUsingPreviousTemplate(stackName, changeSetName,
                        parameters, capabilities, resourceTypes, tags, region, params.getFirst("RoleARN"),
                        changeSetType, extractResourcesToImport(params), disablesValidation(params), options)
                : cfnService.createChangeSetForRequest(stackName, changeSetName, changeSetType,
                        templateBody, templateUrl, parameters, capabilities, resourceTypes, tags, region,
                        params.getFirst("RoleARN"), extractResourcesToImport(params), disablesValidation(params),
                        options);

        String xml = new XmlBuilder()
                .start("CreateChangeSetResponse", CF_NS)
                .start("CreateChangeSetResult")
                .elem("Id", cs.getChangeSetId())
                .elem("StackId", cs.getStackId())
                .end("CreateChangeSetResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("CreateChangeSetResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── DescribeChangeSet ─────────────────────────────────────────────────────

    /**
     * The values with those masked that {@code template} or one of the stack's declares with {@code NoEcho}: a change
     * set keeps a value of the stack by {@code UsePreviousValue}, whatever its own template declares.
     */
    private static Map<String, String> maskedParameters(Map<String, String> values, Stack stack, String template) {
        StackUpdateSnapshot before = stack.getUpdateRollbackSnapshot();
        return NoEchoParameters.masked(values, template, stack.getTemplateBody(), stack.getOriginalTemplateBody(),
                stack.getDeployedTemplateBody(), before == null ? null : before.templateBody());
    }

    private Response describeChangeSet(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        String changeSetName = params.getFirst("ChangeSetName");
        try {
            ChangeSet cs = cfnService.describeChangeSet(stackName, changeSetName, region);
            List<CloudFormationService.ResourceChange> changes = cfnService.computeChangeSetChanges(cs, region);
            Map<String, String> policyActions = cfnService.policyActions(cs, changes, region);
            XmlBuilder xml = new XmlBuilder()
                    .start("DescribeChangeSetResponse", CF_NS)
                    .start("DescribeChangeSetResult")
                    .elem("ChangeSetId", cs.getChangeSetId())
                    .elem("ChangeSetName", cs.getChangeSetName())
                    .elem("StackId", cs.getStackId())
                    .elem("StackName", cs.getStackName())
                    .elem("Status", cs.getStatus())
                    .elem("ExecutionStatus", cs.getExecutionStatus())
                    .elem("StatusReason", cs.getStatusReason())
                    .elem("Description", cs.getDescription())
                    .elem("IncludeNestedStacks", cs.isIncludeNestedStacks())
                    .elem("OnStackFailure", cs.getOnStackFailure());
            xml.start("Capabilities");
            Objects.requireNonNullElse(cs.getCapabilities(), List.<String>of())
                    .forEach(capability -> xml.elem("member", capability));
            xml.end("Capabilities");
            Map<String, String> parameters = maskedParameters(cs.getParameters(),
                    cfnService.describeStacks(cs.getStackId(), region).getFirst(), cs.getTemplateBody());
            if (!parameters.isEmpty()) {
                pairs(xml, "Parameters", "ParameterKey", "ParameterValue", parameters);
            }
            if (cs.getTags() != null && !cs.getTags().isEmpty()) {
                pairs(xml, "Tags", "Key", "Value", cs.getTags());
            }
            xml.start("Changes");
            for (CloudFormationService.ResourceChange change : changes) {
                xml.start("member")
                   .elem("Type", "Resource")
                   .start("ResourceChange")
                   .elem("Action", change.action())
                   .elem("LogicalResourceId", change.logicalResourceId())
                   .elem("PhysicalResourceId", cfnService.publicPhysicalId(change.resourceType(), change.physicalResourceId()))
                   .elem("ResourceType", change.resourceType())
                   .elem("PolicyAction", policyActions.get(change.logicalResourceId()))
                   .elem("Replacement", change.replacement())
                   .raw(scopeAndDetails(change))
                   .end("ResourceChange")
                   .end("member");
            }
            xml.end("Changes")
               .elem("CreationTime", ISO.format(cs.getCreationTime()));
            settings(xml, cs.getSettings() == null ? StackSettings.NONE : cs.getSettings());
            deployment(xml, cs.getDeploymentConfig() == null
                    ? new DeploymentConfig(DeploymentConfig.STANDARD, false) : cs.getDeploymentConfig());
            xml.end("DescribeChangeSetResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("DescribeChangeSetResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private static void pairs(XmlBuilder xml, String list, String key, String value, Map<String, String> pairs) {
        xml.start(list);
        pairs.forEach((name, text) -> xml.start("member").elem(key, name).elem(value, text).end("member"));
        xml.end(list);
    }

    private static String scopeAndDetails(CloudFormationService.ResourceChange change) {
        XmlBuilder xml = new XmlBuilder();
        if (change.scope().isEmpty()) {
            xml.raw("<Scope/>");
        } else {
            xml.start("Scope");
            change.scope().forEach(attribute -> xml.elem("member", attribute));
            xml.end("Scope");
        }
        if (change.details().isEmpty()) {
            return xml.raw("<Details/>").build();
        }
        xml.start("Details");
        for (CloudFormationService.ChangeDetail detail : change.details()) {
            xml.start("member")
               .start("Target")
               .elem("Attribute", detail.attribute())
               .elem("Name", detail.name())
               .elem("RequiresRecreation", detail.requiresRecreation())
               .end("Target")
               .elem("Evaluation", detail.evaluation())
               .elem("ChangeSource", detail.changeSource())
               .elem("CausingEntity", detail.causingEntity())
               .end("member");
        }
        return xml.end("Details").build();
    }

    // ── ExecuteChangeSet ──────────────────────────────────────────────────────

    private Response executeChangeSet(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        String changeSetName = params.getFirst("ChangeSetName");
        try {
            cfnService.executeChangeSetForRequest(stackName, changeSetName, region,
                    params.containsKey("DisableRollback") ? booleanParam(params, "DisableRollback") : null,
                    params.getFirst("ClientRequestToken"));
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
        String xml = new XmlBuilder()
                .start("ExecuteChangeSetResponse", CF_NS)
                .raw("<ExecuteChangeSetResult/>")
                .raw(AwsQueryResponse.responseMetadata())
                .end("ExecuteChangeSetResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── DeleteChangeSet ───────────────────────────────────────────────────────

    private Response deleteChangeSet(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        String changeSetName = params.getFirst("ChangeSetName");
        try {
            cfnService.deleteChangeSet(stackName, changeSetName, region);
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
        String xml = new XmlBuilder()
                .start("DeleteChangeSetResponse", CF_NS)
                .raw("<DeleteChangeSetResult/>")
                .raw(AwsQueryResponse.responseMetadata())
                .end("DeleteChangeSetResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── ListChangeSets ────────────────────────────────────────────────────────

    private Response listChangeSets(MultivaluedMap<String, String> params, String region) {
        List<ChangeSet> changeSets = cfnService.listChangeSets(params.getFirst("StackName"), region);
        String token = params.getFirst("NextToken");
        if (token != null) {
            // Every change set is on the first page, so no token was issued.
            throw new AwsException("ValidationError", token + " is not a valid NextToken", 400);
        }
        XmlBuilder xml = new XmlBuilder()
                .start("ListChangeSetsResponse", CF_NS)
                .start("ListChangeSetsResult")
                .start("Summaries");
        for (ChangeSet cs : changeSets) {
            xml.start("member")
               .elem("StackId", cs.getStackId())
               .elem("StackName", cs.getStackName())
               .elem("ChangeSetId", cs.getChangeSetId())
               .elem("ChangeSetName", cs.getChangeSetName())
               .elem("ExecutionStatus", cs.getExecutionStatus())
               .elem("Status", cs.getStatus())
               .elem("StatusReason", cs.getStatusReason())
               .elem("CreationTime", ISO.format(cs.getCreationTime()))
               .elem("Description", cs.getDescription())
               .elem("IncludeNestedStacks", cs.isIncludeNestedStacks())
               .end("member");
        }
        xml.end("Summaries").end("ListChangeSetsResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("ListChangeSetsResponse");
        return Response.ok(xml.build()).type("text/xml").build();
    }

    // ── DescribeStackEvents ───────────────────────────────────────────────────

    private Response describeStackEvents(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        try {
            List<StackEvent> events = cfnService.describeStackEvents(stackName, region);
            XmlBuilder xml = new XmlBuilder()
                    .start("DescribeStackEventsResponse", CF_NS)
                    .start("DescribeStackEventsResult")
                    .start("StackEvents");
            for (StackEvent e : events) {
                xml.start("member")
                   .elem("EventId", e.getEventId())
                   .elem("StackId", e.getStackId())
                   .elem("StackName", e.getStackName())
                    .elem("ClientRequestToken", e.getClientRequestToken())
                   .elem("OperationId", e.getOperationId())
                   .elem("LogicalResourceId", e.getLogicalResourceId())
                   .elem("PhysicalResourceId", cfnService.publicPhysicalId(e.getResourceType(), e.getPhysicalResourceId()))
                   .elem("ResourceType", e.getResourceType())
                   .elem("ResourceStatus", e.getResourceStatus())
                   .elem("ResourceStatusReason", e.getResourceStatusReason())
                   .elem("DetailedStatus", e.getDetailedStatus())
                   .elem("Timestamp", ISO.format(e.getTimestamp()))
                   .end("member");
            }
            xml.end("StackEvents").end("DescribeStackEventsResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("DescribeStackEventsResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── DescribeEvents ────────────────────────────────────────────────────────

    private Response describeEvents(MultivaluedMap<String, String> params, String region) {
        StackOperations.Page page = cfnService.describeEvents(params.getFirst("StackName"),
                params.getFirst("ChangeSetName"), params.getFirst("OperationId"),
                Boolean.parseBoolean(params.getFirst("Filters.FailedEvents")), params.getFirst("NextToken"), region);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeEventsResponse", CF_NS)
                .start("DescribeEventsResult")
                .start("OperationEvents");
        for (OperationEvent row : page.events()) {
            StackOperation operation = row.operation();
            StackEvent event = row.progress();
            ValidationFinding finding = row.finding();
            xml.start("member")
               .elem("EventId", row.eventId())
               .elem("OperationId", operation.getOperationId())
               .elem("Timestamp", ISO.format(row.timestamp()));
            if (finding != null) {
                xml.elem("StackId", page.stackId())
                   .elem("EventType", "VALIDATION_ERROR")
                   .elem("OperationType", operation.getOperationType())
                   .elem("LogicalResourceId", finding.logicalResourceId())
                   .elem("PhysicalResourceId", "")
                   .elem("ResourceType", finding.resourceType())
                   .elem("ValidationName", finding.validationName())
                   .elem("ValidationStatus", "FAILED")
                   .elem("ValidationFailureMode", "FAIL")
                   .elem("ValidationStatusReason", finding.reason())
                   .elem("ValidationPath", finding.path());
            } else if (event == null) {
                xml.elem("StackId", page.stackId())
                   .elem("EventType", "STACK_EVENT")
                   .elem("OperationType", operation.getOperationType())
                   .elem("OperationStatus", row.end() ? operation.getStatus() : StackOperation.IN_PROGRESS)
                   .elem("StartTime", ISO.format(operation.getStartTime()));
                if (row.end()) {
                    xml.elem("EndTime", ISO.format(operation.getEndTime()));
                }
            } else {
                String physicalId = cfnService.publicPhysicalId(event.getResourceType(), event.getPhysicalResourceId());
                xml.elem("StackId", event.getStackId())
                   .elem("EventType", row.failure() ? "PROVISIONING_ERROR" : "PROGRESS")
                   .elem("ClientRequestToken", event.getClientRequestToken())
                   .elem("LogicalResourceId", event.getLogicalResourceId())
                   .elem("PhysicalResourceId", physicalId == null ? "" : physicalId)
                   .elem("ResourceType", event.getResourceType())
                   .elem("ResourceStatus", event.getResourceStatus())
                   .elem("ResourceStatusReason", event.getResourceStatusReason())
                   .elem("DetailedStatus", event.getDetailedStatus());
            }
            xml.end("member");
        }
        return Response.ok(xml.end("OperationEvents")
                .elem("NextToken", page.nextToken())
                .end("DescribeEventsResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("DescribeEventsResponse")
                .build()).type("text/xml").build();
    }

    private static void lastOperations(XmlBuilder xml, Stack stack) {
        List<StackOperation> latest = StackOperations.latest(stack);
        if (latest.isEmpty()) {
            return;
        }
        xml.start("LastOperations");
        for (StackOperation operation : latest) {
            xml.start("member")
               .elem("OperationType", operation.getOperationType())
               .elem("OperationId", operation.getOperationId())
               .end("member");
        }
        xml.end("LastOperations");
    }

    // ── DescribeStackResources ────────────────────────────────────────────────

    private Response describeStackResources(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        try {
            CloudFormationService.StackResourcesView view = cfnService.describeStackResourcesView(stackName,
                    params.getFirst("LogicalResourceId"), params.getFirst("PhysicalResourceId"), region);
            // The view carries the stack's own name and id, not what the caller passed: that may
            // be an ARN, or absent entirely when the call named only a PhysicalResourceId.
            return stackResourcesXml(view, region);
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response listStackResources(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        try {
            CloudFormationService.StackResourcesView view =
                    cfnService.describeStackResourcesView(stackName, null, null, region);
            KnownDrift drift = knownDrift(view.stackId(), region);
            XmlBuilder xml = new XmlBuilder()
                    .start("ListStackResourcesResponse", CF_NS)
                    .start("ListStackResourcesResult")
                    .start("StackResourceSummaries");
            for (StackResource r : view.resources()) {
                xml.start("member")
                   .elem("LogicalResourceId", r.getLogicalId())
                   .elem("PhysicalResourceId", cfnService.publicPhysicalId(r.getResourceType(), r.getPhysicalId()))
                   .elem("ResourceType", r.getResourceType())
                   .elem("ResourceStatus", r.getStatus())
                   .elem("ResourceStatusReason", r.getStatusReason())
                   .elem("LastUpdatedTimestamp", ISO.format(r.getTimestamp()));
                resourceDrift(xml, drift.resourceStatus(r));
                xml.end("member");
            }
            xml.end("StackResourceSummaries").end("ListStackResourcesResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("ListStackResourcesResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    /**
     * The answer to {@code ContentType=JSON}, which the instance tools cfn-init, cfn-get-metadata and cfn-signal ask
     * for and read: the XML answer's elements under the same names, a time as seconds since 1970.
     */
    private Response jsonAnswer(String action, MultivaluedMap<String, String> params, String region) {
        ObjectNode answer = JsonNodeFactory.instance.objectNode();
        try {
            ObjectNode content = JsonNodeFactory.instance.objectNode();
            if ("SignalResource".equals(action)) {
                signalResource(params, region);
            } else {
                StackResourceDetail detail = stackResourceDetail(params, region);
                ObjectNode json = content.putObject("DescribeStackResourceResult").putObject("StackResourceDetail");
                detail.elements().forEach((name, value) -> {
                    if (value != null) {
                        json.put(name, value);
                    }
                });
                json.put("LastUpdatedTimestamp", detail.updated().toEpochMilli() / 1000.0);
                json.putObject("DriftInformation").put("StackResourceDriftStatus", detail.driftStatus());
            }
            content.putObject("ResponseMetadata").put("RequestId", AwsRequestIds.current());
            answer.set(action + "Response", content);
        } catch (AwsException e) {
            return error(params, e);
        }
        return Response.ok(answer.toString()).type(MediaType.APPLICATION_JSON).build();
    }

    /** The error {@code e} in the format the request asks for, JSON or XML. */
    Response error(MultivaluedMap<String, String> params, AwsException e) {
        int status = e.getHttpStatus();
        if (!asksForJson(params)) {
            return xmlError(e.getErrorCode(), e.getMessage(), status);
        }
        ObjectNode answer = JsonNodeFactory.instance.objectNode();
        answer.putObject("Error").put("Code", e.getErrorCode()).put("Message", e.getMessage())
                .put("Type", status >= 500 ? "Receiver" : "Sender");
        answer.put("RequestId", AwsRequestIds.current());
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(answer.toString()).build();
    }

    private static boolean asksForJson(MultivaluedMap<String, String> params) {
        return "JSON".equalsIgnoreCase(params.getFirst("ContentType"));
    }

    /**
     * A resource as DescribeStackResource answers it: its text elements in their order, its last change, and what
     * drift detection found of it.
     */
    private record StackResourceDetail(Map<String, String> elements, Instant updated, String driftStatus) {
    }

    private StackResourceDetail stackResourceDetail(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        String logicalId = params.getFirst("LogicalResourceId");
        List<String> missing = new ArrayList<>();
        if (stackName == null) {
            missing.add(SmithyValidationErrors.notNull("stackName"));
        }
        if (logicalId == null) {
            missing.add(SmithyValidationErrors.notNull("logicalResourceId"));
        }
        if (!missing.isEmpty()) {
            throw new AwsException("ValidationError", SmithyValidationErrors.message(missing), 400);
        }
        CloudFormationService.StackResourcesView view =
                cfnService.describeStackResourceView(stackName, region);
        StackResource res = view.resources().stream()
                .filter(r -> logicalId.equals(r.getLogicalId()))
                .findFirst()
                .orElseThrow(() -> new AwsException("ValidationError",
                        "Resource " + logicalId + " does not exist for stack " + stackName, 400));
        Map<String, String> elements = new LinkedHashMap<>();
        elements.put("StackName", view.stackName());
        elements.put("StackId", view.stackId());
        elements.put("LogicalResourceId", res.getLogicalId());
        elements.put("PhysicalResourceId", cfnService.publicPhysicalId(res.getResourceType(), res.getPhysicalId()));
        elements.put("ResourceType", res.getResourceType());
        elements.put("ResourceStatus", res.getStatus());
        elements.put("ResourceStatusReason", res.getStatusReason());
        elements.put("Metadata", res.getMetadata() == null ? "{}" : res.getMetadata());
        return new StackResourceDetail(elements, res.getTimestamp(),
                knownDrift(view.stackId(), region).resourceStatus(res));
    }

    private Response describeStackResource(MultivaluedMap<String, String> params, String region) {
        try {
            StackResourceDetail detail = stackResourceDetail(params, region);
            XmlBuilder xml = new XmlBuilder()
                    .start("DescribeStackResourceResponse", CF_NS)
                    .start("DescribeStackResourceResult")
                    .start("StackResourceDetail");
            detail.elements().forEach(xml::elem);
            xml.elem("LastUpdatedTimestamp", ISO.format(detail.updated()));
            resourceDrift(xml, detail.driftStatus());
            xml.end("StackResourceDetail")
                    .end("DescribeStackResourceResult")
                    .raw(AwsQueryResponse.responseMetadata())
                    .end("DescribeStackResourceResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── GetTemplate ───────────────────────────────────────────────────────────

    private Response getTemplate(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        String changeSetName = params.getFirst("ChangeSetName");
        String templateStage = params.getFirst("TemplateStage");
        try {
            CloudFormationService.TemplateResponse template =
                    cfnService.getTemplate(stackName, changeSetName, templateStage, region);
            XmlBuilder xml = new XmlBuilder()
                    .start("GetTemplateResponse", CF_NS)
                    .start("GetTemplateResult")
                    .elem("TemplateBody", template.body());

            xml.start("StagesAvailable");
            for (String stage : template.stagesAvailable()) {
                xml.elem("member", stage);
            }
            xml.end("StagesAvailable");

            xml.end("GetTemplateResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("GetTemplateResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    /**
     * The request with the name of the stack set that it names by its ID: a {@code StackSetName} is "the name or unique
     * ID of the StackSet" in each of them but {@code CreateStackSet}.
     *
     * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/APIReference/API_ListStackInstances.html">ListStackInstances</a>
     */
    private MultivaluedMap<String, String> namingTheStackSet(String action, MultivaluedMap<String, String> params) {
        String given = params.getFirst("StackSetName");
        if (given == null || given.indexOf(':') < 0 || "CreateStackSet".equals(action)) {
            return params;
        }
        MultivaluedMap<String, String> named = new MultivaluedHashMap<>(params);
        named.putSingle("StackSetName", stackSetService.nameOf(given));
        return named;
    }

    // ── GetTemplateSummary ────────────────────────────────────────────────────

    private Response getTemplateSummary(MultivaluedMap<String, String> params, String region) {
        String stackName = params.getFirst("StackName");
        String templateBody = params.getFirst("TemplateBody");
        String templateUrl = params.getFirst("TemplateURL");
        String stackSetName = params.getFirst("StackSetName");
        try {
            CloudFormationService.requireOneTemplate(stackName, stackSetName, templateBody, templateUrl);
            boolean isOfStackSet = stackSetName != null && !stackSetName.isBlank();
            TemplateSummary summary = isOfStackSet
                    ? cfnService.keptTemplateSummary(stackSetService.describeStackSet(stackSetName).getTemplateBody())
                    : cfnService.getTemplateSummary(stackName, templateBody, templateUrl, region);

            XmlBuilder xml = new XmlBuilder()
                    .start("GetTemplateSummaryResponse", CF_NS)
                    .start("GetTemplateSummaryResult");

            xml.start("ResourceTypes");
            for (String type : summary.resourceTypes()) {
                xml.elem("member", type);
            }
            xml.end("ResourceTypes");

            xml.elem("Version", summary.version());
            xml.elem("Description", summary.description());

            xml.start("Parameters");
            for (TemplateSummary.ParameterDeclaration p : summary.parameters()) {
                xml.start("member")
                   .elem("ParameterKey", p.parameterKey())
                   .elem("DefaultValue", p.defaultValue())
                   .elem("NoEcho", p.noEcho())
                   .elem("Description", p.description())
                   .elem("ParameterType", p.parameterType());
                xml.start("ParameterConstraints");
                if (!p.allowedValues().isEmpty()) {
                    xml.start("AllowedValues");
                    for (String allowedValue : p.allowedValues()) {
                        xml.elem("member", allowedValue);
                    }
                    xml.end("AllowedValues");
                }
                xml.end("ParameterConstraints");
                xml.end("member");
            }
            xml.end("Parameters");

            xml.start("Capabilities");
            for (String capability : summary.capabilities()) {
                xml.elem("member", capability);
            }
            xml.end("Capabilities");
            xml.elem("CapabilitiesReason", summary.capabilitiesReason());

            xml.start("DeclaredTransforms");
            for (String transform : summary.declaredTransforms()) {
                xml.elem("member", transform);
            }
            xml.end("DeclaredTransforms");

            xml.start("ResourceIdentifierSummaries");
            for (TemplateSummary.ResourceIdentifierSummary identifiers : summary.resourceIdentifierSummaries()) {
                xml.start("member").elem("ResourceType", identifiers.resourceType()).start("ResourceIdentifiers");
                identifiers.resourceIdentifiers().forEach(identifier -> xml.elem("member", identifier));
                xml.end("ResourceIdentifiers").start("LogicalResourceIds");
                identifiers.logicalResourceIds().forEach(logicalId -> xml.elem("member", logicalId));
                xml.end("LogicalResourceIds").end("member");
            }
            xml.end("ResourceIdentifierSummaries");
            xml.elem("Metadata", summary.metadata());

            xml.end("GetTemplateSummaryResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("GetTemplateSummaryResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── ValidateTemplate ──────────────────────────────────────────────────────

    private Response validateTemplate(MultivaluedMap<String, String> params, String region) {
        try {
            cfnService.validateTemplate(params.getFirst("TemplateBody"), params.getFirst("TemplateURL"), region);
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
        String xml = new XmlBuilder()
                .start("ValidateTemplateResponse", CF_NS)
                .start("ValidateTemplateResult")
                .raw("<Parameters/><Capabilities/><CapabilitiesReason/>")
                .end("ValidateTemplateResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("ValidateTemplateResponse")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    // ── ListStacks ────────────────────────────────────────────────────────────

    private Response listStacks(MultivaluedMap<String, String> params, String region) {
        List<String> statusFilter = extractList(params, "StackStatusFilter.member.");
        XmlBuilder xml = new XmlBuilder()
                .start("ListStacksResponse", CF_NS)
                .start("ListStacksResult")
                .start("StackSummaries");
        for (Stack s : cfnService.listStacks(region)) {
            String status = cfnService.reportedStackStatus(s);
            if (!statusFilter.isEmpty() && !statusFilter.contains(status)) {
                continue;
            }
            xml.start("member")
               .elem("StackId", s.getStackId())
               .elem("StackName", s.getStackName())
               .elem("StackStatus", status)
               .elem("StackStatusReason", statusReason(s, status))
               .elem("TemplateDescription", cfnService.descriptions(s).description());
            stackTimes(xml, s);
            nesting(xml, s);
            stackDrift(xml, knownDrift(s.getStackId(), region));
            lastOperations(xml, s);
            xml.end("member");
        }
        xml.end("StackSummaries").end("ListStacksResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("ListStacksResponse");
        return Response.ok(xml.build()).type("text/xml").build();
    }

    // ── ListExports ─────────────────────────────────────────────────────────

    private Response listExports(MultivaluedMap<String, String> params, String region) {
        Map<String, CloudFormationService.ExportEntry> exportEntries = cfnService.listExports(region);
        XmlBuilder xml = new XmlBuilder()
                .start("ListExportsResponse", CF_NS)
                .start("ListExportsResult")
                .start("Exports");
        for (CloudFormationService.ExportEntry entry : exportEntries.values()) {
            xml.start("member")
               .elem("ExportingStackId", entry.exportingStackId())
               .elem("Name", entry.name())
               .elem("Value", entry.value())
               .end("member");
        }
        xml.end("Exports").end("ListExportsResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("ListExportsResponse");
        return Response.ok(xml.build()).type("text/xml").build();
    }

    // ── ListTypes / DescribeType ──────────────────────────────────────────────

    private Response listTypes(MultivaluedMap<String, String> params, String region) {
        try {
            String maxResults = params.getFirst("MaxResults");
            PaginatedResult<CloudFormationTypes.TypeInfo> page = cfnTypes.list(params.getFirst("Visibility"),
                    params.getFirst("Type"), params.getFirst("DeprecatedStatus"), params.getFirst("ProvisioningType"),
                    maxResults == null ? null : Integer.valueOf(maxResults), params.getFirst("NextToken"));
            XmlBuilder xml = new XmlBuilder().start("ListTypesResponse", CF_NS).start("ListTypesResult")
                    .start("TypeSummaries");
            for (CloudFormationTypes.TypeInfo info : page.items()) {
                xml.start("member")
                        .elem("Type", "RESOURCE")
                        .elem("TypeName", info.typeName())
                        .elem("DefaultVersionId", "00000001")
                        .elem("TypeArn", CloudFormationTypes.arn(region, info.typeName()))
                        .elem("Description", info.description())
                        .elem("IsActivated", "true")
                        .end("member");
            }
            xml.end("TypeSummaries");
            if (page.nextToken() != null) {
                xml.elem("NextToken", page.nextToken());
            }
            xml.end("ListTypesResult").raw(AwsQueryResponse.responseMetadata()).end("ListTypesResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (NumberFormatException invalid) {
            return xmlError("ValidationError", "MaxResults must be a number.", 400);
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response describeType(MultivaluedMap<String, String> params, String region) {
        try {
            CloudFormationTypes.TypeInfo info = cfnTypes.describe(params.getFirst("Type"), params.getFirst("TypeName"));
            String xml = new XmlBuilder().start("DescribeTypeResponse", CF_NS).start("DescribeTypeResult")
                    .elem("Arn", CloudFormationTypes.arn(region, info.typeName()))
                    .elem("Type", "RESOURCE")
                    .elem("TypeName", info.typeName())
                    .elem("DefaultVersionId", "00000001")
                    .elem("IsDefaultVersion", "true")
                    .elem("Description", info.description())
                    .elem("Schema", CloudFormationTypes.schema(info))
                    .elem("ProvisioningType", "FULLY_MUTABLE")
                    .elem("DeprecatedStatus", "LIVE")
                    .elem("Visibility", "PUBLIC")
                    .elem("IsActivated", "true")
                    .end("DescribeTypeResult").raw(AwsQueryResponse.responseMetadata()).end("DescribeTypeResponse")
                    .build();
            return Response.ok(xml).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private KnownDrift knownDrift(String stackId, String region) {
        return driftHandler == null || !driftHandler.isResolvable() ? KnownDrift.NONE
                : driftHandler.get().known(stackId, region);
    }

    private static void stackDrift(XmlBuilder xml, KnownDrift drift) {
        Instant checked = drift.lastCheck();
        xml.start("DriftInformation").elem("StackDriftStatus", drift.stackStatus())
                .elem("LastCheckTimestamp", checked == null ? null : ISO.format(checked))
                .end("DriftInformation");
    }

    private static void resourceDrift(XmlBuilder xml, String status) {
        xml.start("DriftInformation").elem("StackResourceDriftStatus", status).end("DriftInformation");
    }

    private static void settings(XmlBuilder xml, StackSettings settings) {
        xml.start("NotificationARNs");
        if (settings.notificationArns() != null) {
            settings.notificationArns().forEach(topic -> xml.elem("member", topic));
        }
        xml.end("NotificationARNs").start("RollbackConfiguration");
        RollbackConfiguration rollback = settings.rollbackConfiguration();
        if (rollback != null) {
            if (rollback.triggers() != null) {
                xml.start("RollbackTriggers");
                rollback.triggers().forEach(trigger -> xml.start("member").elem("Arn", trigger.arn())
                        .elem("Type", trigger.type()).end("member"));
                xml.end("RollbackTriggers");
            }
            xml.elem("MonitoringTimeInMinutes", text(rollback.monitoringTimeInMinutes()));
        }
        xml.end("RollbackConfiguration");
    }

    private static void deployment(XmlBuilder xml, DeploymentConfig deployment) {
        xml.start("DeploymentConfig").elem("Mode", deployment.mode())
                .elem("DisableRollback", deployment.disableRollback()).end("DeploymentConfig");
    }

    private static String text(Integer number) {
        return number == null ? null : number.toString();
    }

    private static String statusReason(Stack s, String status) {
        return "DELETE_IN_PROGRESS".equals(status) ? null : s.getStatusReason();
    }

    private static void stackTimes(XmlBuilder xml, Stack s) {
        xml.elem("CreationTime", ISO.format(s.getCreationTime()))
                .elem("LastUpdatedTime", s.getLastUpdatedTime() == null ? null : ISO.format(s.getLastUpdatedTime()))
                .elem("DeletionTime", s.getDeletionTime() == null ? null : ISO.format(s.getDeletionTime()));
    }

    private void nesting(XmlBuilder xml, Stack s) {
        xml.elem("ParentId", s.getParentId()).elem("RootId", cfnService.rootId(s));
    }

    private String stackToXml(Stack s, String region) {
        String status = cfnService.reportedStackStatus(s);
        StackDescriptions descriptions = cfnService.descriptions(s);
        XmlBuilder xml = new XmlBuilder().start("member")
                .elem("StackId", s.getStackId())
                .elem("StackName", s.getStackName())
                .elem("ChangeSetId", s.getChangeSetId())
                .elem("Description", descriptions.description())
                .elem("StackStatus", status)
                .elem("StackStatusReason", statusReason(s, status))
                .elem("DisableRollback", s.isDisableRollback())
                .elem("EnableTerminationProtection", s.isEnableTerminationProtection())
                .elem("RoleARN", s.getRoleArn());
        stackTimes(xml, s);
        nesting(xml, s);
        stackDrift(xml, knownDrift(s.getStackId(), region));
        xml.elem("TimeoutInMinutes", text(s.getSettings().timeoutInMinutes()));
        settings(xml, s.getSettings());
        deployment(xml, new DeploymentConfig(
                Objects.requireNonNullElse(s.getDeploymentMode(), DeploymentConfig.STANDARD), s.isDisableRollback()));
        // A stack without any has no element, unlike its tags.
        if (!s.getCapabilities().isEmpty()) {
            xml.start("Capabilities");
            s.getCapabilities().forEach(capability -> xml.elem("member", capability));
            xml.end("Capabilities");
        }
        Map<String, String> parameters = maskedParameters(s.parametersSnapshot(), s, s.getTemplateBody());
        if (!parameters.isEmpty()) {
            xml.start("Parameters");
            parameters.forEach((k, v) ->
                    xml.start("member")
                       .elem("ParameterKey", k)
                       .elem("ParameterValue", v)
                       .end("member"));
            xml.end("Parameters");
        }
        Map<String, String> outputs = s.outputsSnapshot();
        if (!outputs.isEmpty()) {
            xml.start("Outputs");
            Map<String, String> outputExportNames = s.outputExportNamesSnapshot();
            outputs.forEach((k, v) ->
                    xml.start("member")
                       .elem("OutputKey", k)
                       .elem("OutputValue", v)
                       .elem("Description", descriptions.outputs().get(k))
                       .elem("ExportName", outputExportNames.get(k))
                       .end("member"));
            xml.end("Outputs");
        }
        xml.start("Tags");
        s.tagsSnapshot().forEach((k, v) ->
                xml.start("member")
                   .elem("Key", k)
                   .elem("Value", v)
                   .end("member"));
        xml.end("Tags");
        lastOperations(xml, s);
        xml.end("member");
        return xml.build();
    }

    private Response stackResourcesXml(CloudFormationService.StackResourcesView view, String region) {
        KnownDrift drift = knownDrift(view.stackId(), region);
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeStackResourcesResponse", CF_NS)
                .start("DescribeStackResourcesResult")
                .start("StackResources");
        for (StackResource r : view.resources()) {
            xml.start("member")
               .elem("StackName", view.stackName())
               .elem("StackId", view.stackId())
               .elem("LogicalResourceId", r.getLogicalId())
               .elem("PhysicalResourceId", cfnService.publicPhysicalId(r.getResourceType(), r.getPhysicalId()))
               .elem("ResourceType", r.getResourceType())
               .elem("ResourceStatus", r.getStatus())
               .elem("ResourceStatusReason", r.getStatusReason())
               .elem("Timestamp", ISO.format(r.getTimestamp()));
            resourceDrift(xml, drift.resourceStatus(r));
            xml.end("member");
        }
        xml.end("StackResources").end("DescribeStackResourcesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeStackResourcesResponse");
        return Response.ok(xml.build()).type("text/xml").build();
    }

    private List<ResourceToImport> extractResourcesToImport(MultivaluedMap<String, String> params) {
        List<ResourceToImport> resources = new ArrayList<>();
        for (int index = 1; ; index++) {
            String prefix = "ResourcesToImport.member." + index + ".";
            if (params.keySet().stream().noneMatch(key -> key.startsWith(prefix))) {
                break;
            }
            String type = params.getFirst(prefix + "ResourceType");
            String logicalId = params.getFirst(prefix + "LogicalResourceId");
            if (type == null || type.isBlank() || logicalId == null || logicalId.isBlank()) {
                throw new AwsException("ValidationError",
                        "Each ResourcesToImport member requires ResourceType and LogicalResourceId", 400);
            }
            Map<String, String> identifiers = new HashMap<>();
            for (int entry = 1; ; entry++) {
                String identifierPrefix = prefix + "ResourceIdentifier.entry." + entry + ".";
                if (params.keySet().stream().noneMatch(key -> key.startsWith(identifierPrefix))) {
                    break;
                }
                String key = params.getFirst(identifierPrefix + "key");
                String value = params.getFirst(identifierPrefix + "value");
                if (key == null || key.isBlank() || value == null || value.isBlank()
                        || identifiers.putIfAbsent(key, value) != null) {
                    throw new AwsException("ValidationError",
                            "ResourceIdentifier must contain unique, nonempty keys and values", 400);
                }
            }
            resources.add(new ResourceToImport(type, logicalId, identifiers));
        }
        return resources;
    }

    private Map<String, String> extractParameters(MultivaluedMap<String, String> params) {
        return extractParameters(params, Map.of());
    }

    /**
     * @param previousParameters the stack's currently deployed parameters, consulted when a member
     *                           sets {@code UsePreviousValue=true} instead of a {@code ParameterValue}.
     *                           A member naming one that has no deployed value is left out: there is
     *                           no value to keep, so the template's Default applies, or none.
     */
    private Map<String, String> extractParameters(
            MultivaluedMap<String, String> params, Map<String, String> previousParameters) {
        Map<String, String> result = new LinkedHashMap<>();
        for (int i = 1; ; i++) {
            String key = params.getFirst("Parameters.member." + i + ".ParameterKey");
            if (key == null) {
                break;
            }
            String value;
            if (Boolean.parseBoolean(params.getFirst("Parameters.member." + i + ".UsePreviousValue"))) {
                value = previousParameters.get(key);
                if (value == null) {
                    continue;
                }
            } else {
                value = params.getFirst("Parameters.member." + i + ".ParameterValue");
            }
            result.put(key, value != null ? value : "");
        }
        return result;
    }

    /** The tags a request gives a stack, or null where it gives none. */
    private Map<String, String> stackTags(MultivaluedMap<String, String> params) {
        Map<String, String> tags = extractTags(params);
        if (tags != null) {
            CfnStackTags.require(tags);
        }
        return tags;
    }

    private Map<String, String> extractTags(MultivaluedMap<String, String> params) {
        Map<String, String> result = new HashMap<>();
        int i = 1;
        while (true) {
            String key = params.getFirst("Tags.member." + i + ".Key");
            String value = params.getFirst("Tags.member." + i + ".Value");
            if (key == null) {
                break;
            }
            result.put(key, value != null ? value : "");
            i++;
        }
        boolean supplied = params.keySet().stream().anyMatch(name ->
                "Tags".equals(name) || "Tags.member".equals(name) || name.startsWith("Tags.member."));
        return supplied ? result : null;
    }

    /**
     * The resource types a create or update says it works with, {@code ResourceTypes}, read as every Query list is
     * ({@link AwsQueryLists}), so the stack is held to the same list IAM's {@code cloudformation:ResourceTypes} reads.
     */
    private static List<String> resourceTypes(MultivaluedMap<String, String> params) {
        return AwsQueryLists.values(params, "ResourceTypes", null);
    }

    private List<String> extractList(MultivaluedMap<String, String> params, String prefix) {
        List<String> result = new ArrayList<>();
        int i = 1;
        while (true) {
            String val = params.getFirst(prefix + i);
            if (val == null) {
                break;
            }
            result.add(val);
            i++;
        }
        return result;
    }

    private String emptyResult(String responseName) {
        return new XmlBuilder()
                .start(responseName, CF_NS)
                .raw(AwsQueryResponse.responseMetadata())
                .end(responseName)
                .build();
    }

    // ── StackSets ─────────────────────────────────────────────────────────────

    private Response describeOrganizationsAccess() {
        String xml = new XmlBuilder().start("DescribeOrganizationsAccessResponse", CF_NS)
                .start("DescribeOrganizationsAccessResult")
                .elem("Status", stackSetService.isOrganizationsAccessEnabled() ? "ENABLED" : "DISABLED")
                .end("DescribeOrganizationsAccessResult").raw(AwsQueryResponse.responseMetadata())
                .end("DescribeOrganizationsAccessResponse").build();
        return Response.ok(xml).type("text/xml").build();
    }

    private Response activateOrganizationsAccess() {
        try {
            stackSetService.activateOrganizationsAccess();
            String xml = new XmlBuilder().start("ActivateOrganizationsAccessResponse", CF_NS)
                    .start("ActivateOrganizationsAccessResult").end("ActivateOrganizationsAccessResult")
                    .raw(AwsQueryResponse.responseMetadata()).end("ActivateOrganizationsAccessResponse").build();
            return Response.ok(xml).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response listStackSetAutoDeploymentTargets(MultivaluedMap<String, String> params) {
        try {
            String stackSetName = params.getFirst("StackSetName");
            PaginatedResult<StackSetAutoDeploymentTarget> targets = page(params, "targets/" + stackSetName,
                    stackSetService.autoDeploymentTargetsAsked(stackSetName),
                    StackSetAutoDeploymentTarget::getOrganizationalUnitId, Comparator.naturalOrder());
            XmlBuilder xml = new XmlBuilder().start("ListStackSetAutoDeploymentTargetsResponse", CF_NS)
                    .start("ListStackSetAutoDeploymentTargetsResult").start("Summaries");
            for (StackSetAutoDeploymentTarget target : targets.items()) {
                xml.start("member").elem("OrganizationalUnitId", target.getOrganizationalUnitId()).start("Regions");
                for (String region : target.getRegions()) xml.elem("member", region);
                xml.end("Regions").end("member");
            }
            xml.end("Summaries").elem("NextToken", targets.nextToken()).end("ListStackSetAutoDeploymentTargetsResult")
                    .raw(AwsQueryResponse.responseMetadata()).end("ListStackSetAutoDeploymentTargetsResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response createStackSet(MultivaluedMap<String, String> params, String region) {
        try {
            StackSet ss = stackSetService.createStackSet(
                    params.getFirst("StackSetName"),
                    cfnService.resolveTemplateBody(params.getFirst("TemplateBody"), params.getFirst("TemplateURL"),
                            region),
                    extractParameters(params),
                    extractList(params, "Capabilities.member."),
                    extractTags(params),
                    params.getFirst("Description"),
                    params.getFirst("PermissionModel"),
                    Boolean.parseBoolean(params.getFirst("AutoDeployment.Enabled")),
                    Boolean.parseBoolean(params.getFirst("AutoDeployment.RetainStacksOnAccountRemoval")),
                    Boolean.parseBoolean(params.getFirst("ManagedExecution.Active")),
                    params.getFirst("AdministrationRoleARN"),
                    params.getFirst("ExecutionRoleName"),
                    IdentifiedRequest.of("CreateStackSet", params, "ClientRequestToken"));
            String xml = new XmlBuilder()
                    .start("CreateStackSetResponse", CF_NS)
                    .start("CreateStackSetResult")
                    .elem("StackSetId", ss.getStackSetId())
                    .end("CreateStackSetResult")
                    .raw(AwsQueryResponse.responseMetadata())
                    .end("CreateStackSetResponse")
                    .build();
            return Response.ok(xml).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response describeStackSet(MultivaluedMap<String, String> params, String region) {
        try {
            StackSet ss = stackSetService.describeStackSet(params.getFirst("StackSetName"));
            XmlBuilder xml = new XmlBuilder()
                    .start("DescribeStackSetResponse", CF_NS)
                    .start("DescribeStackSetResult")
                    .start("StackSet")
                    .elem("StackSetName", ss.getStackSetName())
                    .elem("StackSetId", ss.getStackSetId())
                    .elem("StackSetARN", stackSetService.stackSetArn(ss, region))
                    .elem("Status", ss.getStatus())
                    .elem("Description", ss.getDescription())
                    .elem("TemplateBody", ss.getTemplateBody());
            appendPermissionModel(xml, ss);
            if (ss.getAdministrationRoleArn() != null) {
                xml.elem("AdministrationRoleARN", ss.getAdministrationRoleArn());
            }
            if (ss.getExecutionRoleName() != null) {
                xml.elem("ExecutionRoleName", ss.getExecutionRoleName());
            }
            appendCapabilities(xml, ss.getCapabilities());
            appendParameters(xml, NoEchoParameters.masked(ss.getParameters(), ss.getTemplateBody()));
            appendStackSetTags(xml, ss.getTags());
            if ("SERVICE_MANAGED".equals(ss.getPermissionModel())) {
                List<String> targets = stackSetService.organizationalUnitIds(ss.getStackSetName());
                if (!targets.isEmpty()) {
                    xml.start("OrganizationalUnitIds");
                    targets.forEach(target -> xml.elem("member", target));
                    xml.end("OrganizationalUnitIds");
                }
            }
            xml.end("StackSet").end("DescribeStackSetResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("DescribeStackSetResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response listStackSets(MultivaluedMap<String, String> params) {
        try {
            String status = params.getFirst("Status");
            PaginatedResult<StackSet> stackSets = page(params, "sets/" + Objects.requireNonNullElse(status, ""),
                    stackSetService.listStackSets(status), StackSet::getStackSetId, Comparator.naturalOrder());
            XmlBuilder xml = new XmlBuilder()
                    .start("ListStackSetsResponse", CF_NS)
                    .start("ListStackSetsResult")
                    .start("Summaries");
            for (StackSet ss : stackSets.items()) {
                xml.start("member")
                   .elem("StackSetName", ss.getStackSetName())
                   .elem("StackSetId", ss.getStackSetId())
                   .elem("Status", ss.getStatus())
                   .elem("Description", ss.getDescription());
                appendPermissionModel(xml, ss);
                xml.end("member");
            }
            xml.end("Summaries").elem("NextToken", stackSets.nextToken()).end("ListStackSetsResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("ListStackSetsResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    /** What the description and the summary of a stack set say alike of how it deploys. */
    private static void appendPermissionModel(XmlBuilder xml, StackSet ss) {
        xml.elem("PermissionModel", ss.getPermissionModel());
        if ("SERVICE_MANAGED".equals(ss.getPermissionModel())) {
            xml.start("AutoDeployment")
                    .elem("Enabled", Boolean.toString(ss.isAutoDeploymentEnabled()))
                    .elem("RetainStacksOnAccountRemoval", Boolean.toString(ss.isRetainStacksOnAccountRemoval()))
                    .end("AutoDeployment");
        }
        xml.start("ManagedExecution")
                .elem("Active", Boolean.toString(ss.isManagedExecutionActive()))
                .end("ManagedExecution");
    }

    /**
     * The page of a stack set listing a request asks for, of 100 at most.
     *
     * @param listing what is listed, whose tokens those of another listing aren't
     * @param order   the order of the cursors, the list's own
     */
    private static <T> PaginatedResult<T> page(MultivaluedMap<String, String> params, String listing, List<T> all,
                                               Function<T, String> cursorOf, Comparator<String> order) {
        int limit = MAX_STACK_SET_RESULTS;
        String maxResults = params.getFirst("MaxResults");
        if (maxResults != null) {
            try {
                limit = Integer.parseInt(maxResults.trim());
            } catch (NumberFormatException e) {
                throw new AwsException("ValidationError", "MaxResults must be a number.", 400);
            }
            String violation = SmithyValidationErrors.outOfRange("maxResults", limit, 1, MAX_STACK_SET_RESULTS);
            if (violation != null) {
                throw SmithyValidationErrors.validationError(violation);
            }
        }
        return Pagination.paginate(all, cursorOf, limit, params.getFirst("NextToken"), listing,
                token -> new AwsException("ValidationError", "Invalid NextToken.", 400), order);
    }

    /** A tag that an update of a stack set leaves out goes, which needs the right to take tags away beside its own. */
    private void requireUntag(StackSet stackSet, Set<String> keys, String region) {
        enforcement.operationRefusal("cloudformation:UntagResource", stackSetService.stackSetArn(stackSet, region),
                Map.of("aws:TagKeys", List.copyOf(keys))).ifPresent(refusal -> {
                    throw new AwsException("AccessDenied", refusal, 403);
                });
    }

    private Response updateStackSet(MultivaluedMap<String, String> params, String region) {
        try {
            String stackSetName = params.getFirst("StackSetName");
            StackSet current = stackSetService.describeStackSet(stackSetName);
            Map<String, String> previousParameters =
                    cfnService.parametersWithDefaults(current.getTemplateBody(), current.getParameters());
            StackSetOperation op = stackSetService.updateStackSet(
                    stackSetName,
                    cfnService.resolveTemplateBody(params.getFirst("TemplateBody"), params.getFirst("TemplateURL"),
                            region),
                    extractParameters(params, previousParameters),
                    extractList(params, "Capabilities.member."),
                    extractTags(params),
                    params.getFirst("Description"),
                    IdentifiedRequest.of("UpdateStackSet", params, "OperationId"),
                    params.containsKey("AutoDeployment.Enabled")
                            ? Boolean.parseBoolean(params.getFirst("AutoDeployment.Enabled")) : null,
                    params.containsKey("AutoDeployment.RetainStacksOnAccountRemoval")
                            ? Boolean.parseBoolean(params.getFirst("AutoDeployment.RetainStacksOnAccountRemoval")) : null,
                    params.containsKey("ManagedExecution.Active")
                            ? Boolean.parseBoolean(params.getFirst("ManagedExecution.Active")) : null,
                    params.getFirst("AdministrationRoleARN"),
                    params.getFirst("ExecutionRoleName"),
                    operationPreferences(params), keys -> requireUntag(current, keys, region),
                    instanceTargets(params));
            return operationResponse("UpdateStackSet", op.getOperationId());
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response deleteStackSet(MultivaluedMap<String, String> params) {
        try {
            stackSetService.deleteStackSet(params.getFirst("StackSetName"));
            return Response.ok(AwsQueryResponse.envelopeEmptyResult("DeleteStackSet", CF_NS)).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    /** The instances a request names, each list read as IAM reads the Regions of a request, past a gap too. */
    private static StackSetService.InstanceTargets instanceTargets(MultivaluedMap<String, String> params) {
        if (params.containsKey("DeploymentTargets.AccountsUrl")) {
            throw new AwsException("ValidationError",
                    "DeploymentTargets.AccountsUrl is not supported. Give the accounts as Accounts.", 400);
        }
        return new StackSetService.InstanceTargets(AwsQueryLists.sentValues(params, "Accounts", null),
                AwsQueryLists.sentValues(params, "DeploymentTargets.OrganizationalUnitIds", null),
                AwsQueryLists.sentValues(params, "Regions", null),
                AwsQueryLists.sentValues(params, "DeploymentTargets.Accounts", null),
                params.getFirst("DeploymentTargets.AccountFilterType"));
    }

    private Response createStackInstances(MultivaluedMap<String, String> params) {
        try {
            StackSetOperation op = stackSetService.createStackInstances(
                    params.getFirst("StackSetName"), instanceTargets(params),
                    IdentifiedRequest.of("CreateStackInstances", params, "OperationId"),
                    operationPreferences(params), ParameterOverrides.of(params), true);
            return operationResponse("CreateStackInstances", op.getOperationId());
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response updateStackInstances(MultivaluedMap<String, String> params) {
        try {
            StackSetOperation op = stackSetService.updateStackInstances(
                    params.getFirst("StackSetName"), instanceTargets(params),
                    IdentifiedRequest.of("UpdateStackInstances", params, "OperationId"),
                    operationPreferences(params), ParameterOverrides.of(params));
            return operationResponse("UpdateStackInstances", op.getOperationId());
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response listStackInstances(MultivaluedMap<String, String> params) {
        try {
            String stackSetName = params.getFirst("StackSetName");
            Predicate<StackInstance> filter = onlyFilter(params, "StackInstanceFilter", Map.of(
                    "DETAILED_STATUS", StackInstance::getDetailedStatus,
                    "LAST_OPERATION_ID", StackInstance::getLastOperationId,
                    "DRIFT_STATUS", instance -> NOT_CHECKED));
            PaginatedResult<StackInstance> list = page(params, "instances/" + stackSetName,
                    stackSetService.listStackInstances(stackSetName, params.getFirst("StackInstanceAccount"),
                            params.getFirst("StackInstanceRegion")).stream().filter(filter).toList(),
                    StackSetService::instanceCursor, Comparator.naturalOrder());
            XmlBuilder xml = new XmlBuilder()
                    .start("ListStackInstancesResponse", CF_NS)
                    .start("ListStackInstancesResult")
                    .start("Summaries");
            for (StackInstance inst : list.items()) {
                xml.start("member")
                   .elem("StackSetId", inst.getStackSetId())
                   .elem("Account", inst.getAccount())
                   .elem("Region", inst.getRegion())
                   .elem("OrganizationalUnitId", inst.getOrganizationalUnitId())
                   .elem("StackId", inst.getStackId())
                   .elem("Status", inst.getStatus())
                   .start("StackInstanceStatus")
                     .elem("DetailedStatus", inst.getDetailedStatus())
                   .end("StackInstanceStatus")
                   .elem("StatusReason", inst.getStatusReason())
                   .elem("DriftStatus", NOT_CHECKED)
                   .elem("LastOperationId", inst.getLastOperationId())
                   .end("member");
            }
            xml.end("Summaries").elem("NextToken", list.nextToken()).end("ListStackInstancesResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("ListStackInstancesResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response describeStackInstance(MultivaluedMap<String, String> params) {
        try {
            StackInstance inst = stackSetService.describeStackInstance(
                    params.getFirst("StackSetName"),
                    params.getFirst("StackInstanceAccount"),
                    params.getFirst("StackInstanceRegion"));
            XmlBuilder xml = new XmlBuilder()
                    .start("DescribeStackInstanceResponse", CF_NS)
                    .start("DescribeStackInstanceResult")
                    .start("StackInstance")
                      .elem("StackSetId", inst.getStackSetId())
                      .elem("Account", inst.getAccount())
                      .elem("Region", inst.getRegion())
                      .elem("OrganizationalUnitId", inst.getOrganizationalUnitId())
                      .elem("StackId", inst.getStackId())
                      .elem("Status", inst.getStatus())
                      .start("StackInstanceStatus")
                        .elem("DetailedStatus", inst.getDetailedStatus())
                      .end("StackInstanceStatus")
                      .elem("StatusReason", inst.getStatusReason())
                      .elem("DriftStatus", NOT_CHECKED)
                      .elem("LastOperationId", inst.getLastOperationId())
                      .start("ParameterOverrides");
            String template = stackSetService.describeStackSet(inst.getStackSetName()).getTemplateBody();
            NoEchoParameters.masked(ParameterOverrides.declared(inst.getParameterOverrides(), template), template)
                    .forEach((name, value) -> xml.start("member")
                            .elem("ParameterKey", name)
                            .elem("ParameterValue", value)
                            .elem("UsePreviousValue", "false")
                            .end("member"));
            xml.end("ParameterOverrides")
                    .end("StackInstance")
                    .end("DescribeStackInstanceResult")
                    .raw(AwsQueryResponse.responseMetadata())
                    .end("DescribeStackInstanceResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response deleteStackInstances(MultivaluedMap<String, String> params) {
        try {
            StackSetOperation op = stackSetService.deleteStackInstances(
                    params.getFirst("StackSetName"), instanceTargets(params),
                    Boolean.parseBoolean(params.getFirst("RetainStacks")),
                    operationPreferences(params),
                    IdentifiedRequest.of("DeleteStackInstances", params, "OperationId"));
            return operationResponse("DeleteStackInstances", op.getOperationId());
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response listStackSetOperations(MultivaluedMap<String, String> params) {
        try {
            String stackSetName = params.getFirst("StackSetName");
            PaginatedResult<StackSetOperation> ops = page(params, "operations/" + stackSetName,
                    stackSetService.listStackSetOperations(stackSetName), StackSetService::operationCursor,
                    Comparator.reverseOrder());
            XmlBuilder xml = new XmlBuilder()
                    .start("ListStackSetOperationsResponse", CF_NS)
                    .start("ListStackSetOperationsResult")
                    .start("Summaries");
            for (StackSetOperation op : ops.items()) {
                xml.start("member")
                   .elem("OperationId", op.getOperationId())
                   .elem("Action", op.getAction())
                   .elem("Status", stackSetService.statusOf(op))
                   .elem("CreationTimestamp", ISO.format(op.getCreationTimestamp()));
                if (op.getEndTimestamp() != null) {
                    xml.elem("EndTimestamp", ISO.format(op.getEndTimestamp()));
                }
                appendOperationPreferences(xml, op.getOperationPreferences());
                appendStatusDetails(xml, op);
                xml.end("member");
            }
            xml.end("Summaries").elem("NextToken", ops.nextToken()).end("ListStackSetOperationsResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("ListStackSetOperationsResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response stopStackSetOperation(MultivaluedMap<String, String> params) {
        try {
            stackSetService.stopStackSetOperation(params.getFirst("StackSetName"), params.getFirst("OperationId"));
            return Response.ok(new XmlBuilder().start("StopStackSetOperationResponse", CF_NS)
                    .start("StopStackSetOperationResult").end("StopStackSetOperationResult")
                    .raw(AwsQueryResponse.responseMetadata())
                    .end("StopStackSetOperationResponse").build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    private Response describeStackSetOperation(MultivaluedMap<String, String> params) {
        try {
            StackSetOperation op = stackSetService.describeStackSetOperation(
                    params.getFirst("StackSetName"), params.getFirst("OperationId"));
            XmlBuilder xml = new XmlBuilder()
                    .start("DescribeStackSetOperationResponse", CF_NS)
                    .start("DescribeStackSetOperationResult")
                    .start("StackSetOperation")
                      .elem("OperationId", op.getOperationId())
                      .elem("StackSetId", op.getStackSetId())
                      .elem("Action", op.getAction())
                      .elem("Status", stackSetService.statusOf(op))
                      .elem("CreationTimestamp", ISO.format(op.getCreationTimestamp()));
            if (op.getEndTimestamp() != null) {
                xml.elem("EndTimestamp", ISO.format(op.getEndTimestamp()));
            }
            if (op.getRetainStacks() != null) {
                xml.elem("RetainStacks", op.getRetainStacks().toString());
            }
            appendOperationPreferences(xml, op.getOperationPreferences());
            appendStatusDetails(xml, op);
            xml.end("StackSetOperation").end("DescribeStackSetOperationResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("DescribeStackSetOperationResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    /** The accounts and Regions an operation is for, with how it went in each. */
    private Response listStackSetOperationResults(MultivaluedMap<String, String> params) {
        try {
            String stackSetName = params.getFirst("StackSetName");
            Predicate<StackSetOperationResult> filter = onlyFilter(params, "OperationResultFilter",
                    Map.of("OPERATION_RESULT_STATUS", StackSetOperationResult::status));
            StackSetOperation op = stackSetService.describeStackSetOperation(stackSetName,
                    params.getFirst("OperationId"));
            PaginatedResult<StackSetOperationResult> results = page(params,
                    "results/" + stackSetName + "/" + op.getOperationId(),
                    Objects.requireNonNullElse(op.getResults(), List.<StackSetOperationResult>of()).stream()
                            .filter(filter).toList(),
                    result -> result.account() + ":" + result.region(), Comparator.naturalOrder());
            XmlBuilder xml = new XmlBuilder()
                    .start("ListStackSetOperationResultsResponse", CF_NS)
                    .start("ListStackSetOperationResultsResult")
                    .start("Summaries");
            for (StackSetOperationResult result : results.items()) {
                xml.start("member")
                   .elem("Account", result.account())
                   .elem("Region", result.region())
                   .elem("Status", result.status())
                   .elem("StatusReason", result.statusReason())
                   .elem("OrganizationalUnitId", result.organizationalUnitId())
                   .end("member");
            }
            xml.end("Summaries").elem("NextToken", results.nextToken()).end("ListStackSetOperationResultsResult")
               .raw(AwsQueryResponse.responseMetadata())
               .end("ListStackSetOperationResultsResponse");
            return Response.ok(xml.build()).type("text/xml").build();
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        }
    }

    /**
     * What the {@code Filters} of a listing let through, of which it takes one at most.
     *
     * @param shape the filter's shape in the service that StackSets is behind the API, which its refusal names
     * @param named what a filter of each name compares with its value
     */
    private static <T> Predicate<T> onlyFilter(MultivaluedMap<String, String> params, String shape,
                                               Map<String, Function<T, String>> named) {
        List<String> names = new ArrayList<>();
        for (int i = 1; params.containsKey("Filters.member." + i + ".Name")
                || params.containsKey("Filters.member." + i + ".Values"); i++) {
            names.add(params.getFirst("Filters.member." + i + ".Name"));
        }
        if (names.isEmpty()) {
            return any -> true;
        }
        if (names.size() > 1) {
            throw SmithyValidationErrors.validationError("Value '" + IntStream.range(0, names.size())
                    .mapToObj(i -> "com.amazonaws.maestro.service.v20160713." + shape + "@"
                            + Integer.toHexString(Objects.hash(names.get(i), i)))
                    .collect(Collectors.joining(", ", "[", "]"))
                    + "' at 'filters' failed to satisfy constraint: Member must have length less than or equal to 1");
        }
        String name = names.getFirst();
        if (name != null && !named.containsKey(name)) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notInEnum(name,
                    "filters.1.member.name", named.keySet().stream().sorted().toList()));
        }
        String value = params.getFirst("Filters.member.1.Values");
        return name == null || value == null ? any -> true : item -> value.equals(named.get(name).apply(item));
    }

    /** How many of an operation's stack instances failed, for one stored with its results. */
    private static void appendStatusDetails(XmlBuilder xml, StackSetOperation operation) {
        if (operation.getResults() != null) {
            xml.start("StatusDetails").elem("FailedStackInstancesCount", operation.getResults().stream()
                    .filter(result -> "FAILED".equals(result.status())).count()).end("StatusDetails");
        }
    }

    /** The {@code OperationPreferences} a stack set request carries, or null when it sets none of its members. */
    private StackSetOperationPreferences operationPreferences(MultivaluedMap<String, String> params) {
        StackSetOperationPreferences preferences = new StackSetOperationPreferences();
        preferences.setRegionConcurrencyType(params.getFirst("OperationPreferences.RegionConcurrencyType"));
        preferences.setRegionOrder(extractList(params, "OperationPreferences.RegionOrder.member."));
        preferences.setFailureToleranceCount(preferenceInteger(params, "FailureToleranceCount"));
        preferences.setFailureTolerancePercentage(preferenceInteger(params, "FailureTolerancePercentage"));
        preferences.setMaxConcurrentCount(preferenceInteger(params, "MaxConcurrentCount"));
        preferences.setMaxConcurrentPercentage(preferenceInteger(params, "MaxConcurrentPercentage"));
        preferences.setConcurrencyMode(params.getFirst("OperationPreferences.ConcurrencyMode"));
        return preferences.setsNothing() ? null : preferences;
    }

    private static Integer preferenceInteger(MultivaluedMap<String, String> params, String member) {
        String value = params.getFirst("OperationPreferences." + member);
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", "OperationPreferences." + member + " must be an integer.", 400);
        }
    }

    private static void appendOperationPreferences(XmlBuilder xml, StackSetOperationPreferences preferences) {
        if (preferences == null) {
            return;
        }
        xml.start("OperationPreferences");
        if (preferences.getRegionConcurrencyType() != null) {
            xml.elem("RegionConcurrencyType", preferences.getRegionConcurrencyType());
        }
        if (!preferences.getRegionOrder().isEmpty()) {
            xml.start("RegionOrder");
            for (String region : preferences.getRegionOrder()) {
                xml.elem("member", region);
            }
            xml.end("RegionOrder");
        }
        appendPreferenceInteger(xml, "FailureToleranceCount", preferences.getFailureToleranceCount());
        appendPreferenceInteger(xml, "FailureTolerancePercentage", preferences.getFailureTolerancePercentage());
        appendPreferenceInteger(xml, "MaxConcurrentCount", preferences.getMaxConcurrentCount());
        appendPreferenceInteger(xml, "MaxConcurrentPercentage", preferences.getMaxConcurrentPercentage());
        if (preferences.getConcurrencyMode() != null) {
            xml.elem("ConcurrencyMode", preferences.getConcurrencyMode());
        }
        xml.end("OperationPreferences");
    }

    private static void appendPreferenceInteger(XmlBuilder xml, String name, Integer value) {
        if (value != null) {
            xml.elem(name, value.longValue());
        }
    }

    private Response operationResponse(String action, String operationId) {
        String xml = new XmlBuilder()
                .start(action + "Response", CF_NS)
                .start(action + "Result")
                .elem("OperationId", operationId)
                .end(action + "Result")
                .raw(AwsQueryResponse.responseMetadata())
                .end(action + "Response")
                .build();
        return Response.ok(xml).type("text/xml").build();
    }

    private void appendCapabilities(XmlBuilder xml, List<String> capabilities) {
        if (capabilities == null || capabilities.isEmpty()) {
            return;
        }
        xml.start("Capabilities");
        for (String c : capabilities) {
            xml.elem("member", c);
        }
        xml.end("Capabilities");
    }

    private void appendParameters(XmlBuilder xml, Map<String, String> parameters) {
        if (parameters == null || parameters.isEmpty()) {
            return;
        }
        xml.start("Parameters");
        for (Map.Entry<String, String> e : parameters.entrySet()) {
            xml.start("member")
               .elem("ParameterKey", e.getKey())
               .elem("ParameterValue", e.getValue())
               .end("member");
        }
        xml.end("Parameters");
    }

    private void appendStackSetTags(XmlBuilder xml, Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) {
            return;
        }
        xml.start("Tags");
        tags.forEach((key, value) -> xml.start("member")
                .elem("Key", key)
                .elem("Value", value)
                .end("member"));
        xml.end("Tags");
    }

    private Response xmlError(String code, String message, int status) {
        String xml = new XmlBuilder()
                .start("ErrorResponse", CF_NS)
                .start("Error")
                .elem("Type", "Sender")
                .elem("Code", code)
                .elem("Message", message)
                .end("Error")
                .elem("RequestId", AwsRequestIds.current())
                .end("ErrorResponse")
                .build();
        return Response.status(status).entity(xml).type("text/xml").build();
    }
}
