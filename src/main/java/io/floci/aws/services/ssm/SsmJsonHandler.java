package io.floci.aws.services.ssm;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JsonBooleanCoercion;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestShapeCheck;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.iam.CallerIdentityArn;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.ssm.model.AssociationExecution;
import io.floci.aws.services.ssm.model.AssociationExecutionTarget;
import io.floci.aws.services.ssm.model.Command;
import io.floci.aws.services.ssm.model.CommandInvocation;
import io.floci.aws.services.ssm.model.InstanceInformation;
import io.floci.aws.services.ssm.model.Parameter;
import io.floci.aws.services.ssm.model.ParameterHistory;
import io.floci.aws.services.ssm.model.ParameterResourcePolicy;
import io.floci.aws.services.ssm.model.ParameterStringFilter;
import io.floci.aws.services.ssm.model.PatchBaselineIdentity;
import io.floci.aws.services.ssm.model.ServiceSetting;
import io.floci.aws.services.ssm.model.SsmAssociation;
import io.floci.aws.services.ssm.model.SsmDocument;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static io.floci.aws.services.ssm.SsmJsonDeserialization.serializationException;

@ApplicationScoped
public class SsmJsonHandler {

    /**
     * Systems Manager's request bodies, from the vendored {@code aws/ssm-request-shapes.json}, generated from
     * botocore's Systems Manager model by {@code tools/aws/regen_ssm_shapes.py}. Systems Manager's own wording for a
     * boolean has not been measured, so a body is answered with {@link RequestShapeCheck#UNMEASURED_WORDING}: only a
     * boolean member's scalar is checked, and a structure, list or map of the wrong kind is refused too.
     */
    private static final RequestShapeCheck.Operations SHAPES = new RequestShapeCheck.Operations(
            "aws/ssm-request-shapes.json", "Systems Manager request shapes",
            RequestShapeCheck.UNMEASURED_WORDING);

    private final SsmService ssmService;
    private final SsmCommandService commandService;
    private final SsmInventoryService inventoryService;
    private final SsmStateManagerService stateManagerService;
    private final SsmSessionJsonHandler sessionHandler;
    private final ObjectMapper objectMapper;
    private final IamEnforcementFilter iamEnforcementFilter;
    private final IamService iamService;
    private final RegionResolver regionResolver;
    private final RequestContext requestContext;
    private final SsmSecureStringReads secureStrings;
    private final RoleResourceAccessAuthorizer roleAccess;

    private final SsmPatchBaselineService patchBaselines;
    private final SsmResourceDataSyncService resourceDataSyncs;
    private final SsmAgentAssociationService agentAssociations;
    private final SsmManagedNodeDiscovery managedNodeDiscovery;
    private final SsmEc2RegistrationService ec2Registrations;
    private final SsmSessionService sessions;

    public SsmJsonHandler(SsmService ssmService, SsmCommandService commandService,
                          SsmInventoryService inventoryService, ObjectMapper objectMapper,
                          IamEnforcementFilter iamEnforcementFilter, SsmPatchBaselineService patchBaselines,
                          SsmResourceDataSyncService resourceDataSyncs,
                          SsmAgentAssociationService agentAssociations, SsmManagedNodeDiscovery managedNodeDiscovery,
                          SsmEc2RegistrationService ec2Registrations) {
        this(ssmService, commandService, inventoryService, objectMapper, iamEnforcementFilter, patchBaselines,
                resourceDataSyncs, agentAssociations, managedNodeDiscovery, ec2Registrations, null);
    }

    public SsmJsonHandler(SsmService ssmService, SsmCommandService commandService,
                          SsmInventoryService inventoryService, ObjectMapper objectMapper,
                          IamEnforcementFilter iamEnforcementFilter, SsmManagedNodeDiscovery managedNodeDiscovery,
                          SsmEc2RegistrationService ec2Registrations) {
        this(ssmService, commandService, inventoryService, objectMapper, iamEnforcementFilter, null,
                null, null, managedNodeDiscovery, ec2Registrations, null);
    }

    public SsmJsonHandler(SsmService ssmService, SsmCommandService commandService,
                          SsmInventoryService inventoryService, ObjectMapper objectMapper,
                          IamEnforcementFilter iamEnforcementFilter, SsmPatchBaselineService patchBaselines,
                          SsmResourceDataSyncService resourceDataSyncs,
                          SsmAgentAssociationService agentAssociations, SsmManagedNodeDiscovery managedNodeDiscovery,
                          SsmEc2RegistrationService ec2Registrations, SsmSessionService sessions) {
        this(ssmService, commandService, inventoryService, objectMapper, iamEnforcementFilter, patchBaselines,
                resourceDataSyncs, agentAssociations, managedNodeDiscovery, ec2Registrations, sessions, null);
    }

    public SsmJsonHandler(SsmService ssmService, SsmCommandService commandService,
                          SsmInventoryService inventoryService, ObjectMapper objectMapper,
                          IamEnforcementFilter iamEnforcementFilter, SsmPatchBaselineService patchBaselines,
                          SsmResourceDataSyncService resourceDataSyncs,
                          SsmAgentAssociationService agentAssociations, SsmManagedNodeDiscovery managedNodeDiscovery,
                          SsmEc2RegistrationService ec2Registrations, SsmSessionService sessions,
                          SsmSessionJsonHandler sessionHandler) {
        this(ssmService, commandService, inventoryService, objectMapper, iamEnforcementFilter, patchBaselines,
                resourceDataSyncs, agentAssociations, managedNodeDiscovery, ec2Registrations, sessions,
                sessionHandler, null, null, null);
    }

    public SsmJsonHandler(SsmService ssmService, SsmCommandService commandService, ObjectMapper objectMapper,
                          IamEnforcementFilter iamEnforcementFilter, SsmSessionJsonHandler sessionHandler,
                          IamService iamService, RegionResolver regionResolver, RequestContext requestContext) {
        this(ssmService, commandService, null, objectMapper, iamEnforcementFilter, null, null, null, null, null,
                null, sessionHandler, iamService, regionResolver, requestContext);
    }

    public SsmJsonHandler(SsmService ssmService, SsmCommandService commandService, ObjectMapper objectMapper,
                          IamEnforcementFilter iamEnforcementFilter, SsmSessionJsonHandler sessionHandler,
                          IamService iamService, RegionResolver regionResolver, RequestContext requestContext,
                          SsmSecureStringReads secureStrings) {
        this(ssmService, commandService, objectMapper, iamEnforcementFilter, sessionHandler, iamService,
                regionResolver, requestContext, secureStrings, null);
    }

    public SsmJsonHandler(SsmService ssmService, SsmCommandService commandService, ObjectMapper objectMapper,
                          IamEnforcementFilter iamEnforcementFilter, SsmSessionJsonHandler sessionHandler,
                          IamService iamService, RegionResolver regionResolver, RequestContext requestContext,
                          SsmSecureStringReads secureStrings, RoleResourceAccessAuthorizer roleAccess) {
        this(ssmService, commandService, null, objectMapper, iamEnforcementFilter, null, null, null, null, null,
                null, sessionHandler, iamService, regionResolver, requestContext, secureStrings, roleAccess, null);
    }

    public SsmJsonHandler(SsmService ssmService, SsmCommandService commandService,
                          SsmInventoryService inventoryService, ObjectMapper objectMapper,
                          IamEnforcementFilter iamEnforcementFilter, SsmPatchBaselineService patchBaselines,
                          SsmResourceDataSyncService resourceDataSyncs,
                          SsmAgentAssociationService agentAssociations, SsmManagedNodeDiscovery managedNodeDiscovery,
                          SsmEc2RegistrationService ec2Registrations, SsmSessionService sessions,
                          SsmSessionJsonHandler sessionHandler,
                          IamService iamService, RegionResolver regionResolver, RequestContext requestContext) {
        this(ssmService, commandService, inventoryService, objectMapper, iamEnforcementFilter, patchBaselines,
                resourceDataSyncs, agentAssociations, managedNodeDiscovery, ec2Registrations, sessions,
                sessionHandler, iamService, regionResolver, requestContext, null, null, null);
    }

    @Inject
    public SsmJsonHandler(SsmService ssmService, SsmCommandService commandService,
                          SsmInventoryService inventoryService, ObjectMapper objectMapper,
                          IamEnforcementFilter iamEnforcementFilter, SsmPatchBaselineService patchBaselines,
                          SsmResourceDataSyncService resourceDataSyncs,
                          SsmAgentAssociationService agentAssociations, SsmManagedNodeDiscovery managedNodeDiscovery,
                          SsmEc2RegistrationService ec2Registrations, SsmSessionService sessions,
                          SsmSessionJsonHandler sessionHandler,
                          IamService iamService, RegionResolver regionResolver, RequestContext requestContext,
                          SsmSecureStringReads secureStrings, RoleResourceAccessAuthorizer roleAccess,
                          SsmStateManagerService stateManagerService) {
        this.ssmService = ssmService;
        this.commandService = commandService;
        this.inventoryService = inventoryService;
        this.stateManagerService = stateManagerService;
        this.sessionHandler = sessionHandler;
        this.objectMapper = objectMapper;
        this.iamEnforcementFilter = Objects.requireNonNull(iamEnforcementFilter);
        this.patchBaselines = patchBaselines;
        this.resourceDataSyncs = resourceDataSyncs;
        this.agentAssociations = agentAssociations;
        this.managedNodeDiscovery = managedNodeDiscovery;
        this.ec2Registrations = ec2Registrations;
        this.sessions = sessions;
        this.iamService = iamService;
        this.regionResolver = regionResolver;
        this.requestContext = requestContext;
        this.secureStrings = secureStrings;
        this.roleAccess = roleAccess;
    }

    public Response handle(String action, JsonNode request, String region, String authorization) {
        return handle(action, request, region, authorization, null);
    }

    /**
     * Serves {@code action}'s request for the caller signing it, whose {@code Authorization} header is
     * {@code authorization}; null where the request is made for no caller, who is checked for nothing.
     */
    public Response handle(String action, JsonNode request, String region, String authorization, URI baseUri) {
        return handle(action, request, region, SsmCaller.signer(authorization), baseUri);
    }

    /**
     * Serves {@code action}'s request for the role {@code roleArn}, which an integration calls Parameter Store as: the
     * requests a read has Parameter Store make for its caller, AWS KMS's to decrypt a SecureString value and Secrets
     * Manager's to read a secret a reference names, are checked for the role.
     */
    public Response handleAsRole(String action, JsonNode request, String region, String roleArn) {
        return handle(action, request, region, SsmCaller.role(roleArn), null);
    }

