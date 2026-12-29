package io.floci.aws.services.appconfig;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RequiredMembers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.appconfig.AppConfigDataService.LegacyConfiguration;
import io.floci.aws.services.appconfig.model.Application;
import io.floci.aws.services.appconfig.model.ConfigurationProfile;
import io.floci.aws.services.appconfig.model.Deployment;
import io.floci.aws.services.appconfig.model.DeploymentStrategy;
import io.floci.aws.services.appconfig.model.Environment;
import io.floci.aws.services.appconfig.model.HostedConfigurationVersion;
import io.floci.aws.services.appconfig.model.HostedConfigurationVersionSummary;
import io.floci.aws.services.appconfig.model.Validator;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Stream;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class AppConfigController {
    private static final String STORED_TAGS_MEMBER = "tags";
    private static final int APPLICATION_ID_MAX = 64;
    private static final int ENVIRONMENT_ID_MAX = 64;
    private static final int PROFILE_ID_MAX = 128;
    private static final RequiredMembers REQUIRED = new RequiredMembers("appconfig", "BadRequestException",
            SmithyValidationErrors.Violations.QUOTED, false);

    private static final String DELETION_PROTECTION_CHECK_HEADER = "x-amzn-deletion-protection-check";

    private final AppConfigService service;
    private final AppConfigDataService dataService;
    private final ObjectMapper objectMapper;
    private final AppConfigRequestTargets targets;

    @Inject
    public AppConfigController(AppConfigService service, AppConfigDataService dataService,
                               ObjectMapper objectMapper, AppConfigRequestTargets targets) {
        this.service = service;
        this.dataService = dataService;
        this.objectMapper = objectMapper;
        this.targets = targets;
    }

    // ──────────────────────────── Application ────────────────────────────

    @POST
    @Path("/applications")
    public Response createApplication(String body) throws IOException {
        Map<String, Object> request = JsonNodes.members(objectMapper, body);
        REQUIRED.check("CreateApplication", member -> request.get(member) != null);
        Application app = service.createApplication(request);
        return Response.status(201).entity(resourceResponse(app)).build();
    }

    @GET
    @Path("/applications/{id}")
    public Response getApplication(@PathParam("id") String id) {
        requireApplicationIdLength(id);
        return Response.ok(resourceResponse(service.getApplicationPinned(id, targets))).build();
    }

    @PATCH
    @Path("/applications/{id}")
    public Response updateApplication(@PathParam("id") String id, String body) throws IOException {
        requireApplicationIdLength(id);
        Map<String, Object> request = JsonNodes.members(objectMapper, body);
        return Response.ok(resourceResponse(service.updateApplicationPinned(id, request, targets))).build();
    }

    @GET
    @Path("/applications")
    public Response listApplications(@QueryParam("max_results") String maxResults,
                                     @QueryParam("next_token") String nextToken,
                                     @Context UriInfo uriInfo) {
        PaginatedResult<Application> page = service.listApplicationsPage(
                Pagination.parseMaxResults(maxResults, "BadRequestException"), rawNextToken(nextToken, uriInfo));
        return listResponse(page.items().stream().map(this::resourceResponse).toList(), page.nextToken());
    }

    @DELETE
    @Path("/applications/{id}")
    public Response deleteApplication(@PathParam("id") String id) {
        requireApplicationIdLength(id);
        service.deleteApplicationPinned(id, targets);
        return Response.noContent().build();
    }

    // ──────────────────────────── Environment ────────────────────────────

    @POST
    @Path("/applications/{appId}/environments")
    public Response createEnvironment(@PathParam("appId") String appId, String body) throws IOException {
        requireApplicationIdLength(appId);
        Map<String, Object> request = JsonNodes.members(objectMapper, body);
        Environment env = service.createEnvironmentPinned(appId, request, targets);
        return Response.status(201).entity(resourceResponse(env)).build();
    }

    @GET
    @Path("/applications/{appId}/environments/{envId}")
    public Response getEnvironment(@PathParam("appId") String appId, @PathParam("envId") String envId) {
        requireEnvironmentIdLengths(appId, envId);
        return Response.ok(resourceResponse(namingEnvironment(appId, envId,
                () -> targets.getEnvironment(appId, envId)))).build();
    }

    @DELETE
    @Path("/applications/{appId}/environments/{envId}")
    public Response deleteEnvironment(@PathParam("appId") String appId, @PathParam("envId") String envId,
                                      @HeaderParam(DELETION_PROTECTION_CHECK_HEADER) String protectionCheck) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("EnvironmentId", envId);
        request.put("ApplicationId", appId);
        checkDelete("DeleteEnvironment", request, protectionCheck);
        namingEnvironment(appId, envId, () -> targets.environment(appId, envId));
        service.deleteEnvironmentPinned(appId, envId, protectionCheck, targets);
        return Response.noContent().build();
    }

    @GET
    @Path("/applications/{appId}/environments")
    public Response listEnvironments(@PathParam("appId") String appId,
                                     @QueryParam("max_results") String maxResults,
                                     @QueryParam("next_token") String nextToken,
                                     @Context UriInfo uriInfo) {
        requireApplicationIdLength(appId);
        PaginatedResult<Environment> page = service.listEnvironmentsPagePinned(appId,
                parseListMaxResults(maxResults, uriInfo), rawNextToken(nextToken, uriInfo), targets);
        return listResponse(page.items().stream().map(this::resourceResponse).toList(), page.nextToken());
    }

    @PATCH
    @Path("/applications/{appId}/environments/{envId}")
    public Response updateEnvironment(@PathParam("appId") String appId, @PathParam("envId") String envId,
                                      String body) {
        ObjectNode checked = requestObject(body);
        checked.put("ApplicationId", appId);
        checked.put("EnvironmentId", envId);
        AppConfigRequestShapes.check("UpdateEnvironment", checked);
        Map<String, Object> request = JsonNodes.members(objectMapper, checked);
        return Response.ok(resourceResponse(namingEnvironment(appId, envId,
                () -> service.updateEnvironmentPinned(appId, envId, request, targets)))).build();
    }

    // ──────────────────────────── Configuration Profile ────────────────────────────

    @POST
    @Path("/applications/{appId}/configurationprofiles")
    public Response createConfigurationProfile(@PathParam("appId") String appId, String body) {
        ObjectNode checked = requestObject(body);
        checked.put("ApplicationId", appId);
        AppConfigRequestShapes.check("CreateConfigurationProfile", checked);
        Map<String, Object> request = JsonNodes.members(objectMapper, checked);
        ConfigurationProfile profile = service.createConfigurationProfilePinned(appId, request, targets);
        return Response.status(201).entity(resourceResponse(profile)).build();
    }

    @GET
    @Path("/applications/{appId}/configurationprofiles/{profileId}")
    public Response getConfigurationProfile(@PathParam("appId") String appId, @PathParam("profileId") String profileId) {
        requireProfileIdLengths(appId, profileId);
        ConfigurationProfile profile = namingProfile(appId, profileId,
                () -> service.getConfigurationProfilePinned(appId, profileId, targets));
        ObjectNode response = resourceResponse(profile);
        if ("".equals(profile.getDescription())) {
            response.remove("Description");
        }
        return Response.ok(response).build();
    }

    @PATCH
    @Path("/applications/{appId}/configurationprofiles/{profileId}")
    public Response updateConfigurationProfile(@PathParam("appId") String appId,
                                               @PathParam("profileId") String profileId, String body) {
        ObjectNode checked = requestObject(body);
        checked.put("ConfigurationProfileId", profileId);
        checked.put("ApplicationId", appId);
        AppConfigRequestShapes.check("UpdateConfigurationProfile", checked);
        Map<String, Object> request = JsonNodes.members(objectMapper, checked);
        return Response.ok(resourceResponse(namingProfile(appId, profileId,
                () -> service.updateConfigurationProfilePinned(appId, profileId, request, targets)))).build();
    }

    @POST
    @Path("/applications/{appId}/configurationprofiles/{profileId}/validators")
    @Consumes(MediaType.WILDCARD)
    public Response validateConfiguration(@PathParam("appId") String appId,
                                          @PathParam("profileId") String profileId,
                                          @QueryParam("configuration_version") String version) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("ConfigurationProfileId", profileId);
        request.put("ApplicationId", appId);
        if (version != null) {
            request.put("ConfigurationVersion", version);
        }
        AppConfigRequestShapes.check("ValidateConfiguration", request);
        AppConfigRequestTargets.ProfileTarget profile = namingProfile(appId, profileId,
                () -> targets.profile(appId, profileId));
        service.validateConfigurationById(profile.applicationId(), profile.profileId(), version);
        return Response.noContent().build();
    }

    @GET
    @Path("/applications/{appId}/configurationprofiles")
    public Response listConfigurationProfiles(@PathParam("appId") String appId,
                                              @QueryParam("max_results") String maxResults,
                                              @QueryParam("next_token") String nextToken,
                                              @Context UriInfo uriInfo) {
        requireApplicationIdLength(appId);
        PaginatedResult<ConfigurationProfile> page = service.listConfigurationProfilesPagePinned(appId,
                parseListMaxResults(maxResults, uriInfo), rawNextToken(nextToken, uriInfo), targets);
        return listResponse(page.items().stream().map(this::profileSummary).toList(), page.nextToken());
    }

    /** A profile as ListConfigurationProfiles answers it: the types of its validators, and none of its settings. */
    private ObjectNode profileSummary(ConfigurationProfile profile) {
        ObjectNode summary = resourceResponse(profile);
        summary.remove(List.of("Validators", "RetrievalRoleArn", "KmsKeyIdentifier", "KmsKeyArn"));
        if (profile.getValidators() != null) {
            ArrayNode types = summary.putArray("ValidatorTypes");
            profile.getValidators().stream().map(Validator::type).distinct().forEach(types::add);
        }
        return summary;
    }

    @DELETE
    @Path("/applications/{appId}/configurationprofiles/{profileId}")
    public Response deleteConfigurationProfile(@PathParam("appId") String appId,
                                               @PathParam("profileId") String profileId,
                                               @HeaderParam(DELETION_PROTECTION_CHECK_HEADER) String protectionCheck) {
        ObjectNode request = objectMapper.createObjectNode();
        request.put("ApplicationId", appId);
        request.put("ConfigurationProfileId", profileId);
        checkDelete("DeleteConfigurationProfile", request, protectionCheck);
        namingProfile(appId, profileId, () -> {
            service.deleteConfigurationProfilePinned(appId, profileId, protectionCheck, targets);
            return null;
        });
        return Response.noContent().build();
    }

    private static void checkDelete(String operation, ObjectNode request, String protectionCheck) {
        if (protectionCheck != null) {
            request.put("DeletionProtectionCheck", protectionCheck);
        }
        AppConfigRequestShapes.check(operation, request);
    }

    // ──────────────────────────── Account settings ────────────────────────────

    @GET
    @Path("/settings")
    public Response getAccountSettings() {
        return Response.ok(service.getAccountSettings()).build();
    }

    @PATCH
    @Path("/settings")
    public Response updateAccountSettings(String body) {
        ObjectNode request = requestObject(body);
        AppConfigRequestShapes.check("UpdateAccountSettings", request);
        return Response.ok(service.updateAccountSettings(request)).build();
    }

    // ──────────────────────────── Hosted Configuration Version ────────────────────────────

    @GET
    @Path("/applications/{appId}/configurationprofiles/{profileId}/hostedconfigurationversions")
    public Response listHostedConfigurationVersions(@PathParam("appId") String appId,
                                                    @PathParam("profileId") String profileId,
                                                    @QueryParam("max_results") String maxResults,
                                                    @QueryParam("next_token") String nextToken,
                                                    @Context UriInfo uriInfo) {
        requireProfileIdLengths(appId, profileId);
        AppConfigRequestTargets.ProfileTarget profile = namingProfile(appId, profileId,
                () -> targets.profile(appId, profileId));
        PaginatedResult<HostedConfigurationVersionSummary> page = service.listHostedConfigurationVersionsPageById(
                profile.applicationId(), profile.profileId(), parseListMaxResults(maxResults, uriInfo),
                rawNextToken(nextToken, uriInfo), uriInfo.getQueryParameters().getFirst("version_label"));
        return listResponse(page.items(), page.nextToken());
    }

    @POST
    @Path("/applications/{appId}/configurationprofiles/{profileId}/hostedconfigurationversions")
    @Consumes(MediaType.WILDCARD)
    public Response createHostedConfigurationVersion(@PathParam("appId") String appId,
                                                     @PathParam("profileId") String profileId,
                                                     @HeaderParam("Content-Type") String contentType,
                                                     @HeaderParam("Description") String description,
                                                     @Context HttpHeaders headers,
                                                     @Context UriInfo uriInfo,
                                                     byte[] content) {
        requireProfileIdLengths(appId, profileId);
        AppConfigRequestTargets.ProfileTarget profile = targets.profile(appId, profileId);
        HostedConfigurationVersion version = service.createHostedConfigurationVersionById(
                profile.applicationId(), profile.profileId(), content, contentType, description,
                headers.getHeaderString("VersionLabel"),
                parseLatestVersionNumber(headers.getHeaderString("Latest-Version-Number")), caller(headers, uriInfo));
        return versionResponse(version, 201);
    }

    /** Compatibility entry point for callers supplying only the concurrency header. */
    public Response createHostedConfigurationVersion(String appId, String profileId, String contentType,
                                                     String description, String latestVersionNumber, byte[] content) {
        HostedConfigurationVersion version = service.createHostedConfigurationVersion(
                appId, profileId, content, contentType, description, parseLatestVersionNumber(latestVersionNumber));
        return versionResponse(version, 201);
    }

    @GET
    @Path("/applications/{appId}/configurationprofiles/{profileId}/hostedconfigurationversions/{versionNumber}")
    public Response getHostedConfigurationVersion(@PathParam("appId") String appId,
                                                  @PathParam("profileId") String profileId,
                                                  @PathParam("versionNumber") int versionNumber,
                                                  @Context HttpHeaders headers, @Context UriInfo uriInfo) {
        requireProfileIdLengths(appId, profileId);
        AppConfigRequestTargets.ProfileTarget profile = naming(
                () -> service.hostedVersionNotFound(appId, profileId, versionNumber),
                () -> targets.profile(appId, profileId));
        HostedConfigurationVersion version = service.getHostedConfigurationVersionById(
                profile.applicationId(), profile.profileId(), versionNumber, caller(headers, uriInfo));
        return versionResponse(version, 200);
    }

    @DELETE
    @Path("/applications/{appId}/configurationprofiles/{profileId}/hostedconfigurationversions/{versionNumber}")
    public Response deleteHostedConfigurationVersion(@PathParam("appId") String appId,
                                                     @PathParam("profileId") String profileId,
                                                     @PathParam("versionNumber") int versionNumber) {
        requireProfileIdLengths(appId, profileId);
        AppConfigRequestTargets.ProfileTarget profile = naming(
                () -> service.hostedVersionNotFound(appId, profileId, versionNumber),
                () -> targets.profile(appId, profileId));
        service.deleteHostedConfigurationVersionById(profile.applicationId(), profile.profileId(), versionNumber);
        return Response.noContent().build();
    }

    private Response versionResponse(HostedConfigurationVersion v, int status) {
        Response.ResponseBuilder rb = Response.status(status).entity(v.getContent());
        rb.header("Application-Id", v.getApplicationId());
        rb.header("Configuration-Profile-Id", v.getConfigurationProfileId());
        rb.header("Version-Number", v.getVersionNumber());
        rb.header("Content-Type", v.getContentType());
        if (v.getDescription() != null) {
            rb.header("Description", v.getDescription());
        }
        if (v.getVersionLabel() != null) {
            rb.header("VersionLabel", v.getVersionLabel());
        }
        if (v.getKmsKeyArn() != null) {
            rb.header("KmsKeyArn", v.getKmsKeyArn());
        }
        return rb.build();
    }

    // ──────────────────────────── Deployment Strategy ────────────────────────────

    @POST
    @Path("/deploymentstrategies")
    public Response createDeploymentStrategy(String body) throws IOException {
        Map<String, Object> request = JsonNodes.members(objectMapper, body);
        REQUIRED.check("CreateDeploymentStrategy", member -> request.get(member) != null);
        DeploymentStrategy strategy = service.createDeploymentStrategy(request);
        return Response.status(201).entity(resourceResponse(strategy)).build();
    }

    @GET
    @Path("/deploymentstrategies/{id}")
    public Response getDeploymentStrategy(@PathParam("id") String id) {
        return Response.ok(resourceResponse(service.getDeploymentStrategy(id))).build();
    }

    @GET
    @Path("/deploymentstrategies")
    public Response listDeploymentStrategies(@QueryParam("max_results") String maxResults,
                                             @QueryParam("next_token") String nextToken,
                                             @Context UriInfo uriInfo) {
        PaginatedResult<DeploymentStrategy> page = service.listDeploymentStrategiesPage(
                parseListMaxResults(maxResults, uriInfo), rawNextToken(nextToken, uriInfo));
        return listResponse(page.items().stream().map(this::resourceResponse).toList(), page.nextToken());
    }

    @PATCH
    @Path("/deploymentstrategies/{id}")
    public Response updateDeploymentStrategy(@PathParam("id") String id, String body) {
        ObjectNode checked = requestObject(body);
        checked.put("DeploymentStrategyId", id);
        AppConfigRequestShapes.check("UpdateDeploymentStrategy", checked);
        return Response.ok(resourceResponse(service.updateDeploymentStrategy(id,
                JsonNodes.members(objectMapper, checked)))).build();
    }

    // AWS's own API model spells this path "deployementstrategies" (extra "e") - every other
    // deployment-strategy operation correctly uses "deploymentstrategies". Confirmed against the
    // real API reference (both the Request Syntax and Sample Request sections agree) and
    // reproduced against the real AWS SDK for Java v2, which sends the misspelled path literally -
    // matching that typo, not "fixing" it, is what real AWS wire-protocol compatibility means here.
    @DELETE
    @Path("/deployementstrategies/{id}")
    public Response deleteDeploymentStrategy(@PathParam("id") String id) {
        service.getDeploymentStrategy(id);
        service.deleteDeploymentStrategy(id);
        return Response.noContent().build();
    }

    // ──────────────────────────── Deployment ────────────────────────────

    @POST
    @Path("/applications/{appId}/environments/{envId}/deployments")
    public Response startDeployment(@PathParam("appId") String appId, @PathParam("envId") String envId,
                                    @Context HttpHeaders headers, @Context UriInfo uriInfo,
                                    String body) throws IOException {
        requireEnvironmentIdLengths(appId, envId);
        Map<String, Object> request = JsonNodes.members(objectMapper, body);
        Deployment deployment;
        if (request.get("ConfigurationProfileId") instanceof String profileIdentifier) {
            // The environment and the profile in the body, as IAM resolved them.
            AppConfigRequestTargets.EnvironmentTarget environment = targets.environment(appId, envId);
            AppConfigRequestTargets.ProfileTarget profile = targets.profile(appId, profileIdentifier);
            Map<String, Object> pinned = new HashMap<>(request);
            pinned.put("ConfigurationProfileId", profile.profileId());
            deployment = service.startDeploymentById(environment.applicationId(), environment.environmentId(), pinned,
                    caller(headers, uriInfo));
        } else {
            deployment = service.startDeployment(appId, envId, request, caller(headers, uriInfo));
        }
        return Response.status(201).entity(resourceResponse(deployment)).build();
    }

    @GET
    @Path("/applications/{appId}/environments/{envId}/deployments")
    public Response listDeployments(@PathParam("appId") String appId,
                                     @PathParam("envId") String envId,
                                     @QueryParam("max_results") String maxResults,
                                     @QueryParam("next_token") String nextToken) {
        requireEnvironmentIdLengths(appId, envId);
        AppConfigRequestTargets.EnvironmentTarget environment = namingEnvironment(appId, envId,
                () -> targets.environment(appId, envId));
        AppConfigService.DeploymentPage page = service.listDeploymentsById(environment.applicationId(),
                environment.environmentId(), Pagination.parseMaxResults(maxResults, "BadRequestException"), nextToken);
        return listResponse(page.items(), page.nextToken());
    }

    /** The request's JSON object; a request without a body changes nothing. */
    private ObjectNode requestObject(String body) {
        if (body == null || body.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            if (objectMapper.readTree(body) instanceof ObjectNode request) {
                return request;
            }
        } catch (JacksonException e) {
            throw new AwsException("BadRequestException", "The request body is not valid JSON.", 400);
        }
        throw new AwsException("BadRequestException", "The request body must be a JSON object.", 400);
    }

    /**
     * An application, environment or deployment as AWS answers it. The models of the first two carry the tags storage
     * keeps, which AWS returns only through ListTagsForResource, so the stored {@code tags} member is left out of the
     * answer, as a deployment's own record of its key is.
     */
    private ObjectNode resourceResponse(Object model) {
        ObjectNode node = objectMapper.valueToTree(model);
        node.remove(STORED_TAGS_MEMBER);
        node.remove(Deployment.DATA_KEY);
        return node;
    }

    private Response listResponse(List<?> items, String nextToken) {
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode itemArray = root.putArray("Items");
        items.forEach(item -> itemArray.add(resourceResponse(item)));
        if (nextToken != null) {
            root.put("NextToken", nextToken);
        }
        return Response.ok(root).build();
    }

    @GET
    @Path("/applications/{appId}/environments/{envId}/deployments/{deploymentNumber}")
    public Response getDeployment(@PathParam("appId") String appId, @PathParam("envId") String envId, @PathParam("deploymentNumber") int deploymentNumber) {
        requireEnvironmentIdLengths(appId, envId);
        AppConfigRequestTargets.EnvironmentTarget environment = deploymentEnvironment(appId, envId, deploymentNumber);
        return Response.ok(resourceResponse(service.getDeploymentById(environment.applicationId(),
                environment.environmentId(), deploymentNumber))).build();
    }

    @DELETE
    @Path("/applications/{appId}/environments/{envId}/deployments/{deploymentNumber}")
    public Response stopDeployment(@PathParam("appId") String appId, @PathParam("envId") String envId,
                                   @PathParam("deploymentNumber") int deploymentNumber,
                                   @HeaderParam("Allow-Revert") boolean allowRevert) {
        requireEnvironmentIdLengths(appId, envId);
        AppConfigRequestTargets.EnvironmentTarget environment = deploymentEnvironment(appId, envId, deploymentNumber);
        return Response.status(202).entity(resourceResponse(service.stopDeploymentById(environment.applicationId(),
                environment.environmentId(), deploymentNumber, allowRevert))).build();
    }

    /** Who a request to AWS KMS is made as: whoever signed the one being served. */
    private static Caller caller(HttpHeaders headers, UriInfo uriInfo) {
        return Caller.signer(IamEnforcementFilter.requestAuthorization(
                headers.getHeaderString(HttpHeaders.AUTHORIZATION), uriInfo.getQueryParameters()));
    }

    private static void requireApplicationIdLength(String applicationId) {
        requireIdLengths(SmithyValidationErrors.lengthOutOfRange("applicationId", applicationId, 0,
                APPLICATION_ID_MAX));
    }

    private static void requireEnvironmentIdLengths(String applicationId, String environmentId) {
        requireIdLengths(
                SmithyValidationErrors.lengthOutOfRange("environmentId", environmentId, 0, ENVIRONMENT_ID_MAX),
                SmithyValidationErrors.lengthOutOfRange("applicationId", applicationId, 0, APPLICATION_ID_MAX));
    }

    private static void requireProfileIdLengths(String applicationId, String profileId) {
        requireIdLengths(
                SmithyValidationErrors.lengthOutOfRange("configurationProfileId", profileId, 0, PROFILE_ID_MAX),
                SmithyValidationErrors.lengthOutOfRange("applicationId", applicationId, 0, APPLICATION_ID_MAX));
    }

    /** AWS refuses an identifier past its maximum before it looks anything up, the inner resource's first. */
    private static void requireIdLengths(String... violations) {
        List<String> found = Stream.of(violations).filter(Objects::nonNull).toList();
        if (!found.isEmpty()) {
            throw SmithyValidationErrors.badRequest(found);
        }
    }

    private AppConfigRequestTargets.EnvironmentTarget deploymentEnvironment(String appId, String envId,
                                                                            int deploymentNumber) {
        return naming(() -> service.deploymentNotFound(appId, envId, deploymentNumber),
                () -> targets.environment(appId, envId));
    }

    private <T> T namingEnvironment(String appId, String envId, Supplier<T> call) {
        return naming(() -> service.environmentNotFound(appId, envId), call);
    }

    private <T> T namingProfile(String appId, String profileId, Supplier<T> call) {
        return naming(() -> service.profileNotFound(appId, profileId), call);
    }

    /**
     * What {@code call} finds. When the application, or another parent, is what is missing, AWS still names the
     * resource the request is about, with the identifiers as sent.
     */
    private static <T> T naming(Supplier<AwsException> notFound, Supplier<T> call) {
        try {
            return call.get();
        } catch (AwsException failure) {
            if (!"ResourceNotFoundException".equals(failure.getErrorCode())) {
                throw failure;
            }
            throw notFound.get();
        }
    }

    // ──────────────────────────── Configuration ────────────────────────────

    // The deprecated GetConfiguration: superseded by AppConfigData, but still an AppConfig operation.
    // The response type comes from the stored version (Ion for variant flags when Accept asks for it),
    // never from negotiation, so a non-JSON Accept header is not refused.
    @GET
    @Path("/applications/{appId}/environments/{envId}/configurations/{configuration}")
    @Produces(MediaType.WILDCARD)
    public Response getConfiguration(@PathParam("appId") String appId,
                                     @PathParam("envId") String envId,
                                     @PathParam("configuration") String configuration,
                                     @QueryParam("client_id") String clientId,
                                     @HeaderParam("Accept") String accept,
                                     @Context HttpHeaders headers,
                                     @Context UriInfo uriInfo) {
        // Read raw: @QueryParam turns an empty value into null, but AWS rejects an empty version.
        String clientVersion = uriInfo.getQueryParameters().getFirst("client_configuration_version");
        dataService.requireLegacyRequest(appId, envId, configuration, clientId, clientVersion);
        // The application, environment and profile IAM resolved, by ID from here on.
        String applicationId = targets.application(appId);
        AppConfigRequestTargets.EnvironmentTarget environment;
        try {
            environment = targets.environment(appId, envId);
        } catch (AwsException failure) {
            throw AppConfigDataService.missingEnvironment(failure);
        }
        AppConfigRequestTargets.ProfileTarget profile = targets.profile(appId, configuration);
        LegacyConfiguration data = dataService.getConfigurationById(applicationId, environment.environmentId(),
                profile.profileId(), clientVersion, accept, caller(headers, uriInfo));
        if (data.configurationVersion().equals(clientVersion) && !data.s3Source()) {
            return Response.noContent()
                    .header("Configuration-Version", data.configurationVersion())
                    .build();
        }
        // A version stored without a content type would otherwise go out as the */* of @Produces.
        String contentType = data.contentType() != null ? data.contentType() : MediaType.APPLICATION_OCTET_STREAM;
        return Response.ok(data.content())
                .header("Content-Type", contentType)
                .header("Configuration-Version", data.configurationVersion())
                .build();
    }

    private static Integer parseLatestVersionNumber(String header) {
        if (header == null) {
            return null;
        }
        try {
            return Integer.valueOf(header);
        } catch (NumberFormatException e) {
            throw new AwsException("BadRequestException", "LatestVersionNumber must be an integer.", 400);
        }
    }

    private static String rawNextToken(String nextToken, UriInfo uriInfo) {
        return nextToken == null && uriInfo.getQueryParameters().containsKey("next_token")
                ? "" : nextToken;
    }

    private static Integer parseListMaxResults(String maxResults, UriInfo uriInfo) {
        if (uriInfo.getQueryParameters().containsKey("max_results")
                && (maxResults == null || maxResults.isBlank())) {
            throw new AwsException("BadRequestException", "max_results must be an integer.", 400);
        }
        return Pagination.parseMaxResults(maxResults, "BadRequestException");
    }

}