    private Response handle(String action, JsonNode request, String region, SsmCaller caller, URI baseUri) {
        Supplier<Response> served = switch (action) {
            case "RegisterManagedInstance" -> () -> Response.ok(ec2Registrations.register(request, region)).build();
            // Parameter Store
            case "PutParameter" -> () -> handlePutParameter(request, region);
            case "GetParameter" -> () -> handleGetParameter(request, region, caller);
            case "GetParameters" -> () -> handleGetParameters(request, region, caller);
            case "GetParametersByPath" -> () -> handleGetParametersByPath(request, region, caller);
            case "DeleteParameter" -> () -> handleDeleteParameter(request, region);
            case "DeleteParameters" -> () -> handleDeleteParameters(request, region);
            case "GetParameterHistory" -> () -> handleGetParameterHistory(request, region, caller);
            case "DescribeParameters" -> () -> handleDescribeParameters(request, region);
            case "LabelParameterVersion" -> () -> handleLabelParameterVersion(request, region);
            case "UnlabelParameterVersion" -> () -> handleUnlabelParameterVersion(request, region);
            case "AddTagsToResource" -> () -> handleAddTagsToResource(request, region);
            case "ListTagsForResource" -> () -> handleListTagsForResource(request, region);
            case "RemoveTagsFromResource" -> () -> handleRemoveTagsFromResource(request, region);
            case "PutResourcePolicy" -> () -> handlePutResourcePolicy(request, region);
            case "GetResourcePolicies" -> () -> handleGetResourcePolicies(request, region);
            case "DeleteResourcePolicy" -> () -> handleDeleteResourcePolicy(request, region);
            // Run Command (public API)
            case "SendCommand" -> () -> handleSendCommand(request, region);
            case "GetCommandInvocation" -> () -> handleGetCommandInvocation(request, region);
            case "ListCommands" -> () -> handleListCommands(request, region);
            case "ListCommandInvocations" -> () -> handleListCommandInvocations(request, region);
            case "CancelCommand" -> () -> handleCancelCommand(request, region);
            case "DescribeInstanceInformation" -> () -> handleDescribeInstanceInformation(request, region);
            case "StartSession", "ResumeSession", "TerminateSession", "DescribeSessions", "GetConnectionStatus" ->
                    () -> handleSession(action, request, region, baseUri);
            case "PutInventory" -> () -> {
                inventoryService.putInventory(request, region);
                return Response.ok(objectMapper.createObjectNode()).build();
            };
            case "ListInventoryEntries" ->
                    () -> Response.ok(inventoryService.listInventoryEntries(request, region)).build();
            case "CreateResourceDataSync" -> () -> {
                resourceDataSyncs.create(request, region);
                return Response.ok(Map.of()).build();
            };
            case "UpdateResourceDataSync" -> () -> {
                resourceDataSyncs.update(request, region);
                return Response.ok(Map.of()).build();
            };
            case "ListResourceDataSync" -> () -> Response.ok(resourceDataSyncs.list(request, region)).build();
            case "DeleteResourceDataSync" -> () -> {
                resourceDataSyncs.delete(request, region);
                return Response.ok(Map.of()).build();
            };
            // Service settings (LZA ssm-block-public-document-sharing)
            case "GetServiceSetting" -> () -> handleGetServiceSetting(request, region);
            case "UpdateServiceSetting" -> () -> handleUpdateServiceSetting(request, region);
            case "ResetServiceSetting" -> () -> handleResetServiceSetting(request, region);
            // Patch Manager configuration
            case "CreatePatchBaseline" -> () -> Response.ok(patchBaselines.create(request, region)).build();
            case "GetPatchBaseline" -> () -> Response.ok(patchBaselines.get(request, region)).build();
            case "UpdatePatchBaseline" -> () -> Response.ok(patchBaselines.update(request, region)).build();
            case "DeletePatchBaseline" -> () -> Response.ok(patchBaselines.delete(request, region)).build();
            case "DescribePatchBaselines" -> () -> patchBaselines == null
                    ? handleDescribePatchBaselines(request, region)
                    : Response.ok(patchBaselines.describe(request, region)).build();
            case "GetDefaultPatchBaseline" -> () -> patchBaselines == null
                    ? handleGetDefaultPatchBaseline(request, region)
                    : Response.ok(patchBaselines.getDefault(request, region)).build();
            case "RegisterDefaultPatchBaseline" ->
                    () -> Response.ok(patchBaselines.registerDefault(request, region)).build();
            case "RegisterPatchBaselineForPatchGroup" ->
                    () -> Response.ok(patchBaselines.registerGroup(request, region)).build();
            case "DeregisterPatchBaselineForPatchGroup" ->
                    () -> Response.ok(patchBaselines.deregisterGroup(request, region)).build();
            case "GetPatchBaselineForPatchGroup" ->
                    () -> Response.ok(patchBaselines.getForGroup(request, region)).build();
            case "DescribePatchGroups" -> () -> Response.ok(patchBaselines.describeGroups(request, region)).build();
            // Documents
            case "GetDocument" -> () -> handleGetDocument(request, region);
            case "DescribeDocument" -> () -> handleDescribeDocument(request, region);
            case "DeleteDocument" -> () -> handleDeleteDocument(request, region);
            case "CreateDocument" -> () -> handleCreateDocument(request, region);
            case "UpdateDocument" -> () -> handleUpdateDocument(request, region);
            case "UpdateDocumentDefaultVersion" -> () -> handleUpdateDocumentDefaultVersion(request, region);
            // Document share permissions
            case "ModifyDocumentPermission" -> () -> handleModifyDocumentPermission(request, region);
            case "DescribeDocumentPermission" -> () -> handleDescribeDocumentPermission(request, region);
            case "ListDocuments" -> () -> handleListDocuments(request, region);
            // Associations
            case "ListInstanceAssociations" -> () -> Response.ok(agentAssociations.list(request, region)).build();
            case "UpdateInstanceAssociationStatus" -> () -> {
                agentAssociations.updateStatus(request, region);
                return Response.ok(objectMapper.createObjectNode()).build();
            };
            case "CreateAssociation" -> () -> handleCreateAssociation(request, region);
            case "UpdateAssociation" -> () -> handleUpdateAssociation(request, region);
            case "DescribeAssociation" -> () -> handleDescribeAssociation(request, region);
            case "DeleteAssociation" -> () -> handleDeleteAssociation(request, region);
            case "ListAssociations" -> () -> handleListAssociations(request, region);
            case "StartAssociationsOnce" -> () -> handleStartAssociationsOnce(request, region);
            case "DescribeAssociationExecutions" -> () -> handleDescribeAssociationExecutions(request, region);
            case "DescribeAssociationExecutionTargets" -> () -> handleDescribeAssociationExecutionTargets(request, region);
            case "DescribeInstanceAssociationsStatus" -> () -> handleDescribeInstanceAssociationsStatus(request, region);
            // Compliance
            case "ListComplianceItems" -> () -> handleListComplianceItems(request, region);
            case "ListResourceComplianceSummaries" -> () -> handleListResourceComplianceSummaries(request, region);
            // Read-only list operations (resources not modeled: empty results)
            case "DescribeMaintenanceWindows" -> () -> handleDescribeMaintenanceWindows(request, region);
            // Agent registration (internal, not in public SDK)
            case "UpdateInstanceInformation" -> () -> handleUpdateInstanceInformation(request, region);
            default -> null;
        };
        if (served == null) {
            return Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation", "Operation " + action + " is not supported."))
                    .build();
        }
        // A number for a boolean, which IAM gives no condition key, is refused before anything reads it.
        SHAPES.checkKnown(action, request);
        return served.get();
    }

    private Response handleSession(String action, JsonNode request, String region, URI baseUri) {
        if (sessionHandler != null) {
            return sessionHandler.handle(action, request, region, baseUri);
        }
        return Response.ok(switch (action) {
            case "StartSession" -> sessions.start(request, region);
            case "ResumeSession" -> sessions.resume(request, region);
            case "TerminateSession" -> sessions.terminate(request, region);
            case "DescribeSessions" -> sessions.describe(request, region);
            default -> sessions.connectionStatus(request, region);
        }).build();
    }

    @RegisterForReflection
    record PutParameterResponse(@JsonProperty("Version") long version) {
    }

    private Response handlePutParameter(JsonNode request, String region) {
        requireNameAndValue(request);
        String name = JsonNodes.asText(request.path("Name"));
        String value = JsonNodes.asText(request.path("Value"));
        // Null when the request has no Type, so an overwrite keeps the stored one.
        String type = optionalText(request, "Type");
        String description = request.hasNonNull("Description") ? JsonNodes.asText(request.path("Description")) : null;
        boolean overwrite = JsonBooleanCoercion.checked(request.path("Overwrite"));

        Map<String, String> tags = null;
        if (request.has("Tags") && request.path("Tags").isArray()) {
            tags = new LinkedHashMap<>();
            for (JsonNode t : request.path("Tags")) {
                tags.put(JsonNodes.asText(t.path("Key")), JsonNodes.asText(t.path("Value")));
            }
        }

        // Null when the request has no Policies, so an overwrite keeps the existing ones.
        List<JsonNode> policies = SsmService.parsePolicies(optionalText(request, "Policies"));

        // The version reports its writer as LastModifiedUser: the caller GetCallerIdentity would name.
        String accountId = regionResolver == null ? ssmService.accountId() : regionResolver.getAccountId();
        RegionResolver callerRegions = regionResolver == null ? new RegionResolver(region, accountId) : regionResolver;
        String lastModifiedUser = iamService == null || requestContext == null
                ? callerRegions.buildGlobalArn("iam", accountId, IamResourceType.ROOT.prefix())
                : CallerIdentityArn.of(iamService, callerRegions, requestContext.getAccessKeyId(), accountId);
        long version = ssmService.putParameter(name, value, type, description, overwrite, tags,
                optionalText(request, "KeyId"), optionalText(request, "AllowedPattern"),
                optionalText(request, "Tier"), policies, optionalString(request, "DataType"), lastModifiedUser, region);

        return Response.ok(new PutParameterResponse(version)).build();
    }

    /** Refuses a write without a name, or without a value. The value is sensitive, so AWS names its member alone. */
    private static void requireNameAndValue(JsonNode request) {
        List<String> violations = new ArrayList<>();
        if (!request.hasNonNull("Name")) {
            violations.add(SmithyValidationErrors.notNull("name"));
        }
        if (!request.hasNonNull("Value")) {
            violations.add(SmithyValidationErrors.notNullWithoutValue("value"));
        } else if (JsonNodes.asText(request.path("Value")).isEmpty()) {
            violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.lengthTooShort("value", "", 1));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    private Response handleGetParameter(JsonNode request, String region, SsmCaller caller) {
        String name = normalizeParameterName(JsonNodes.asText(request.path("Name")), region);
        boolean withDecryption = JsonBooleanCoercion.checked(request.path("WithDecryption"));
        authorizeSecretReads("ssm:GetParameter", List.of(name), withDecryption, region, caller);
        Parameter param = ssmService.getParameter(name, withDecryption, region);
        authorizeSecretValues("ssm:GetParameter", List.of(param), caller, region);
        String value = answeredValue("GetParameter", request, caller, param, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("Parameter", parameterToNode(param, value));
        return Response.ok(response).build();
    }

    private String normalizeParameterName(String name, String region) {
        String normalized = SsmService.withoutSurroundingSpaces(name);
        if (normalized.indexOf(' ') >= 0 && !ssmService.hasStoredParameter(normalized, region)) {
            throw parameterNameSpaceError();
        }
        return normalized;
    }

    private String normalizeParameterPath(String path, String region) {
        String normalized = SsmService.withoutSurroundingSpaces(path);
        if (normalized.indexOf(' ') >= 0 && !ssmService.hasStoredParametersUnderPath(normalized, region)) {
            throw parameterNameSpaceError();
        }
        return normalized;
    }

    private static AwsException parameterNameSpaceError() {
        return new AwsException("ValidationException",
                "Parameter names cannot contain spaces between characters.", 400);
    }

    private Response handleGetParameters(JsonNode request, String region, SsmCaller caller) {
        List<String> names = parameterNames(request).stream()
                .map(name -> normalizeParameterName(name, region)).toList();
        boolean withDecryption = JsonBooleanCoercion.checked(request.path("WithDecryption"));
        authorizeSecretReads("ssm:GetParameters", names, withDecryption, region, caller);

        List<Parameter> found = ssmService.getParameters(names, withDecryption, region);
        authorizeSecretValues("ssm:GetParameters", found, caller, region);
        Map<Parameter, String> values = new LinkedHashMap<>();
        for (Parameter p : found) {
            try {
                values.put(p, answeredValue("GetParameters", request, caller, p, region));
            } catch (AwsException e) {
                // The Systems Manager user guide: "A SecureString whose KMS key is disabled or deleted is listed in
                // InvalidParameters instead". Left out, it is listed among the invalid parameters.
                if (!"InvalidKeyId".equals(e.getErrorCode())) {
                    throw e;
                }
            }
        }
        List<Parameter> params = List.copyOf(values.keySet());

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode parametersArray = objectMapper.createArrayNode();
        List<Parameter> orderedParameters = params.stream().sorted(Comparator.comparing(Parameter::getName)).toList();
        for (Parameter p : orderedParameters) {
            parametersArray.add(parameterToNode(p, values.get(p)));
        }
        response.set("Parameters", parametersArray);
        response.set("InvalidParameters", invalidParameterNames(names,
                params.stream().map(p -> p.getName() + (p.getSelector() == null ? "" : p.getSelector())).toList(),
                name -> ssmService.parameterReadName(name, region)));
        return Response.ok(response).build();
    }

    private static List<String> parameterNames(JsonNode request) {
        JsonNode nameNodes = request.path("Names");
        if (nameNodes.isMissingNode() || nameNodes.isNull()) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull("names"));
        }
        if (!nameNodes.isArray()) {
            throw serializationException(nameNodes, "a List");
        }
        List<String> names = new ArrayList<>();
        nameNodes.forEach(n -> names.add(JsonNodes.asText(n)));
        String sizeViolation = SmithyValidationErrors.Violations.QUOTED.sizeOutOfRange(
                "names", names.toString(), names.size(), 1, 10);
        if (sizeViolation != null) {
            throw SmithyValidationErrors.validationException(sizeViolation);
        }
        return names;
    }

    /**
     * AWS reads a reference with the caller's own permission on the secret, the one the table gives
     * {@code operation} ({@link IamAuthorizedActions#reference}), checked before the secret is
     * looked up, and reports a refusal as a failed dependency call that fails the whole request.
     */
    private void authorizeSecretReads(String operation, List<String> names, boolean withDecryption, String region,
                                      SsmCaller caller) {
        Optional<IamAuthorizedActions.Reference> reference = IamAuthorizedActions.reference(operation);
        if (!withDecryption || reference.isEmpty()) {
            return;
        }
        for (String name : names) {
            String secretArn = name.startsWith(reference.get().path())
                    ? ssmService.secretReferenceArn(name, region) : null;
            if (secretArn != null) {
                authorizeSecretRead(caller, reference.get().action(), secretArn, region);
            }
        }
    }

    /**
     * Checks the secret each value came from, which differs from the one checked before the read
     * when the secret was replaced in between.
     */
    private void authorizeSecretValues(String operation, List<Parameter> params, SsmCaller caller, String region) {
        Optional<IamAuthorizedActions.Reference> reference = IamAuthorizedActions.reference(operation);
        if (reference.isEmpty()) {
            return;
        }
        for (Parameter param : params) {
            if (param.getName().startsWith(reference.get().path())) {
                authorizeSecretRead(caller, reference.get().action(), param.getArn(), region);
                authorizeSecretKey(caller, param, region);
            }
        }
    }

    /** As {@link #authorizeSecretRead}, for the key the secret's value is encrypted with. */
    private void authorizeSecretKey(SsmCaller caller, Parameter reference, String region) {
        try {
            secureStrings.authorizeReferencedValue(caller, reference, region);
        } catch (AwsException refused) {
            throw failedDependencyCall();
        }
    }

    private static AwsException failedDependencyCall() {
        return new AwsException("ValidationException",
                "An error occurred while calling one AWS dependency service.", 400);
    }

    /**
     * Checks {@code action} on the secret {@code secretArn} for {@code caller}: the signer of the request, or the role
     * it calls as.
     */
    private void authorizeSecretRead(SsmCaller caller, String action, String secretArn, String region) {
        boolean refused;
        if (caller.roleArn() == null) {
            try {
                iamEnforcementFilter.authorizeAdditionalResource(caller.authorization(), action, secretArn);
                refused = false;
            } catch (AwsException denied) {
                refused = true;
            }
        } else {
            refused = iamEnforcementFilter.enforces()
                    && roleAccess.resourceRefusal(caller.roleArn(), action, secretArn, region).isPresent();
        }
        if (refused) {
            throw failedDependencyCall();
        }
    }

    private Response handleGetParametersByPath(JsonNode request, String region, SsmCaller caller) {
        if (!request.path("Path").isString()) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull("path"));
        }
        PageRequest pageRequest = pageRequest(request, GET_PARAMETERS_BY_PATH_MAX_RESULTS);
        String path = normalizeParameterPath(JsonNodes.asText(request.path("Path")), region);
        boolean recursive = JsonBooleanCoercion.checked(request.path("Recursive"));

        List<ParameterStringFilter> filters = parameterFilters(request);
        List<Parameter> params = ssmService.getParametersByPath(path, recursive, filters, region);
        boolean labeledVersions = filters.stream().anyMatch(filter -> "Label".equals(filter.key()));
        // A label query can return several versions of one name. The separator keeps name order,
        // and the padded version lets the cursor resume inside that parameter's history.
        Function<Parameter, String> cursor = labeledVersions
                ? p -> p.getName() + "\0" + String.format("%019d", p.getVersion()) : Parameter::getName;

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode parametersArray = objectMapper.createArrayNode();
        PaginatedResult<Parameter> page = page(pageRequest, params, cursor, ALL_ITEMS,
                GET_PARAMETERS_BY_PATH_TOKEN + ssmService.accountId() + ":" + region + ":" + recursive + ":"
                        + (path.endsWith("/") ? path : path + "/") + (labeledVersions ? ":labels" : ""));
        for (Parameter p : page.items()) {
            parametersArray.add(parameterToNode(p,
                    answeredValue("GetParametersByPath", request, caller, p, region)));
        }
        response.set("Parameters", parametersArray);
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleDeleteParameter(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("Name"));
        ssmService.deleteParameter(name, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDeleteParameters(JsonNode request, String region) {
        List<String> names = parameterNames(request);
        List<String> deleted = ssmService.deleteParameters(names, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode deletedArray = objectMapper.createArrayNode();
        deleted.forEach(deletedArray::add);
        response.set("DeletedParameters", deletedArray);
        response.set("InvalidParameters", invalidParameterNames(names, deleted));
        return Response.ok(response).build();
    }

    private ArrayNode invalidParameterNames(List<String> requestedNames, List<String> returnedNames) {
        return invalidParameterNames(requestedNames, returnedNames, Function.identity());
    }

    private ArrayNode invalidParameterNames(List<String> requestedNames, List<String> returnedNames,
                                             Function<String, String> resolveName) {
        Set<String> returnedNameSet = new HashSet<>(returnedNames);
        ArrayNode invalidNames = objectMapper.createArrayNode();
        requestedNames.stream()
                .filter(name -> !returnedNameSet.contains(resolveName.apply(name)))
                .forEach(invalidNames::add);
        return invalidNames;
    }

    private Response handleGetParameterHistory(JsonNode request, String region, SsmCaller caller) {
        PageRequest pageRequest = pageRequest(request, GET_PARAMETER_HISTORY_MAX_RESULTS);
        String name = normalizeParameterName(JsonNodes.asText(request.path("Name")), region);
        List<ParameterHistory> history = ssmService.getParameterHistory(name, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode historyArray = objectMapper.createArrayNode();
        // Zero-padded so the cursor's string order is version order ("10" would sort before "9").
        PaginatedResult<ParameterHistory> page = page(pageRequest, history,
                h -> String.format("%019d", h.getVersion()), ALL_ITEMS,
                GET_PARAMETER_HISTORY_TOKEN + ssmService.accountId() + ":" + region + ":" + name);
        for (ParameterHistory h : page.items()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("Name", h.getName());
            node.put("Version", h.getVersion());
            node.put("Value", answeredValue("GetParameterHistory", request, caller,
                    SsmSecureStringReads.Stored.of(h, ssmService.parameterArn(h.getName(), region)).orElse(null),
                    h.getValue(), h.getEncryptedValue(), region));
            node.put("Type", h.getType());
            if (h.getKeyId() != null) {
                node.put("KeyId", h.getKeyId());
            }
            node.put("LastModifiedDate", EpochSeconds.fromInstant(h.getLastModifiedDate()));
            if (h.getLastModifiedUser() != null) {
                node.put("LastModifiedUser", h.getLastModifiedUser());
            }
            if (h.getDescription() != null) {
                node.put("Description", h.getDescription());
            }
            if (h.getLabels() != null && !h.getLabels().isEmpty()) {
                ArrayNode labelsArray = objectMapper.createArrayNode();
                h.getLabels().forEach(labelsArray::add);
                node.set("Labels", labelsArray);
            }
            historyArray.add(node);
        }
        response.set("Parameters", historyArray);
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private static final int DESCRIBE_PARAMETERS_MAX_RESULTS = 50;
    private static final int GET_PARAMETERS_BY_PATH_MAX_RESULTS = 10;
    private static final int GET_PARAMETER_HISTORY_MAX_RESULTS = 50;
    private static final int ALL_ITEMS = Integer.MAX_VALUE;
    private static final String DESCRIBE_PARAMETERS_TOKEN = "DescribeParameters:";
    private static final String GET_PARAMETERS_BY_PATH_TOKEN = "GetParametersByPath:";
    private static final String GET_PARAMETER_HISTORY_TOKEN = "GetParameterHistory:";

    private record PageRequest(Integer maxResults, String nextToken) {
    }

    /**
     * Reads {@code MaxResults}/{@code NextToken} before the operation runs, so a malformed field is
     * reported as such rather than masked by, say, {@code ParameterNotFound}. A non-numeric
     * {@code MaxResults} or non-string {@code NextToken} fails to deserialize, as on AWS.
     */
    private static PageRequest pageRequest(JsonNode request, int maxPage) {
        Integer maxResults = request.hasNonNull("MaxResults")
                ? SsmJsonDeserialization.optionalInteger(request.path("MaxResults"), 0) : null;
        if (maxResults != null && (maxResults < 1 || maxResults > maxPage)) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + maxResults + "' at 'maxResults' failed to "
                            + "satisfy constraint: Member must have value between 1 and " + maxPage);
        }
        return new PageRequest(maxResults, optionalString(request, "NextToken"));
    }

    /**
     * {@link #pageRequest(JsonNode, int)} for an operation whose {@code MaxResults} has a floor, which
     * AWS refuses naming only the bound the value breaks and not the value itself.
     */
    private static PageRequest pageRequest(JsonNode request, int minPage, int maxPage) {
        Integer maxResults = request.hasNonNull("MaxResults")
                ? SsmJsonDeserialization.optionalInteger(request.path("MaxResults"), 0) : null;
        if (maxResults != null) {
            String violation = SmithyValidationErrors.Violations.WITHOUT_VALUES
                    .outOfRange("maxResults", maxResults, minPage, maxPage);
            if (violation != null) {
                throw SmithyValidationErrors.validationException(violation);
            }
        }
        return new PageRequest(maxResults, optionalString(request, "NextToken"));
    }

    /**
     * Pages a listing, returning {@code defaultPage} items when {@code MaxResults} is omitted.
     * GetParametersByPath, GetParameterHistory and DescribeInstanceInformation pass
     * {@link #ALL_ITEMS} rather than AWS's single page, so callers that never follow {@code NextToken} still see every item. A token carries
     * {@code namespace}, so one minted for another operation, account, region, path or parameter is refused
     * instead of read as a position here.
     */
    private static <T> PaginatedResult<T> page(PageRequest pageRequest, List<T> items,
                                               Function<T, String> cursorOf, int defaultPage, String namespace) {
        Integer maxResults = pageRequest.maxResults();
        return Pagination.paginate(items, cursorOf, maxResults != null ? maxResults : defaultPage,
                pageRequest.nextToken(), namespace,
                token -> new AwsException("InvalidNextToken", "The specified token isn't valid.", 400));
    }

    private static void putNextToken(ObjectNode response, PaginatedResult<?> page) {
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
    }

    private Response handleDescribeParameters(JsonNode request, String region) {
        List<ParameterStringFilter> filters = parameterFilters(request);
        // The deprecated Filters shape has no option; each of its keys matches exactly.
        for (JsonNode f : request.path("Filters")) {
            String key = JsonNodes.asText(f.path("Key"), null);
            if (!"Name".equals(key) && !"Type".equals(key) && !"KeyId".equals(key)) {
                throw SsmService.invalidFilterKey();
            }
            filters.add(new ParameterStringFilter(key, "Equals", textValues(f.path("Values"))));
        }

        PageRequest pageRequest = pageRequest(request, DESCRIBE_PARAMETERS_MAX_RESULTS);
        PaginatedResult<Parameter> page = page(pageRequest, ssmService.describeParameters(filters, region),
                Parameter::getName, DESCRIBE_PARAMETERS_MAX_RESULTS,
                DESCRIBE_PARAMETERS_TOKEN + ssmService.accountId() + ":" + region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode parametersArray = objectMapper.createArrayNode();
        for (Parameter p : page.items()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("Name", p.getName());
            node.put("ARN", p.getArn());
            node.put("Type", p.getType());
            node.put("Version", p.getVersion());
            node.put("LastModifiedDate", EpochSeconds.fromInstant(p.getLastModifiedDate()));
            if (p.getLastModifiedUser() != null) {
                node.put("LastModifiedUser", p.getLastModifiedUser());
            }
            if (p.getDescription() != null) {
                node.put("Description", p.getDescription());
            }
            node.put("DataType", p.getDataType());
            String keyId = SsmService.keyIdOf(p);
            if (keyId != null) {
                node.put("KeyId", keyId);
            }
            if (p.getAllowedPattern() != null) {
                node.put("AllowedPattern", p.getAllowedPattern());
            }
            node.put("Tier", SsmService.tierOf(p));
            if (p.getPolicies() != null) {
                ArrayNode policies = node.putArray("Policies");
                for (JsonNode policy : p.getPolicies()) {
                    policies.addObject()
                            .put("PolicyText", policy.toString())
                            .put("PolicyType", JsonNodes.asText(policy.path("Type"), null))
                            .put("PolicyStatus", "Pending");
                }
            }
            parametersArray.add(node);
        }
        response.set("Parameters", parametersArray);
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    /** Terraform sends every optional field, unset ones as "", which AWS reads as absent. */
    private static String optionalText(JsonNode request, String field) {
        String text = JsonNodes.asText(request.path(field), "");
        return text.isEmpty() ? null : text;
    }

    private static List<ParameterStringFilter> parameterFilters(JsonNode request) {
        List<ParameterStringFilter> filters = new ArrayList<>();
        for (JsonNode filter : request.path("ParameterFilters")) {
            filters.add(new ParameterStringFilter(JsonNodes.asText(filter.path("Key"), null),
                    JsonNodes.asText(filter.path("Option"), null), textValues(filter.path("Values"))));
        }
        return filters;
    }

    private static List<String> textValues(JsonNode values) {
        List<String> result = new ArrayList<>();
        values.forEach(v -> result.add(JsonNodes.asText(v)));
        return result;
    }

    private Response handleDescribePatchBaselines(JsonNode request, String region) {
        Map<String, List<String>> filters = new HashMap<>();
        JsonNode filtersNode = request.path("Filters");
        if (filtersNode.isArray()) {
            for (JsonNode f : filtersNode) {
                String key = JsonNodes.asText(f.path("Key"), "");
                List<String> values = new ArrayList<>();
                f.path("Values").forEach(v -> values.add(JsonNodes.asText(v)));
                if (!key.isEmpty()) {
                    filters.put(key, values);
                }
            }
        }

        List<PatchBaselineIdentity> baselines = ssmService.describePatchBaselines(filters);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode identities = objectMapper.createArrayNode();
        for (PatchBaselineIdentity b : baselines) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("BaselineId", b.baselineId());
            node.put("BaselineName", b.baselineName());
            node.put("OperatingSystem", b.operatingSystem());
            node.put("BaselineDescription", b.baselineDescription());
            node.put("DefaultBaseline", b.defaultBaseline());
            identities.add(node);
        }
        response.set("BaselineIdentities", identities);
        return Response.ok(response).build();
    }

    private Response handleGetDefaultPatchBaseline(JsonNode request, String region) {
        String operatingSystem = request.hasNonNull("OperatingSystem") ? JsonNodes.asText(request.path("OperatingSystem")) : null;
        String baselineId = ssmService.getDefaultPatchBaseline(operatingSystem);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("BaselineId", baselineId);
        response.put("OperatingSystem", (operatingSystem == null || operatingSystem.isBlank()) ? "WINDOWS" : operatingSystem);
        return Response.ok(response).build();
    }

    /**
     * Reads the required {@code Name} member of a document operation.
     *
     * <p>{@code JsonNode.path(...).asText()} yields {@code ""} — not null — for an absent
     * field, so without this guard a request with {@code Name} omitted builds the storage
     * key {@code "<region>|"} and surfaces a not-found error for a blank document name.
     * Botocore constrains {@code DocumentName} to {@code ^[a-zA-Z0-9_\-.]{3,128}$}, so a
     * blank name is a constraint violation, which AWS reports as {@code ValidationException}
     * rather than any per-operation error (none of these operations model one that fits:
     * {@code InvalidDocument} means "does not exist", and {@code CreateDocument} does not
     * model it at all).
     */
    /** Botocore's {@code DocumentName} pattern, verbatim from the model. */
    private static final Pattern DOCUMENT_NAME = Pattern.compile("^[a-zA-Z0-9_\\-.]{3,128}$");

    /**
     * {@code GetDocument}, {@code DescribeDocument} and {@code StartSession} allow the
     * {@code :} and {@code /} characters used by a full document ARN.
     */
    static final Pattern DOCUMENT_NAME_OR_ARN = Pattern.compile("^[a-zA-Z0-9_\\-.:/]{3,128}$");

    private static final Pattern DOCUMENT_VERSION =
            Pattern.compile("([$]LATEST|[$]DEFAULT|[$]APPROVED|[$]PENDING_REVIEW|^[1-9][0-9]*$)");

    private String requireDocumentName(JsonNode request) {
        return requireDocumentName(request, DOCUMENT_NAME);
    }

    private String requireDocumentNameOrArn(JsonNode request) {
        return requireDocumentName(request, DOCUMENT_NAME_OR_ARN);
    }

    private String requireDocumentName(JsonNode request, Pattern pattern) {
        JsonNode nameNode = request.path("Name");
        String name = JsonNodes.asText(nameNode);
        if (!nameNode.isString() || !pattern.matcher(name).matches()) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + name + "' at 'name' failed to satisfy constraint: "
                            + "Member must satisfy regular expression pattern: " + pattern.pattern());
        }
        return name;
    }

    /**
     * Reads the required {@code PermissionType} member of the two document-permission
     * operations. Botocore models {@code DocumentPermissionType} as an enum with the single
     * value {@code Share} and models {@code InvalidPermissionType} on both operations for
     * anything else. An absent value is a missing required member, which AWS reports as
     * {@code ValidationException} — the same treatment as an absent {@code Name}.
     */
    private void requireSharePermissionType(JsonNode request) {
        String permissionType = JsonNodes.asText(request.path("PermissionType"));
        if (permissionType == null || permissionType.isBlank()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("permissionType"));
        }
        if (!"Share".equals(permissionType)) {
            throw new AwsException("InvalidPermissionType",
                    "The permission type isn't supported. Share is the only supported permission type.",
                    400);
        }
    }

    /**
     * The {@code DocumentType} enum, verbatim from the model. The value is stored on the document
     * and echoed back by GetDocument, DescribeDocument and the create/update responses, so an
     * unmodelled one is not merely accepted — it becomes the document's type for good.
     */
    private static final Set<String> DOCUMENT_TYPES = Set.of(
            "Command", "Policy", "Automation", "Session", "Package",
            "ApplicationConfiguration", "ApplicationConfigurationSchema", "DeploymentStrategy",
            "ChangeCalendar", "Automation.ChangeTemplate", "ProblemAnalysis",
            "ProblemAnalysisTemplate", "CloudFormation", "ConformancePackTemplate",
            "QuickSetup", "ManualApprovalPolicy", "AutoApprovalPolicy");

    /** {@code AccountIds} members are twelve digits or the case-insensitive wildcard {@code all}. */
    private static final Pattern ACCOUNT_ID = Pattern.compile("(?i)all|[0-9]{12}");

    private static final Pattern SHARED_DOCUMENT_VERSION = Pattern.compile("([$]LATEST|[$]DEFAULT|[$]ALL)");

    /** {@code AccountIdsToAdd} and {@code AccountIdsToRemove} are both capped at 20 members. */
    private static final int MAX_ACCOUNT_IDS = 20;

    /**
     * Reads the optional {@code DocumentType}, defaulting to AWS's own {@code Command}. Anything
     * outside the enum is a ValidationException rather than a stored document type nothing else
     * in the emulator — or in AWS — will ever recognise.
     */
    private String requireDocumentType(JsonNode request) {
        String documentType = JsonNodes.asText(request.path("DocumentType"), "Command");
        if (!DOCUMENT_TYPES.contains(documentType)) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + documentType + "' at 'documentType' failed to "
                            + "satisfy constraint: Member must satisfy enum value set: " + DOCUMENT_TYPES);
        }
        return documentType;
    }

    /**
     * Reads one of the two {@code AccountIds} lists on ModifyDocumentPermission. The members are
     * written straight into the document's share list, so an id that is not an account id would
     * be reported back by DescribeDocumentPermission as though the share had happened.
     */
    private List<String> accountIds(JsonNode request, String field) {
        JsonNode fieldNode = request.path(field);
        if (!fieldNode.isMissingNode() && !fieldNode.isNull() && !fieldNode.isArray()) {
            throw SmithyValidationErrors.validationException(
                    "Value at '" + decapitalize(field) + "' failed to satisfy "
                            + "constraint: Member must be a list");
        }
        List<String> accountIds = new ArrayList<>();
        fieldNode.forEach(node -> accountIds.add(JsonNodes.asText(node)));
        if (accountIds.size() > MAX_ACCOUNT_IDS) {
            throw SmithyValidationErrors.validationException(
                    "Value at '" + decapitalize(field) + "' failed to satisfy "
                            + "constraint: Member must have length less than or equal to " + MAX_ACCOUNT_IDS);
        }
        for (String accountId : accountIds) {
            if (!ACCOUNT_ID.matcher(accountId).matches()) {
                throw SmithyValidationErrors.validationException(
                        "Value '" + accountId + "' at '" + decapitalize(field)
                                + "' failed to satisfy constraint: Member must satisfy regular expression "
                                + "pattern: (?i)all|[0-9]{12}");
            }
        }
        return accountIds;
    }

    private static String decapitalize(String field) {
        return Character.toLowerCase(field.charAt(0)) + field.substring(1);
    }

    private Response handleGetDocument(JsonNode request, String region) {
        String name = requireDocumentNameOrArn(request);
        String version = optionalText(request, "DocumentVersion");
        SsmDocument document = ssmService.readableDocument(name, version, region);
        String effectiveVersion = SsmService.resolveDocumentVersion(document, version);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("Name", document.getName());
        response.put("DocumentType", document.getDocumentType());
        response.put("DocumentVersion", effectiveVersion);
        response.put("Content", document.getContentForVersion(effectiveVersion));
        response.put("Status", document.getStatus());
        return Response.ok(response).build();
    }

    private Response handleCreateDocument(JsonNode request, String region) {
        String name = requireDocumentName(request);
        String content = requireDocumentContent(request);
        String documentType = requireDocumentType(request);

        SsmDocument document = ssmService.createDocument(name, content, documentType, requestTags(request), region);
        return Response.ok(documentDescriptionResponse(document)).build();
    }

    /**
     * Reads the required {@code Content} member of CreateDocument/UpdateDocument. Botocore
     * models {@code DocumentContent} as a string with {@code min: 1}, and both operations
     * require it. {@code JsonNode.path(...).asText()} silently yields {@code ""} for either
     * an absent member or a non-textual one (e.g. a JSON object sent instead of a JSON- or
     * YAML-encoded string), so without this guard a malformed request stores or overwrites a
     * document's content with an empty string instead of failing.
     */
    private String requireDocumentContent(JsonNode request) {
        JsonNode contentNode = request.path("Content");
        if (!contentNode.isString() || JsonNodes.asText(contentNode).isBlank()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("content"));
        }
        return JsonNodes.asText(contentNode);
    }

    private Response handleUpdateDocument(JsonNode request, String region) {
        String name = requireDocumentName(request);
        String content = requireDocumentContent(request);

        SsmDocument document = ssmService.updateDocument(name, content, region);
        return Response.ok(documentDescriptionResponse(document)).build();
    }

    private Response handleUpdateDocumentDefaultVersion(JsonNode request, String region) {
        String name = requireDocumentName(request);
        JsonNode version = request.path("DocumentVersion");
        if (!version.isTextual() || !version.textValue().matches("[1-9][0-9]*")) {
            throw SmithyValidationErrors.validationException(
                    "Value at 'documentVersion' failed to satisfy constraint: "
                            + "Member must satisfy regular expression pattern: [1-9][0-9]*");
        }
        SsmDocument document = ssmService.updateDocumentDefaultVersion(name, version.textValue(), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.putObject("Description")
                .put("Name", document.getName())
                .put("DefaultVersion", String.valueOf(document.getDefaultVersion()));
        return Response.ok(response).build();
    }

    private ObjectNode documentDescriptionResponse(SsmDocument document) {
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode description = objectMapper.createObjectNode();
        description.put("Name", document.getName());
        description.put("DocumentType", document.getDocumentType());
        description.put("DocumentVersion", String.valueOf(document.getDocumentVersion()));
        description.put("Status", document.getStatus());
        description.put("LatestVersion", String.valueOf(document.getDocumentVersion()));
        description.put("DefaultVersion", String.valueOf(document.getDefaultVersion()));
        description.set("Tags", tagList(document.getTags()));
        response.set("DocumentDescription", description);
        return response;
    }

    private Response handleModifyDocumentPermission(JsonNode request, String region) {
        String name = requireDocumentName(request);
        requireSharePermissionType(request);
        List<String> accountIdsToAdd = accountIds(request, "AccountIdsToAdd");
        List<String> accountIdsToRemove = accountIds(request, "AccountIdsToRemove");
        if (accountIdsToAdd.isEmpty() && accountIdsToRemove.isEmpty()) {
            throw SmithyValidationErrors.validationException(
                    "Value null at 'accountIdsToAdd' failed to satisfy "
                            + "constraint: Member must not be null, or a value must be specified for "
                            + "'accountIdsToRemove'");
        }

        String sharedVersion = JsonNodes.asText(request.path("SharedDocumentVersion"), "$DEFAULT");
        if (!SHARED_DOCUMENT_VERSION.matcher(sharedVersion).matches()) {
            throw SmithyValidationErrors.validationException("Value at 'sharedDocumentVersion' failed to satisfy "
                    + "constraint: Member must satisfy regular expression pattern: " + SHARED_DOCUMENT_VERSION);
        }

        ssmService.modifyDocumentPermission(name, accountIdsToAdd, accountIdsToRemove, sharedVersion, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDescribeDocumentPermission(JsonNode request, String region) {
        String name = requireDocumentName(request);
        requireSharePermissionType(request);
        Map<String, String> shared = ssmService.documentSharedVersions(name, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode ids = objectMapper.createArrayNode();
        shared.keySet().forEach(ids::add);
        response.set("AccountIds", ids);
        ArrayNode sharingInfo = objectMapper.createArrayNode();
        shared.forEach((accountId, version) -> {
            ObjectNode info = objectMapper.createObjectNode();
            info.put("AccountId", accountId);
            info.put("SharedDocumentVersion", version);
            sharingInfo.add(info);
        });
        response.set("AccountSharingInfoList", sharingInfo);
        return Response.ok(response).build();
    }

    private Response handleListDocuments(JsonNode request, String region) {
        Map<String, List<String>> filters = new HashMap<>();
        if (request.has("Filters") && request.path("Filters").isArray()) {
            for (JsonNode f : request.path("Filters")) {
                String key = JsonNodes.asText(f.path("Key"), "");
                List<String> values = new ArrayList<>();
                if (f.has("Values") && f.path("Values").isArray()) {
                    f.path("Values").forEach(v -> values.add(JsonNodes.asText(v)));
                } else if (f.hasNonNull("Value")) {
                    values.add(JsonNodes.asText(f.path("Value")));
                }
                if (!key.isEmpty() && !values.isEmpty()) {
                    filters.computeIfAbsent(key, k -> new ArrayList<>()).addAll(values);
                }
            }
        }
        if (request.has("DocumentFilterList") && request.path("DocumentFilterList").isArray()) {
            for (JsonNode f : request.path("DocumentFilterList")) {
                String key = f.has("key") ? JsonNodes.asText(f.path("key"), "") : JsonNodes.asText(f.path("Key"), "");
                List<String> values = new ArrayList<>();
                if (f.has("Values") && f.path("Values").isArray()) {
                    f.path("Values").forEach(v -> values.add(JsonNodes.asText(v)));
                } else if (f.hasNonNull("value")) {
                    values.add(JsonNodes.asText(f.path("value")));
                } else if (f.hasNonNull("Value")) {
                    values.add(JsonNodes.asText(f.path("Value")));
                }
                if (!key.isEmpty() && !values.isEmpty()) {
                    filters.computeIfAbsent(key, k -> new ArrayList<>()).addAll(values);
                }
            }
        }

        List<SsmDocument> documents = ssmService.listDocuments(region, filters.isEmpty() ? null : filters);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode docArray = objectMapper.createArrayNode();
        for (SsmDocument d : documents) {
            ObjectNode docNode = objectMapper.createObjectNode();
            docNode.put("Name", d.getName());
            if (d.getCreatedDate() != null) {
                docNode.put("CreatedDate", EpochSeconds.fromInstant(d.getCreatedDate()));
            }
            docNode.put("DocumentType", d.getDocumentType());
            docNode.put("DocumentVersion", String.valueOf(d.getDocumentVersion()));
            if (d.getOwner() != null) {
                docNode.put("Owner", d.getOwner());
            }
            if (d.getPlatformTypes() != null) {
                ArrayNode platforms = objectMapper.createArrayNode();
                d.getPlatformTypes().forEach(platforms::add);
                docNode.set("PlatformTypes", platforms);
            }
            if (d.getSchemaVersion() != null) {
                docNode.put("SchemaVersion", d.getSchemaVersion());
            }
            if (d.getDocumentFormat() != null) {
                docNode.put("DocumentFormat", d.getDocumentFormat());
            }
            docNode.set("Tags", tagList(d.getTags()));
            docArray.add(docNode);
        }
        response.set("DocumentIdentifiers", docArray);
        return Response.ok(response).build();
    }

    static List<SsmAssociation.Target> parseTargets(JsonNode request) {
        if (!request.hasNonNull("Targets") || !request.path("Targets").isArray()) {
            return null;
        }
        List<SsmAssociation.Target> targets = new ArrayList<>();
        for (JsonNode t : request.path("Targets")) {
            String key = JsonNodes.asText(t.path("Key"));
            List<String> values = new ArrayList<>();
            if (t.has("Values") && t.path("Values").isArray()) {
                t.path("Values").forEach(v -> values.add(JsonNodes.asText(v)));
            }
            targets.add(new SsmAssociation.Target(key, values));
        }
        return targets;
    }

    private Map<String, List<String>> parseParameters(JsonNode request) {
        if (!request.hasNonNull("Parameters") || !request.path("Parameters").isObject()) {
            return null;
        }
        Map<String, List<String>> parameters = new HashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = request.path("Parameters").properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            List<String> values = new ArrayList<>();
            if (entry.getValue().isArray()) {
                entry.getValue().forEach(v -> values.add(JsonNodes.asText(v)));
            } else if (entry.getValue().isString()) {
                values.add(JsonNodes.asText(entry.getValue()));
            }
            parameters.put(entry.getKey(), values);
        }
        return parameters;
    }

    private Response handleCreateAssociation(JsonNode request, String region) {
        JsonNode nameNode = request.path("Name");
        if (!nameNode.isString() || JsonNodes.asText(nameNode).isBlank()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("name"));
        }
        String name = JsonNodes.asText(nameNode);

        String associationName = request.hasNonNull("AssociationName") ? JsonNodes.asText(request.path("AssociationName")) : null;
        String documentVersion = request.hasNonNull("DocumentVersion") ? JsonNodes.asText(request.path("DocumentVersion")) : null;
        String instanceId = request.hasNonNull("InstanceId") ? JsonNodes.asText(request.path("InstanceId")) : null;
        String scheduleExpression = request.hasNonNull("ScheduleExpression") ? JsonNodes.asText(request.path("ScheduleExpression")) : null;
        String maxErrors = request.hasNonNull("MaxErrors") ? JsonNodes.asText(request.path("MaxErrors")) : null;
        String maxConcurrency = request.hasNonNull("MaxConcurrency") ? JsonNodes.asText(request.path("MaxConcurrency")) : null;
        String complianceSeverity = request.hasNonNull("ComplianceSeverity") ? JsonNodes.asText(request.path("ComplianceSeverity")) : null;
        boolean applyOnlyAtCronInterval = request.hasNonNull("ApplyOnlyAtCronInterval")
                && JsonNodes.asBoolean(request.path("ApplyOnlyAtCronInterval"), false);

        List<SsmAssociation.Target> targets = parseTargets(request);
        Map<String, List<String>> parameters = parseParameters(request);

        boolean hasInstanceId = instanceId != null && !instanceId.isBlank();
        boolean hasTargets = targets != null && !targets.isEmpty();
        if (!hasInstanceId && !hasTargets) {
            throw new AwsException("ValidationException",
                    "Either InstanceId or Targets must be specified.", 400);
        }

        SsmAssociation assoc = ssmService.createAssociation(
                name, associationName, documentVersion, instanceId, targets, parameters, scheduleExpression,
                maxErrors, maxConcurrency, complianceSeverity, applyOnlyAtCronInterval, requestTags(request), region);
        assoc = stateManagerService.onAssociationCreated(assoc, region);

        return Response.ok(associationDescriptionResponse(assoc)).build();
    }

    private Response handleUpdateAssociation(JsonNode request, String region) {
        String associationId = request.hasNonNull("AssociationId") ? JsonNodes.asText(request.path("AssociationId")) : null;
        if (associationId == null || associationId.isBlank()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("associationId"));
        }

        String name = request.hasNonNull("Name") ? requireDocumentNameOrArn(request) : null;
        String associationName = request.hasNonNull("AssociationName") ? request.path("AssociationName").asText() : null;
        String associationVersion = request.hasNonNull("AssociationVersion")
                ? request.path("AssociationVersion").asText() : null;
        String documentVersion = request.hasNonNull("DocumentVersion") ? request.path("DocumentVersion").asText() : null;
        String scheduleExpression = request.hasNonNull("ScheduleExpression") ? request.path("ScheduleExpression").asText() : null;
        String maxErrors = request.hasNonNull("MaxErrors") ? request.path("MaxErrors").asText() : null;
        String maxConcurrency = request.hasNonNull("MaxConcurrency") ? request.path("MaxConcurrency").asText() : null;
        String complianceSeverity = request.hasNonNull("ComplianceSeverity") ? request.path("ComplianceSeverity").asText() : null;
        Boolean applyOnlyAtCronInterval = request.hasNonNull("ApplyOnlyAtCronInterval")
                ? JsonNodes.asBoolean(request.path("ApplyOnlyAtCronInterval"), false) : null;
        List<SsmAssociation.Target> targets = parseTargets(request);
        Map<String, List<String>> parameters = parseParameters(request);

        SsmAssociation assoc = ssmService.updateAssociation(
                associationId, name, associationName, documentVersion, targets, parameters, scheduleExpression,
                maxErrors, maxConcurrency, complianceSeverity, applyOnlyAtCronInterval, associationVersion, region);
        assoc = stateManagerService.onAssociationUpdated(assoc, region);

        return Response.ok(associationDescriptionResponse(assoc)).build();
    }

    private Response handleListAssociations(JsonNode request, String region) {
        Map<String, List<String>> filters = new HashMap<>();
        if (request.has("AssociationFilterList") && request.path("AssociationFilterList").isArray()) {
            for (JsonNode f : request.path("AssociationFilterList")) {
                String key = f.has("key") ? JsonNodes.asText(f.path("key"), "") : JsonNodes.asText(f.path("Key"), "");
                List<String> values = new ArrayList<>();
                if (f.hasNonNull("value")) {
                    values.add(JsonNodes.asText(f.path("value")));
                } else if (f.hasNonNull("Value")) {
                    values.add(JsonNodes.asText(f.path("Value")));
                } else if (f.has("Values") && f.path("Values").isArray()) {
                    f.path("Values").forEach(v -> values.add(JsonNodes.asText(v)));
                }
                if (!key.isEmpty() && !values.isEmpty()) {
                    filters.computeIfAbsent(key, k -> new ArrayList<>()).addAll(values);
                }
            }
        }

        List<SsmAssociation> associations = ssmService.listAssociations(region, filters);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode associationsArray = objectMapper.createArrayNode();
        for (SsmAssociation assoc : associations) {
            associationsArray.add(associationSummaryToNode(assoc));
        }
        response.set("Associations", associationsArray);
        return Response.ok(response).build();
    }

    private Response handleDescribeAssociation(JsonNode request, String region) {
        String associationId = request.hasNonNull("AssociationId") ? JsonNodes.asText(request.path("AssociationId")) : null;
        String name = request.hasNonNull("Name") ? JsonNodes.asText(request.path("Name")) : null;
        String instanceId = request.hasNonNull("InstanceId") ? JsonNodes.asText(request.path("InstanceId")) : null;

        boolean hasAssocId = associationId != null && !associationId.isBlank();
        boolean hasNameAndInstance = (name != null && !name.isBlank()) && (instanceId != null && !instanceId.isBlank());
        if (!hasAssocId && !hasNameAndInstance) {
            throw new AwsException("ValidationException",
                    "Either AssociationId or both Name and InstanceId must be specified.", 400);
        }

        SsmAssociation assoc = ssmService.describeAssociation(associationId, name, instanceId, region);
        return Response.ok(associationDescriptionResponse(assoc)).build();
    }

    private Response handleDeleteAssociation(JsonNode request, String region) {
        String associationId = request.hasNonNull("AssociationId") ? JsonNodes.asText(request.path("AssociationId")) : null;
        String name = request.hasNonNull("Name") ? JsonNodes.asText(request.path("Name")) : null;
        String instanceId = request.hasNonNull("InstanceId") ? JsonNodes.asText(request.path("InstanceId")) : null;

        boolean hasAssocId = associationId != null && !associationId.isBlank();
        boolean hasNameAndInstance = (name != null && !name.isBlank()) && (instanceId != null && !instanceId.isBlank());
        if (!hasAssocId && !hasNameAndInstance) {
            throw new AwsException("ValidationException",
                    "Either AssociationId or both Name and InstanceId must be specified.", 400);
        }

        stateManagerService.deleteAssociation(associationId, name, instanceId, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleStartAssociationsOnce(JsonNode request, String region) {
        List<String> associationIds = new ArrayList<>();
        JsonNode idsNode = request.path("AssociationIds");
        if (idsNode.isArray()) {
            idsNode.forEach(n -> associationIds.add(JsonNodes.asText(n)));
        }
        stateManagerService.startAssociationsOnce(associationIds, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDescribeAssociationExecutions(JsonNode request, String region) {
        String associationId = request.hasNonNull("AssociationId") ? JsonNodes.asText(request.path("AssociationId")) : null;
        if (associationId == null || associationId.isBlank()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("associationId"));
        }
        List<SsmStateManagerService.ExecutionFilter> filters = new ArrayList<>();
        JsonNode filtersNode = request.path("Filters");
        if (filtersNode.isArray()) {
            for (JsonNode filter : filtersNode) {
                String key = JsonNodes.asText(filter.path("Key"), null);
                String value = JsonNodes.asText(filter.path("Value"), null);
                String type = JsonNodes.asText(filter.path("Type"), "EQUAL");
                filters.add(new SsmStateManagerService.ExecutionFilter(key, value, type));
            }
        }
        Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", "ValidationException");
        String nextToken = Pagination.parseNextToken(request, "NextToken", "ValidationException");

        PaginatedResult<AssociationExecution> page = stateManagerService.describeAssociationExecutions(
                associationId, filters, maxResults, nextToken, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode executions = objectMapper.createArrayNode();
        for (AssociationExecution exec : page.items()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("AssociationId", exec.getAssociationId());
            if (exec.getAssociationVersion() != null) {
                node.put("AssociationVersion", exec.getAssociationVersion());
            }
            node.put("ExecutionId", exec.getExecutionId());
            node.put("Status", exec.getStatus());
            if (exec.getDetailedStatus() != null) {
                node.put("DetailedStatus", exec.getDetailedStatus());
            }
            if (exec.getCreatedTime() != null) {
                node.put("CreatedTime", EpochSeconds.fromInstant(exec.getCreatedTime()));
            }
            if (exec.getLastExecutionDate() != null) {
                node.put("LastExecutionDate", EpochSeconds.fromInstant(exec.getLastExecutionDate()));
            }
            if (exec.getResourceCountByStatus() != null) {
                node.put("ResourceCountByStatus", exec.getResourceCountByStatus());
            }
            executions.add(node);
        }
        response.set("AssociationExecutions", executions);
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDescribeAssociationExecutionTargets(JsonNode request, String region) {
        String associationId = request.hasNonNull("AssociationId") ? JsonNodes.asText(request.path("AssociationId")) : null;
        if (associationId == null || associationId.isBlank()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("associationId"));
        }
        String executionId = request.hasNonNull("ExecutionId") ? JsonNodes.asText(request.path("ExecutionId")) : null;
        if (executionId == null || executionId.isBlank()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("executionId"));
        }
        List<SsmStateManagerService.TargetFilter> filters = new ArrayList<>();
        JsonNode filtersNode = request.path("Filters");
        if (filtersNode.isArray()) {
            for (JsonNode filter : filtersNode) {
                String key = JsonNodes.asText(filter.path("Key"), null);
                String value = JsonNodes.asText(filter.path("Value"), null);
                if (key != null && value != null) {
                    filters.add(new SsmStateManagerService.TargetFilter(key, value));
                }
            }
        }
        Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", "ValidationException");
        String nextToken = Pagination.parseNextToken(request, "NextToken", "ValidationException");

        PaginatedResult<AssociationExecutionTarget> page = stateManagerService.describeAssociationExecutionTargets(
                associationId, executionId, filters, maxResults, nextToken, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode targets = objectMapper.createArrayNode();
        for (AssociationExecutionTarget target : page.items()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("AssociationId", target.getAssociationId());
            if (target.getAssociationVersion() != null) {
                node.put("AssociationVersion", target.getAssociationVersion());
            }
            node.put("ExecutionId", target.getExecutionId());
            node.put("ResourceId", target.getResourceId());
            node.put("ResourceType", target.getResourceType());
            node.put("Status", target.getStatus());
            if (target.getDetailedStatus() != null) {
                node.put("DetailedStatus", target.getDetailedStatus());
            }
            if (target.getLastExecutionDate() != null) {
                node.put("LastExecutionDate", EpochSeconds.fromInstant(target.getLastExecutionDate()));
            }
            if (target.getOutputSourceId() != null || target.getOutputSourceType() != null) {
                ObjectNode outputSource = objectMapper.createObjectNode();
                if (target.getOutputSourceId() != null) {
                    outputSource.put("OutputSourceId", target.getOutputSourceId());
                }
                if (target.getOutputSourceType() != null) {
                    outputSource.put("OutputSourceType", target.getOutputSourceType());
                }
                node.set("OutputSource", outputSource);
            }
            targets.add(node);
        }
        response.set("AssociationExecutionTargets", targets);
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDescribeInstanceAssociationsStatus(JsonNode request, String region) {
        String instanceId = request.hasNonNull("InstanceId") ? JsonNodes.asText(request.path("InstanceId")) : null;
        if (instanceId == null || instanceId.isBlank()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("instanceId"));
        }
        Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", "ValidationException");
        String nextToken = Pagination.parseNextToken(request, "NextToken", "ValidationException");

        PaginatedResult<AssociationExecutionTarget> page = stateManagerService.describeInstanceAssociationsStatus(
                instanceId, maxResults, nextToken, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode infos = objectMapper.createArrayNode();
        for (AssociationExecutionTarget target : page.items()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("AssociationId", target.getAssociationId());
            if (target.getDocumentName() != null) {
                node.put("Name", target.getDocumentName());
            }
            if (target.getDocumentVersion() != null) {
                node.put("DocumentVersion", target.getDocumentVersion());
            }
            if (target.getAssociationVersion() != null) {
                node.put("AssociationVersion", target.getAssociationVersion());
            }
            node.put("InstanceId", target.getResourceId());
            if (target.getLastExecutionDate() != null) {
                node.put("ExecutionDate", EpochSeconds.fromInstant(target.getLastExecutionDate()));
            }
            node.put("Status", target.getStatus());
            if (target.getDetailedStatus() != null) {
                node.put("DetailedStatus", target.getDetailedStatus());
            }
            if (target.getExecutionSummary() != null) {
                node.put("ExecutionSummary", target.getExecutionSummary());
            }
            if (target.getErrorCode() != null) {
                node.put("ErrorCode", target.getErrorCode());
            }
            if (target.getAssociationName() != null) {
                node.put("AssociationName", target.getAssociationName());
            }
            infos.add(node);
        }
        response.set("InstanceAssociationStatusInfos", infos);
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleListComplianceItems(JsonNode request, String region) {
        List<SsmStateManagerService.ComplianceFilter> filters = parseComplianceFilters(request);
        List<String> resourceIds = parseStringArray(request.path("ResourceIds"));
        List<String> resourceTypes = parseStringArray(request.path("ResourceTypes"));
        Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", "ValidationException");
        String nextToken = Pagination.parseNextToken(request, "NextToken", "ValidationException");

        PaginatedResult<SsmStateManagerService.ComplianceItemView> page = stateManagerService.listComplianceItems(
                filters, resourceIds, resourceTypes, maxResults, nextToken, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = objectMapper.createArrayNode();
        for (SsmStateManagerService.ComplianceItemView item : page.items()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("ComplianceType", item.complianceType());
            node.put("ResourceType", item.resourceType());
            node.put("ResourceId", item.resourceId());
            node.put("Id", item.id());
            if (item.title() != null) {
                node.put("Title", item.title());
            }
            node.put("Status", item.status());
            node.put("Severity", item.severity());
            node.set("ExecutionSummary", complianceExecutionSummaryNode(
                    item.executionTime(), item.executionId(), item.executionType()));
            if (item.details() != null && !item.details().isEmpty()) {
                ObjectNode detailsNode = objectMapper.createObjectNode();
                item.details().forEach(detailsNode::put);
                node.set("Details", detailsNode);
            }
            items.add(node);
        }
        response.set("ComplianceItems", items);
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleListResourceComplianceSummaries(JsonNode request, String region) {
        List<SsmStateManagerService.ComplianceFilter> filters = parseComplianceFilters(request);
        Integer maxResults = Pagination.parseMaxResults(request, "MaxResults", "ValidationException");
        String nextToken = Pagination.parseNextToken(request, "NextToken", "ValidationException");

        PaginatedResult<SsmStateManagerService.ResourceComplianceSummaryView> page =
                stateManagerService.listResourceComplianceSummaries(filters, maxResults, nextToken, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = objectMapper.createArrayNode();
        for (SsmStateManagerService.ResourceComplianceSummaryView summary : page.items()) {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("ComplianceType", summary.complianceType());
            node.put("ResourceType", summary.resourceType());
            node.put("ResourceId", summary.resourceId());
            node.put("Status", summary.status());
            node.put("OverallSeverity", summary.overallSeverity());
            node.set("ExecutionSummary", complianceExecutionSummaryNode(
                    summary.executionTime(), summary.executionId(), summary.executionType()));

            ObjectNode compliantNode = objectMapper.createObjectNode();
            compliantNode.put("CompliantCount", summary.compliantCount());
            compliantNode.set("SeveritySummary", severitySummaryNode(summary.compliantSeverity()));
            node.set("CompliantSummary", compliantNode);

            ObjectNode nonCompliantNode = objectMapper.createObjectNode();
            nonCompliantNode.put("NonCompliantCount", summary.nonCompliantCount());
            nonCompliantNode.set("SeveritySummary", severitySummaryNode(summary.nonCompliantSeverity()));
            node.set("NonCompliantSummary", nonCompliantNode);

            summaries.add(node);
        }
        response.set("ResourceComplianceSummaryItems", summaries);
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private List<SsmStateManagerService.ComplianceFilter> parseComplianceFilters(JsonNode request) {
        List<SsmStateManagerService.ComplianceFilter> filters = new ArrayList<>();
        JsonNode filtersNode = request.path("Filters");
        if (filtersNode.isArray()) {
            for (JsonNode filter : filtersNode) {
                String key = JsonNodes.asText(filter.path("Key"), null);
                List<String> values = parseStringArray(filter.path("Values"));
                String type = JsonNodes.asText(filter.path("Type"), "EQUAL");
                if (key != null && !values.isEmpty()) {
                    filters.add(new SsmStateManagerService.ComplianceFilter(key, values, type));
                }
            }
        }
        return filters;
    }

    private static List<String> parseStringArray(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(item -> out.add(JsonNodes.asText(item)));
        }
        return out;
    }

    private ObjectNode complianceExecutionSummaryNode(Instant executionTime,
                                                      String executionId, String executionType) {
        ObjectNode summary = objectMapper.createObjectNode();
        if (executionTime != null) {
            summary.put("ExecutionTime", EpochSeconds.fromInstant(executionTime));
        }
        if (executionId != null) {
            summary.put("ExecutionId", executionId);
        }
        if (executionType != null) {
            summary.put("ExecutionType", executionType);
        }
        return summary;
    }

    private ObjectNode severitySummaryNode(SsmStateManagerService.SeverityCounts counts) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("CriticalCount", counts.criticalCount());
        node.put("HighCount", counts.highCount());
        node.put("MediumCount", counts.mediumCount());
        node.put("LowCount", counts.lowCount());
        node.put("InformationalCount", counts.informationalCount());
        node.put("UnspecifiedCount", counts.unspecifiedCount());
        return node;
    }

    private ArrayNode targetsToArray(List<SsmAssociation.Target> targets) {
        ArrayNode targetsArray = objectMapper.createArrayNode();
        for (SsmAssociation.Target t : targets) {
            ObjectNode targetNode = objectMapper.createObjectNode();
            targetNode.put("Key", t.getKey());
            ArrayNode valuesArray = objectMapper.createArrayNode();
            if (t.getValues() != null) {
                t.getValues().forEach(valuesArray::add);
            }
            targetNode.set("Values", valuesArray);
            targetsArray.add(targetNode);
        }
        return targetsArray;
    }

    private ObjectNode associationSummaryToNode(SsmAssociation assoc) {
        ObjectNode node = objectMapper.createObjectNode();
        if (assoc.getAssociationId() != null) {
            node.put("AssociationId", assoc.getAssociationId());
        }
        if (assoc.getName() != null) {
            node.put("Name", assoc.getName());
        }
        if (assoc.getAssociationName() != null) {
            node.put("AssociationName", assoc.getAssociationName());
        }
        if (assoc.getAssociationVersion() != null) {
            node.put("AssociationVersion", assoc.getAssociationVersion());
        }
        if (assoc.getDocumentVersion() != null) {
            node.put("DocumentVersion", assoc.getDocumentVersion());
        }
        if (assoc.getInstanceId() != null) {
            node.put("InstanceId", assoc.getInstanceId());
        }
        if (assoc.getTargets() != null) {
            node.set("Targets", targetsToArray(assoc.getTargets()));
        }
        if (assoc.getOverview() != null) {
            node.set("Overview", associationOverviewToNode(assoc.getOverview()));
        }
        if (assoc.getScheduleExpression() != null) {
            node.put("ScheduleExpression", assoc.getScheduleExpression());
        }
        if (assoc.getLastExecutionDate() != null) {
            node.put("LastExecutionDate", EpochSeconds.fromInstant(assoc.getLastExecutionDate()));
        }
        return node;
    }

    private ObjectNode associationDescriptionResponse(SsmAssociation assoc) {
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode desc = objectMapper.createObjectNode();

        if (assoc.getAssociationId() != null) {
            desc.put("AssociationId", assoc.getAssociationId());
        }
        if (assoc.getName() != null) {
            desc.put("Name", assoc.getName());
        }
        if (assoc.getAssociationName() != null) {
            desc.put("AssociationName", assoc.getAssociationName());
        }
        if (assoc.getDocumentVersion() != null) {
            desc.put("DocumentVersion", assoc.getDocumentVersion());
        }
        if (assoc.getInstanceId() != null) {
            desc.put("InstanceId", assoc.getInstanceId());
        }
        if (assoc.getAssociationVersion() != null) {
            desc.put("AssociationVersion", assoc.getAssociationVersion());
        }
        if (assoc.getTargets() != null) {
            desc.set("Targets", targetsToArray(assoc.getTargets()));
        }
        if (assoc.getParameters() != null) {
            ObjectNode paramsNode = objectMapper.createObjectNode();
            for (Map.Entry<String, List<String>> entry : assoc.getParameters().entrySet()) {
                ArrayNode valuesArray = objectMapper.createArrayNode();
                if (entry.getValue() != null) {
                    entry.getValue().forEach(valuesArray::add);
                }
                paramsNode.set(entry.getKey(), valuesArray);
            }
            desc.set("Parameters", paramsNode);
        }
        if (assoc.getScheduleExpression() != null) {
            desc.put("ScheduleExpression", assoc.getScheduleExpression());
        }
        if (assoc.getStatus() != null) {
            ObjectNode statusNode = objectMapper.createObjectNode();
            statusNode.put("Name", assoc.getStatus().getName());
            if (assoc.getStatus().getMessage() != null) {
                statusNode.put("Message", assoc.getStatus().getMessage());
            }
            if (assoc.getStatus().getDate() != null) {
                statusNode.put("Date", EpochSeconds.fromInstant(assoc.getStatus().getDate()));
            }
            if (assoc.getStatus().getAdditionalInfo() != null) {
                statusNode.put("AdditionalInfo", assoc.getStatus().getAdditionalInfo());
            }
            desc.set("Status", statusNode);
        }
        if (assoc.getOverview() != null) {
            desc.set("Overview", associationOverviewToNode(assoc.getOverview()));
        }
        if (assoc.getCreatedDate() != null) {
            desc.put("Date", EpochSeconds.fromInstant(assoc.getCreatedDate()));
        }
        if (assoc.getLastExecutionDate() != null) {
            desc.put("LastExecutionDate", EpochSeconds.fromInstant(assoc.getLastExecutionDate()));
        }
        if (assoc.getLastSuccessfulExecutionDate() != null) {
            desc.put("LastSuccessfulExecutionDate", EpochSeconds.fromInstant(assoc.getLastSuccessfulExecutionDate()));
        }
        if (assoc.getLastUpdateAssociationDate() != null) {
            desc.put("LastUpdateAssociationDate", EpochSeconds.fromInstant(assoc.getLastUpdateAssociationDate()));
        }
        if (assoc.isApplyOnlyAtCronInterval()) {
            desc.put("ApplyOnlyAtCronInterval", true);
        }
        if (assoc.getComplianceSeverity() != null) {
            desc.put("ComplianceSeverity", assoc.getComplianceSeverity());
        }
        if (assoc.getMaxConcurrency() != null) {
            desc.put("MaxConcurrency", assoc.getMaxConcurrency());
        }
        if (assoc.getMaxErrors() != null) {
            desc.put("MaxErrors", assoc.getMaxErrors());
        }

        response.set("AssociationDescription", desc);
        return response;
    }

    private ObjectNode associationOverviewToNode(SsmAssociation.AssociationOverview overview) {
        ObjectNode overviewNode = objectMapper.createObjectNode();
        overviewNode.put("Status", overview.getStatus());
        overviewNode.put("DetailedStatus", overview.getDetailedStatus());
        if (overview.getAssociationStatusAggregatedCount() != null
                && !overview.getAssociationStatusAggregatedCount().isEmpty()) {
            ObjectNode countsNode = objectMapper.createObjectNode();
            overview.getAssociationStatusAggregatedCount().forEach(countsNode::put);
            overviewNode.set("AssociationStatusAggregatedCount", countsNode);
        }
        return overviewNode;
    }

    private Response handleDescribeMaintenanceWindows(JsonNode request, String region) {
        // Maintenance windows are not modeled: return an empty list.
        ObjectNode response = objectMapper.createObjectNode();
        response.set("WindowIdentities", objectMapper.createArrayNode());
        return Response.ok(response).build();
    }

    private static final BigDecimal LONG_MIN = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal LONG_MAX = BigDecimal.valueOf(Long.MAX_VALUE);

    private List<String> requireLabels(JsonNode request) {
        List<String> labels = optionalLabels(request);
        String violation = SsmService.labelListViolation(labels);
        if (violation != null) {
            throw SsmService.validationErrors(List.of(violation));
        }
        return labels;
    }

    /** The {@code Labels} member, or null when absent; a non-string member fails to deserialize, as on AWS. */
    private static List<String> optionalLabels(JsonNode request) {
        JsonNode labelsNode = request.path("Labels");
        if (labelsNode.isMissingNode() || labelsNode.isNull()) {
            return null;
        }
        List<String> labels = new ArrayList<>(labelsNode.size());
        for (JsonNode l : labelsNode) {
            if (l.isNull()) {
                labels.add(null);
            } else if (l.isString()) {
                labels.add(l.stringValue(null));
            } else {
                throw serializationException(l, "a String");
            }
        }
        return labels;
    }

    private static String optionalString(JsonNode request, String field) {
        return SsmJsonDeserialization.optionalString(request.path(field));
    }

    /** AWS truncates a fractional number and clamps one outside the range of a long. */
    private static Long optionalLong(JsonNode request, String field) {
        JsonNode node = request.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isNumber()) {
            throw serializationException(node, "a Long");
        }
        return JsonNodes.decimalValue(node).max(LONG_MIN).min(LONG_MAX).longValue();
    }

    private Response handleLabelParameterVersion(JsonNode request, String region) {
        String name = normalizeParameterName(JsonNodes.asText(request.path("Name")), region);
        Long parameterVersion = request.hasNonNull("ParameterVersion")
                ? JsonNodes.asLong(request.path("ParameterVersion"), 0L)
                : null;
        List<String> labels = requireLabels(request);

        SsmService.LabelParameterVersionResult result = ssmService.labelParameterVersion(
                name, parameterVersion, labels, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode invalidArray = objectMapper.createArrayNode();
        result.invalidLabels().forEach(invalidArray::add);
        response.set("InvalidLabels", invalidArray);
        response.put("ParameterVersion", result.parameterVersion());
        return Response.ok(response).build();
    }

    private Response handleUnlabelParameterVersion(JsonNode request, String region) {
        String name = optionalString(request, "Name");
        Long parameterVersion = optionalLong(request, "ParameterVersion");
        List<String> labels = optionalLabels(request);

        List<String> violations = new ArrayList<>();
        if (name == null) {
            violations.add(SmithyValidationErrors.notNull("name"));
        } else if (name.isEmpty()) {
            violations.add("Value '' at 'name' failed to satisfy constraint: Member must have length greater than or equal to 1");
        }
        if (parameterVersion == null) {
            violations.add(SmithyValidationErrors.notNull("parameterVersion"));
        }
        String labelViolation = SsmService.labelListViolation(labels);
        if (labelViolation != null) {
            violations.add(labelViolation);
        }
        if (!violations.isEmpty()) {
            throw SsmService.validationErrors(violations);
        }

        SsmService.UnlabelParameterVersionResult result = ssmService.unlabelParameterVersion(
                name, parameterVersion, labels, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode removedArray = objectMapper.createArrayNode();
        result.removedLabels().forEach(removedArray::add);
        response.set("RemovedLabels", removedArray);
        ArrayNode invalidArray = objectMapper.createArrayNode();
        result.invalidLabels().forEach(invalidArray::add);
        response.set("InvalidLabels", invalidArray);
        return Response.ok(response).build();
    }

    private Response handleAddTagsToResource(JsonNode request, String region) {
        if (request.path("ResourceType").asText().equals("PatchBaseline")) {
            return Response.ok(patchBaselines.resourceTags("AddTagsToResource", request, region)).build();
        }
        requireTaggedResourceType(request);
        ssmService.addTagsToResource(JsonNodes.asText(request.path("ResourceType")), JsonNodes.asText(request.path("ResourceId")),
                requestTags(request), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTagsForResource(JsonNode request, String region) {
        if (request.path("ResourceType").asText().equals("PatchBaseline")) {
            return Response.ok(patchBaselines.resourceTags("ListTagsForResource", request, region)).build();
        }
        requireTaggedResourceType(request);
        Map<String, String> tags = ssmService.listTagsForResource(JsonNodes.asText(request.path("ResourceType")),
                JsonNodes.asText(request.path("ResourceId")), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("TagList", tagList(tags));
        return Response.ok(response).build();
    }

    private Response handleRemoveTagsFromResource(JsonNode request, String region) {
        if (request.path("ResourceType").asText().equals("PatchBaseline")) {
            return Response.ok(patchBaselines.resourceTags("RemoveTagsFromResource", request, region)).build();
        }
        requireTaggedResourceType(request);
        List<String> tagKeys = new ArrayList<>();
        request.path("TagKeys").forEach(k -> tagKeys.add(JsonNodes.asText(k)));
        ssmService.removeTagsFromResource(JsonNodes.asText(request.path("ResourceType")), JsonNodes.asText(request.path("ResourceId")),
                tagKeys, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    /** A request's {@code Tags} list as a map; empty when it has none. */
    private static Map<String, String> requestTags(JsonNode request) {
        Map<String, String> tags = new LinkedHashMap<>();
        request.path("Tags").forEach(t -> tags.put(JsonNodes.asText(t.path("Key")), JsonNodes.asText(t.path("Value"))));
        return tags;
    }

    private ArrayNode tagList(Map<String, String> tags) {
        ArrayNode list = objectMapper.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        return list;
    }

    /**
     * Refuses a tagging request whose {@code ResourceType} is missing, outside the model's enum, or a type whose tags
     * this service does not keep, so the request acts on the type IAM checked.
     */
    private static void requireTaggedResourceType(JsonNode request) {
        JsonNode resourceType = request.path("ResourceType");
        if (!resourceType.isString()) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull("resourceType"));
        }
        if (!RESOURCE_TYPES_FOR_TAGGING.contains(JsonNodes.asText(resourceType))) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notInEnum(JsonNodes.asText(resourceType),
                    "resourceType", RESOURCE_TYPES_FOR_TAGGING));
        }
        if (!TAGGED_RESOURCE_TYPES.contains(JsonNodes.asText(resourceType))) {
            throw new AwsException("InvalidResourceType", "The resource type isn't valid.", 400);
        }
    }

    private static final List<String> RESOURCE_TYPES_FOR_TAGGING = List.of("Document", "ManagedInstance",
            "MaintenanceWindow", "Parameter", "PatchBaseline", "OpsItem", "OpsMetadata", "Automation", "Association",
            "CloudConnector");
    private static final Set<String> TAGGED_RESOURCE_TYPES = Set.of("Parameter", "Document", "Association");

    private static final int GET_RESOURCE_POLICIES_MAX_RESULTS = 50;
    private static final String GET_RESOURCE_POLICIES_TOKEN = "GetResourcePolicies:";
    private static final String POLICY_PATTERN = "^(?!\\s*$).+";

    private Response handlePutResourcePolicy(JsonNode request, String region) {
        String resourceArn = optionalString(request, "ResourceArn");
        String policy = optionalString(request, "Policy");
        List<String> violations = new ArrayList<>();
        addResourceArnViolation(violations, resourceArn);
        if (policy == null) {
            violations.add(SmithyValidationErrors.notNull("policy"));
        } else if (policy.isBlank()) {
            violations.add(SmithyValidationErrors.pattern("policy", policy, POLICY_PATTERN));
        }
        if (!violations.isEmpty()) {
            throw SsmService.validationErrors(violations);
        }

        ParameterResourcePolicy stored = ssmService.putResourcePolicy(resourceArn, policy,
                optionalText(request, "PolicyId"), optionalText(request, "PolicyHash"), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("PolicyId", stored.policyId());
        response.put("PolicyHash", stored.policyHash());
        return Response.ok(response).build();
    }

    private Response handleGetResourcePolicies(JsonNode request, String region) {
        String resourceArn = optionalString(request, "ResourceArn");
        List<String> violations = new ArrayList<>();
        addResourceArnViolation(violations, resourceArn);
        if (!violations.isEmpty()) {
            throw SsmService.validationErrors(violations);
        }
        PageRequest pageRequest = pageRequest(request, GET_RESOURCE_POLICIES_MAX_RESULTS);

        PaginatedResult<ParameterResourcePolicy> page = page(pageRequest,
                ssmService.getResourcePolicies(resourceArn, region), ParameterResourcePolicy::policyId,
                GET_RESOURCE_POLICIES_MAX_RESULTS,
                GET_RESOURCE_POLICIES_TOKEN + ssmService.accountId() + ":" + region + ":" + resourceArn);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode policies = response.putArray("Policies");
        for (ParameterResourcePolicy p : page.items()) {
            policies.addObject()
                    .put("PolicyId", p.policyId())
                    .put("PolicyHash", p.policyHash())
                    .put("Policy", p.policy());
        }
        putNextToken(response, page);
        return Response.ok(response).build();
    }

    private Response handleDeleteResourcePolicy(JsonNode request, String region) {
        String resourceArn = optionalString(request, "ResourceArn");
        String policyId = optionalString(request, "PolicyId");
        String policyHash = optionalString(request, "PolicyHash");
        List<String> violations = new ArrayList<>();
        addResourceArnViolation(violations, resourceArn);
        if (policyId == null) {
            violations.add(SmithyValidationErrors.notNull("policyId"));
        }
        if (policyHash == null) {
            violations.add(SmithyValidationErrors.notNull("policyHash"));
        }
        if (!violations.isEmpty()) {
            throw SsmService.validationErrors(violations);
        }

        ssmService.deleteResourcePolicy(resourceArn, policyId, policyHash, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private static void addResourceArnViolation(List<String> violations, String resourceArn) {
        String violation = resourceArn == null
                ? SmithyValidationErrors.notNull("resourceArn")
                : SmithyValidationErrors.lengthOutOfRange("resourceArn", resourceArn, 20, 2048);
        if (violation != null) {
            violations.add(violation);
        }
    }

    /** A SecureString read without decryption answers the ciphertext PutParameter stored, as AWS does. */
    private static String undecryptedValue(String value, String encryptedValue) {
        return encryptedValue == null ? value : encryptedValue;
    }

    /** {@code p}'s value as {@code operation}'s request answers it ({@link #answeredValue}). */
    private String answeredValue(String operation, JsonNode request, SsmCaller caller, Parameter p,
                                 String region) {
        return answeredValue(operation, request, caller, SsmSecureStringReads.Stored.of(p).orElse(null),
                p.getValue(), p.getEncryptedValue(), region);
    }

    /**
     * The value {@code operation}'s request answers for one holding {@code value}, stored encrypted as
     * {@code encryptedValue}, and as {@code stored} where it is a SecureString, null where it is not: its ciphertext
     * where the request does not decrypt ({@link #undecryptedValue}), else its plaintext, a SecureString's as Parameter
     * Store gets it from KMS ({@link SsmSecureStringReads#plaintext}).
     */
    private String answeredValue(String operation, JsonNode request, SsmCaller caller,
                                 SsmSecureStringReads.Stored stored, String value, String encryptedValue,
                                 String region) {
        if (!JsonBooleanCoercion.checked(request.path("WithDecryption"))) {
            return undecryptedValue(value, encryptedValue);
        }
        return stored == null ? value : secureStrings.plaintext(operation, request, caller, stored, region);
    }

    /** {@code p} as a read answers it, with {@code value}, its plaintext or its ciphertext, where it has one. */
    private ObjectNode parameterToNode(Parameter p, String value) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Name", p.getName());
        if (value != null) {
            node.put("Value", value);
        }
        node.put("Type", p.getType());
        node.put("Version", p.getVersion());
        node.put("LastModifiedDate", EpochSeconds.fromInstant(p.getLastModifiedDate()));
        node.put("ARN", p.getArn());
        if (p.getDataType() != null) {
            node.put("DataType", p.getDataType());
        }
        if (p.getSelector() != null) {
            node.put("Selector", p.getSelector());
        }
        if (p.getSourceResult() != null) {
            node.put("SourceResult", p.getSourceResult());
        }
        return node;
    }

    // ── Service settings ───────────────────────────────────────────────────

    /**
     * Reads the required {@code SettingId} member shared by Get/Update/ResetServiceSetting.
     * Botocore requires it on all three operations; an absent or blank value is a missing
     * required member (ValidationException), not an unknown setting (ServiceSettingNotFound) —
     * the same distinction the document operations draw between a missing {@code Name} and one
     * that does not resolve.
     */
    private String requireSettingId(JsonNode request) {
        String settingId = JsonNodes.asText(request.path("SettingId"));
        if (settingId == null || settingId.isBlank()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("settingId"));
        }
        return settingId;
    }

    /**
     * Reads the required {@code SettingValue} member of UpdateServiceSetting. Botocore models
     * {@code ServiceSettingValue} as a string with {@code min: 1, max: 4096}; an absent or blank
     * value silently stores an empty customized setting rather than failing, and an oversized one
     * would sit in the store forever since GetServiceSetting just echoes it back.
     */
    private static final int MAX_SETTING_VALUE_LENGTH = 4096;

    private String requireSettingValue(JsonNode request) {
        JsonNode valueNode = request.path("SettingValue");
        String settingValue = JsonNodes.asText(valueNode);
        if (!valueNode.isString() || settingValue.isEmpty()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("settingValue"));
        }
        if (settingValue.length() > MAX_SETTING_VALUE_LENGTH) {
            throw SmithyValidationErrors.validationException(
                    "Value at 'settingValue' failed to satisfy "
                            + "constraint: Member must have length less than or equal to "
                            + MAX_SETTING_VALUE_LENGTH);
        }
        return settingValue;
    }

    private Response handleGetServiceSetting(JsonNode request, String region) {
        String settingId = requireSettingId(request);
        ServiceSetting setting = ssmService.getServiceSetting(settingId, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("ServiceSetting", serviceSettingToNode(setting));
        return Response.ok(response).build();
    }

    private Response handleUpdateServiceSetting(JsonNode request, String region) {
        String settingId = requireSettingId(request);
        String settingValue = requireSettingValue(request);
        ssmService.updateServiceSetting(settingId, settingValue, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleResetServiceSetting(JsonNode request, String region) {
        String settingId = requireSettingId(request);
        ServiceSetting setting = ssmService.resetServiceSetting(settingId, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("ServiceSetting", serviceSettingToNode(setting));
        return Response.ok(response).build();
    }

    private ObjectNode serviceSettingToNode(ServiceSetting s) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("SettingId", s.getSettingId());
        node.put("SettingValue", s.getSettingValue());
        node.put("LastModifiedDate", EpochSeconds.fromInstant(s.getLastModifiedDate()));
        node.put("LastModifiedUser", s.getLastModifiedUser());
        node.put("ARN", s.getArn());
        node.put("Status", s.getStatus());
        return node;
    }

    // ── Agent registration ─────────────────────────────────────────────────

    private Response handleUpdateInstanceInformation(JsonNode request, String region) {
        if (iamEnforcementFilter.enforces()) {
            // Under enforcement a heartbeat reports only a node its caller can be shown to be.
            ec2Registrations.requireOwnHeartbeat(request, region);
        }
        commandService.updateInstanceInformation(request, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    // ── Run Command public API ─────────────────────────────────────────────

    private Response handleSendCommand(JsonNode request, String region) {
        if (iamEnforcementFilter.enforces()) {
            requireNodeIds(request.path("InstanceIds"));
        }
        Command command = commandService.sendCommand(request, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Command", commandToNode(command));
        return Response.ok(response).build();
    }

    /**
     * Refuses {@code instanceIds} as AWS does when one of them is neither an EC2 instance's ID nor a managed node's.
     * Only those two forms name a node that IAM checks. Without enforcement, a node may be registered under any ID.
     */
    private static void requireNodeIds(JsonNode instanceIds) {
        List<String> ids = new ArrayList<>();
        instanceIds.forEach(id -> ids.add(JsonNodes.asText(id)));
        if (!ids.stream().allMatch(id -> SsmInstanceInformationFilters.INSTANCE_ID_PATTERN.matcher(id).matches())) {
            List<String> rules = new ArrayList<>(SmithyValidationErrors.constraintSet(
                    10, 20, SsmInstanceInformationFilters.INSTANCE_ID_PATTERN.pattern(), null));
            rules.add("Member must not be null");
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.Violations.QUOTED.constraint(
                    "instanceIds", ids.toString(), "Member must satisfy constraint: " + rules));
        }
    }

    private Response handleGetCommandInvocation(JsonNode request, String region) {
        String commandId = JsonNodes.asText(request.path("CommandId"));
        String instanceId = JsonNodes.asText(request.path("InstanceId"));
        CommandInvocation inv = commandService.getCommandInvocation(commandId, instanceId, region);
        String pluginName = request.has("PluginName") ? request.path("PluginName").asText() : null;
        return Response.ok(invocationToDetailNode(inv, pluginName)).build();
    }

    private Response handleListCommands(JsonNode request, String region) {
        String commandId = request.hasNonNull("CommandId") ? JsonNodes.asText(request.path("CommandId")) : null;
        String instanceId = request.hasNonNull("InstanceId") ? JsonNodes.asText(request.path("InstanceId")) : null;
        List<Command> commands = commandService.listCommands(commandId, instanceId,
                SsmCommandFilters.parse(request, true), region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode commandsArray = objectMapper.createArrayNode();
        for (Command c : commands) {
            commandsArray.add(commandToNode(c));
        }
        response.set("Commands", commandsArray);
        return Response.ok(response).build();
    }

    private Response handleListCommandInvocations(JsonNode request, String region) {
        String commandId = request.hasNonNull("CommandId") ? JsonNodes.asText(request.path("CommandId")) : null;
        String instanceId = request.hasNonNull("InstanceId") ? JsonNodes.asText(request.path("InstanceId")) : null;
        List<CommandInvocation> invocations = commandService.listCommandInvocations(commandId, instanceId,
                SsmCommandFilters.parse(request, false), region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode invArray = objectMapper.createArrayNode();
        for (CommandInvocation inv : invocations) {
            ObjectNode node = invocationToNode(inv);
            if (JsonBooleanCoercion.checked(request.path("Details"))) {
                synchronized (inv) {
                    ArrayNode plugins = node.putArray("CommandPlugins");
                    inv.getPluginResults().forEach((name, plugin) -> {
                        ObjectNode detail = plugins.addObject().put("Name", name)
                                .put("Status", SsmCommandService.toInvocationStatus(plugin.path("status").asText("Pending")))
                                .put("ResponseCode", plugin.path("code").asInt(plugin.path("returnCode").asInt(-1)));
                        detail.put("StatusDetails", plugin.path("statusDetails").asText(detail.path("Status").asText()));
                        putOutputUrls(detail, plugin, inv.getRegion());
                        detail.put("Output", SsmCommandService.truncateOutput(
                                plugin.path("output").asText(plugin.path("standardOutput").asText("")),
                                SsmCommandService.MAX_STDOUT_CHARS));
                    });
                }
            }
            invArray.add(node);
        }
        response.set("CommandInvocations", invArray);
        return Response.ok(response).build();
    }

    private Response handleCancelCommand(JsonNode request, String region) {
        String commandId = JsonNodes.asText(request.path("CommandId"));
        List<String> instanceIds = new ArrayList<>();
        request.path("InstanceIds").forEach(n -> instanceIds.add(JsonNodes.asText(n)));
        commandService.cancelCommand(commandId, instanceIds, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDescribeInstanceInformation(JsonNode request, String region) {
        PaginatedResult<InstanceInformation> page = managedNodeDiscovery.describe(request, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode list = objectMapper.createArrayNode();
        for (InstanceInformation info : page.items()) {
            list.add(instanceInfoToNode(info));
        }
        response.set("InstanceInformationList", list);
        putNextToken(response, page);
        return Response.ok(response).build();
    }


    // ── Serialisation helpers ──────────────────────────────────────────────

    private ObjectNode commandToNode(Command c) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("CommandId", c.getCommandId());
        node.put("DocumentName", c.getDocumentName());
        if (c.getDocumentVersion() != null) node.put("DocumentVersion", c.getDocumentVersion());
        if (c.getComment() != null) node.put("Comment", c.getComment());
        if (c.getRequestedDateTime() != null) node.put("RequestedDateTime", EpochSeconds.fromInstant(c.getRequestedDateTime()));
        if (c.getExpiresAfter() != null) node.put("ExpiresAfter", EpochSeconds.fromInstant(c.getExpiresAfter()));
        // c is the same live, shared Command object SsmCommandService's writers (updateCommandStatus,
        // cancelCommand) synchronize on before touching Status/StatusDetails together. Reading the
        // pair here without the same lock would let this read straddle a concurrent writer's update -
        // one field read before it, the other after - producing a Status/StatusDetails combination
        // that was never actually true at any single instant.
        synchronized (c) {
            node.put("Status", c.getStatus());
            node.put("StatusDetails", c.getStatusDetails());
        }
        node.put("TargetCount", c.getTargetCount());
        node.put("CompletedCount", c.getCompletedCount());
        node.put("ErrorCount", c.getErrorCount());
        node.put("DeliveryTimedOutCount", c.getDeliveryTimedOutCount());
        node.put("TimeoutSeconds", c.getTimeoutSeconds());
        if (c.getInstanceIds() != null) {
            ArrayNode ids = objectMapper.createArrayNode();
            if (c.getTargets() == null) {
                c.getInstanceIds().forEach(ids::add);
            }
            node.set("InstanceIds", ids);
        }
        if (c.getTargets() != null) {
            node.set("Targets", targetsToArray(c.getTargets()));
        }
        if (c.getParameters() != null) {
            ObjectNode params = objectMapper.createObjectNode();
            c.getParameters().forEach((k, v) -> {
                ArrayNode arr = objectMapper.createArrayNode();
                v.forEach(arr::add);
                params.set(k, arr);
            });
            node.set("Parameters", params);
        }
        return node;
    }

    private ObjectNode invocationToNode(CommandInvocation inv) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("CommandId", inv.getCommandId());
        node.put("InstanceId", inv.getInstanceId());
        if (inv.getComment() != null) node.put("Comment", inv.getComment());
        node.put("DocumentName", inv.getDocumentName());
        if (inv.getDocumentVersion() != null) node.put("DocumentVersion", inv.getDocumentVersion());
        if (inv.getRequestedDateTime() != null) node.put("RequestedDateTime", EpochSeconds.fromInstant(inv.getRequestedDateTime()));
        // Same reasoning as commandToNode: inv is the same live, shared CommandInvocation object its
        // writers (cancelCommand, direct/agent completion, timeout sweeps) now synchronize on.
        synchronized (inv) {
            node.put("Status", inv.getStatus());
            node.put("StatusDetails", inv.getStatusDetails());
            // "For an invocation, StandardOutputUrl is populated if there is just one plugin defined for the command."
            putOutputUrls(node, inv.getPluginResults().size() == 1
                    ? inv.getPluginResults().values().iterator().next() : MissingNode.getInstance(), inv.getRegion());
        }
        return node;
    }

    /**
     * Names the objects in S3 that the agent wrote a step's output to, by what its reply says: a folder for the action
     * and in it one for the step. Empty for a command without a bucket, as on AWS, and until the agent has replied.
     */
    private static void putOutputUrls(ObjectNode node, JsonNode plugin, String region) {
        String bucket = plugin.path("outputS3BucketName").asText("");
        String step = plugin.path("stepName").asText("");
        // A step of a document of schema 1.2 has no name.
        String folder = bucket.isEmpty() ? "" : "https://" + AwsEndpoints.host("s3", region) + "/" + bucket + "/"
                + plugin.path("outputS3KeyPrefix").asText("") + "/"
                + (step.isEmpty() ? "0." + plugin.path("name").asText("").replace(":", "") : step) + "/";
        node.put("StandardOutputUrl", folder.isEmpty() ? "" : folder + "stdout");
        node.put("StandardErrorUrl", folder.isEmpty() ? "" : folder + "stderr");
    }

    private ObjectNode invocationToDetailNode(CommandInvocation inv, String requestedPlugin) {
        synchronized (inv) {
            Map<String, JsonNode> plugins = inv.getPluginResults();
            if ((requestedPlugin == null && plugins.size() > 1)
                    || (requestedPlugin != null && !plugins.containsKey(requestedPlugin))) {
                throw new AwsException("InvalidPluginName", "Specify a step name from the command document.", 400);
            }
            String selected = requestedPlugin != null ? requestedPlugin
                    : plugins.isEmpty() ? null : plugins.keySet().iterator().next();
            ObjectNode node = invocationToNode(inv);
            node.put("StandardOutputContent", inv.getStandardOutputContent() != null ? inv.getStandardOutputContent() : "");
            node.put("StandardErrorContent", inv.getStandardErrorContent() != null ? inv.getStandardErrorContent() : "");
            node.put("ResponseCode", inv.getResponseCode());
            if (inv.getExecutionStartDateTime() != null) {
                node.put("ExecutionStartDateTime", inv.getExecutionStartDateTime().toString());
            }
            if (inv.getExecutionEndDateTime() != null) {
                node.put("ExecutionEndDateTime", inv.getExecutionEndDateTime().toString());
            }
            if (selected != null) {
                node.put("PluginName", selected);
                JsonNode plugin = plugins.get(selected);
                putOutputUrls(node, plugin, inv.getRegion());
                if (!inv.isDirectExecution() || !"Pending".equals(plugin.path("status").asText("Pending"))) {
                    String status = SsmCommandService.toInvocationStatus(plugin.path("status").asText("Pending"));
                    if ("Pending".equals(status) && plugins.size() == 1
                            && ("InProgress".equals(inv.getStatus()) || "Cancelling".equals(inv.getStatus()))) {
                        status = inv.getStatus();
                    }
                    node.put("Status", status).put("StatusDetails",
                            plugin.path("statusDetails").asText(SsmCommandService.statusDetails(status)));
                    node.put("StandardOutputContent", SsmCommandService.truncateOutput(
                            plugin.path("standardOutput").asText(plugin.path("output").asText("")),
                            SsmCommandService.MAX_STDOUT_CHARS));
                    node.put("StandardErrorContent", SsmCommandService.truncateOutput(
                            plugin.path("standardError").asText(""), SsmCommandService.MAX_STDERR_CHARS));
                    node.put("ResponseCode", plugin.path("code").asInt(plugin.path("returnCode").asInt(-1)));
                    node.remove("ExecutionStartDateTime");
                    node.remove("ExecutionEndDateTime");
                    if (plugin.path("startDateTime").isTextual()) {
                        node.put("ExecutionStartDateTime", plugin.path("startDateTime").asText());
                    }
                    if (plugin.path("endDateTime").isTextual()) {
                        node.put("ExecutionEndDateTime", plugin.path("endDateTime").asText());
                    }
                }
            }
            return node;
        }
    }

    private ObjectNode instanceInfoToNode(InstanceInformation info) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("InstanceId", info.getInstanceId());
        node.put("PingStatus", commandService.pingStatus(info));
        node.put("AgentVersion", info.getAgentVersion());
        if (info.getPlatformType() != null) node.put("PlatformType", info.getPlatformType());
        if (info.getPlatformName() != null) node.put("PlatformName", info.getPlatformName());
        if (info.getPlatformVersion() != null) node.put("PlatformVersion", info.getPlatformVersion());
        if (info.getIpAddress() != null) node.put("IPAddress", info.getIpAddress());
        if (info.getComputerName() != null) node.put("ComputerName", info.getComputerName());
        node.put("ResourceType", info.getResourceType());
        if (info.getLastPingDateTime() != null) node.put("LastPingDateTime", EpochSeconds.fromInstant(info.getLastPingDateTime()));
        if (info.getRegistrationDate() != null) node.put("RegistrationDate", EpochSeconds.fromInstant(info.getRegistrationDate()));
        if (info.getAssociationStatus() != null) {
            node.put("AssociationStatus", info.getAssociationStatus());
        }
        if (info.getLastAssociationExecutionDate() != null) {
            node.put("LastAssociationExecutionDate", EpochSeconds.fromInstant(info.getLastAssociationExecutionDate()));
        }
        if (info.getLastSuccessfulAssociationExecutionDate() != null) {
            node.put("LastSuccessfulAssociationExecutionDate",
                    EpochSeconds.fromInstant(info.getLastSuccessfulAssociationExecutionDate()));
        }
        if (info.getAssociationOverview() != null && !info.getAssociationOverview().isEmpty()) {
            ObjectNode overviewNode = objectMapper.createObjectNode();
            overviewNode.put("DetailedStatus", info.getAssociationStatus());
            ObjectNode countsNode = objectMapper.createObjectNode();
            info.getAssociationOverview().forEach(countsNode::put);
            overviewNode.set("InstanceAssociationStatusAggregatedCount", countsNode);
            node.set("AssociationOverview", overviewNode);
        }
        return node;
    }

    private Response handleDescribeDocument(JsonNode request, String region) {
        String name = requireDocumentNameOrArn(request);
        String version = optionalText(request, "DocumentVersion");
        SsmDocument document = ssmService.readableDocument(name, version, region);
        String effectiveVersion = SsmService.resolveDocumentVersion(document, version);

        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode documentNode = objectMapper.createObjectNode();
        documentNode.put("Name", document.getName());
        documentNode.put("DocumentType", document.getDocumentType());
        documentNode.put("Owner", document.getOwner());
        if ("Session".equals(document.getDocumentType()) || BuiltinAwsDocuments.contains(document.getName())) {
            documentNode.put("SchemaVersion", document.getSchemaVersion());
        }
        documentNode.put("DefaultVersion", String.valueOf(document.getDocumentVersion()));
        documentNode.put("DocumentVersion", effectiveVersion);
        documentNode.put("Content", document.getContentForVersion(effectiveVersion));
        documentNode.put("Status", document.getStatus());
        documentNode.put("DefaultVersion", String.valueOf(document.getDefaultVersion()));
        if (ssmService.readsLatestVersion(name, region)) {
            documentNode.put("LatestVersion", String.valueOf(document.getDocumentVersion()));
        }
        ArrayNode tags = documentNode.putArray("Tags");
        document.getTags().forEach((key, value) -> tags.addObject().put("Key", key).put("Value", value));
        if (document.getCreatedDate() != null) {
            documentNode.put("CreatedDate", EpochSeconds.fromInstant(document.getCreatedDate()));
        }
        documentNode.set("Tags", tagList(document.getTags()));
        response.set("Document", documentNode);
        return Response.ok(response).build();
    }

    private Response handleDeleteDocument(JsonNode request, String region) {
        String name = requireDocumentName(request);
        JsonNode version = request.path("DocumentVersion");
        JsonNode versionName = request.path("VersionName");
        if (!versionName.isMissingNode() && !versionName.isNull()) {
            // Floci keeps no version names, so no version has the one given, and the document stays as it is.
            ssmService.getDocument(name, region);
            throw SsmService.missingDocumentVersion(name, JsonNodes.asText(versionName));
        }
        if (version.isMissingNode() || version.isNull()) {
            ssmService.deleteDocument(name, region);
            return Response.ok(objectMapper.createObjectNode()).build();
        }
        String requested = JsonNodes.asText(version);
        if (!DOCUMENT_VERSION.matcher(requested).matches()) {
            throw SmithyValidationErrors.validationException("Value at 'documentVersion' failed to satisfy "
                    + "constraint: Member must satisfy regular expression pattern: " + DOCUMENT_VERSION.pattern());
        }
        ssmService.deleteDocumentVersion(name, requested, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }
}
