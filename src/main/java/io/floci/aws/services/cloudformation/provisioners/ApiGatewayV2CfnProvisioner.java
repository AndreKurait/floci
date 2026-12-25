package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.apigateway.ApiGatewayResourceType;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2OpenApiImporter;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.apigatewayv2.model.Deployment;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.floci.aws.services.apigatewayv2.model.VpcLink;
import io.floci.aws.services.cloudformation.CfnHandlerAccess;
import io.floci.aws.services.cloudformation.CfnS3Documents;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.Needed;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * CloudFormation provisioning for the six {@code AWS::ApiGatewayV2::*} types (HTTP and WebSocket
 * APIs). They are one coupled family over {@link ApiGatewayV2Service}: an authorizer, route,
 * integration, stage and deployment all belong to an api, and the api's OpenAPI {@code Body}
 * materializes routes, integrations and authorizers of its own. {@code Ref} returns the api id for
 * an Api and the id component for each child type. Deleting the Api cascades to its children, so the
 * child types own no separate delete, except the Authorizer whose delete needs the api id (kept as a
 * create-time attribute).
 */
@ApplicationScoped
public class ApiGatewayV2CfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(ApiGatewayV2CfnProvisioner.class);

    private static final String API = "AWS::ApiGatewayV2::Api";
    /** The properties that ReimportApi writes. */
    private static final String[] DOCUMENT_PROPERTIES = {"BasePath", "Body", "BodyS3Location", "FailOnWarnings"};
    private static final String AUTHORIZER = "AWS::ApiGatewayV2::Authorizer";
    private static final String ROUTE = "AWS::ApiGatewayV2::Route";
    /** What a route is made with whose template has no AuthorizationType. */
    private static final String NO_AUTHORIZATION = "NONE";
    private static final String INTEGRATION = "AWS::ApiGatewayV2::Integration";
    private static final String STAGE = "AWS::ApiGatewayV2::Stage";
    private static final String DEPLOYMENT = "AWS::ApiGatewayV2::Deployment";
    private static final String VPC_LINK = "AWS::ApiGatewayV2::VpcLink";
    private static final String DEFAULT_ROUTE = "$default";
    private static final Needed IMPORT = CfnHandlerAccess.request("apigateway:PUT", "apigateway:ImportApi");
    private static final Needed REIMPORT = CfnHandlerAccess.request("apigateway:PUT", "apigateway:ReimportApi");

    private static final String AUTHORIZER_SNAPSHOT = CfnRollback.API_GATEWAY_V2_AUTHORIZER_UPDATE_SNAPSHOT_ATTR;
    private static final String API_SNAPSHOT = CfnRollback.API_GATEWAY_V2_API_UPDATE_SNAPSHOT_ATTR;
    private static final String DEPLOYMENT_SNAPSHOT = CfnRollback.API_GATEWAY_V2_DEPLOYMENT_UPDATE_SNAPSHOT_ATTR;
    private static final String ROUTE_SNAPSHOT = CfnRollback.API_GATEWAY_V2_ROUTE_UPDATE_SNAPSHOT_ATTR;
    private static final String STAGE_SNAPSHOT = CfnRollback.API_GATEWAY_V2_STAGE_UPDATE_SNAPSHOT_ATTR;
    private static final String BODY_ROUTE_IDS_ATTR = "__FlociApiGatewayV2BodyRouteIds";
    private static final String BODY_INTEGRATION_IDS_ATTR = "__FlociApiGatewayV2BodyIntegrationIds";
    private static final String BODY_AUTHORIZER_IDS_ATTR = "__FlociApiGatewayV2BodyAuthorizerIds";

    private static final String API_REPLACEMENT_BODY_IDS_ATTR = "__FlociApiGatewayV2ReplacementBodyIds";

    private final ApiGatewayV2Service apiGatewayV2Service;
    private final CfnS3Documents documents;
    private final ObjectMapper objectMapper;

    @Inject
    public ApiGatewayV2CfnProvisioner(ApiGatewayV2Service apiGatewayV2Service, CfnS3Documents documents,
                                      ObjectMapper objectMapper) {
        this.apiGatewayV2Service = apiGatewayV2Service;
        this.documents = documents;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean requiresOwnershipRecovery(StackResource resource) {
        return resource.getPhysicalId() != null && !"DELETE_COMPLETE".equals(resource.getStatus())
                && Set.of(AUTHORIZER, ROUTE, INTEGRATION, STAGE, DEPLOYMENT).contains(resource.getResourceType())
                && (resource.getAttributes().get("ApiId") == null
                    || resource.getAttributes().get("ApiId").isBlank());
    }

    @Override
    public void recoverOwnership(StackResource resource, JsonNode properties, ProvisionContext context) {
        JsonNode resolved = context.engine().resolveNodeStrict(properties.path("ApiId"));
        if (resolved == null || !resolved.isString() || JsonNodes.asText(resolved).isBlank()
                || JsonNodes.asText(resolved).contains("{{resolve:")) {
            throw new AwsException("ValidationError", "Cannot recover ApiId for " + resource.getLogicalId()
                    + " from its previous stack template", 400);
        }
        resource.getAttributes().put("ApiId", JsonNodes.asText(resolved));
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(API, AUTHORIZER, ROUTE, INTEGRATION, STAGE, DEPLOYMENT, VPC_LINK);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        switch (r.getResourceType()) {
            case API -> provisionApi(r, props, ctx);
            case AUTHORIZER -> provisionAuthorizer(r, props, ctx);
            case ROUTE -> provisionRoute(r, props, ctx);
            case INTEGRATION -> provisionIntegration(r, props, ctx);
            case STAGE -> provisionStage(r, props, ctx);
            case DEPLOYMENT -> provisionDeployment(r, props, ctx);
            case VPC_LINK -> provisionVpcLink(r, props, ctx);
            default -> throw new IllegalStateException("Unhandled type: " + r.getResourceType());
        }
        if (isChild(r)) {
            StackResource cleanup = childCleanupResource(r);
            String priorApi = attributesBefore.getOrDefault("ApiId", r.getAttributes().get("ApiId"));
            String prior = ctx.isUpdate() ? priorApi + "/" + ctx.priorPhysicalId() : null;
            ProvisionContext cleanupContext = new ProvisionContext(ctx.engine(), ctx.region(), ctx.accountId(),
                    ctx.stackName(), prior, ctx.progress(), ctx.priorProperties());
            ReplacementCleanup.record(cleanup, cleanupContext, attributesBefore);
        }
    }

    private static boolean isChild(StackResource resource) {
        return switch (resource.getResourceType()) {
            case AUTHORIZER, ROUTE, INTEGRATION, STAGE, DEPLOYMENT -> true;
            default -> false;
        };
    }

    private static boolean replacingChild(StackResource resource, String apiId, ProvisionContext ctx) {
        String priorApi = resource.getAttributes().get("ApiId");
        return ctx.isUpdate() && priorApi != null && !priorApi.equals(apiId);
    }

    // Cleanup identities include the owning API; Ref and resource events retain the AWS child id.
    private static StackResource childCleanupResource(StackResource resource) {
        if (!isChild(resource)) {
            return resource;
        }
        StackResource cleanup = new StackResource();
        cleanup.setResourceType(resource.getResourceType());
        cleanup.setPhysicalId(resource.getAttributes().get("ApiId") + "/" + resource.getPhysicalId());
        cleanup.setAttributes(resource.getAttributes());
        cleanup.setUpdateReplacePolicy(resource.getUpdateReplacePolicy());
        return cleanup;
    }

    private static String childPhysicalId(String identity) {
        return identity == null ? null : identity.substring(identity.indexOf('/') + 1);
    }

    private void deleteReplacement(String type, String identity, String region) {
        int separator = identity == null ? -1 : identity.indexOf('/');
        if (VPC_LINK.equals(type) || API.equals(type)) {
            delete(type, identity, region);
            return;
        }
        if (separator <= 0 || separator == identity.length() - 1) {
            throw new AwsException("ValidationError", "Cannot delete replacement without its owning API", 400);
        }
        StackResource child = new StackResource();
        child.setResourceType(type);
        child.setPhysicalId(childPhysicalId(identity));
        child.getAttributes().put("ApiId", identity.substring(0, separator));
        deleteChild(child, region);
    }

    @Override
    public void delete(StackResource resource, String region) {
        switch (resource.getResourceType()) {
            case API -> {
                for (String identity : ReplacementCleanup.owedPhysicalIds(resource)) {
                    delete(API, identity, region);
                }
                delete(API, resource.getPhysicalId(), region);
            }
            case AUTHORIZER, ROUTE, INTEGRATION, STAGE, DEPLOYMENT -> {
                for (String identity : ReplacementCleanup.owedPhysicalIds(resource)) {
                    deleteReplacement(resource.getResourceType(), identity, region);
                }
                deleteChild(resource, region);
            }
            case VPC_LINK -> delete(VPC_LINK, resource.getPhysicalId(), region);
            default -> {
                // Unhandled types are rejected by provision().
            }
        }
    }

    private void deleteChild(StackResource resource, String region) {
        String apiId = resource.getAttributes().get("ApiId");
        if (apiId == null || apiId.isBlank()) {
            throw new AwsException("ValidationError", "Cannot delete " + resource.getResourceType()
                    + " without its recorded ApiId", 400);
        }
        String id = resource.getPhysicalId();
        CfnDeletes.safeDelete(resource.getResourceType(), id, () -> {
            switch (resource.getResourceType()) {
                case AUTHORIZER -> apiGatewayV2Service.deleteAuthorizer(region, apiId, id);
                case ROUTE -> apiGatewayV2Service.deleteRoute(region, apiId, id);
                case INTEGRATION -> apiGatewayV2Service.deleteIntegration(region, apiId, id);
                case STAGE -> apiGatewayV2Service.deleteStage(region, apiId, id);
                case DEPLOYMENT -> apiGatewayV2Service.deleteDeployment(region, apiId, id);
                default -> throw new IllegalStateException("Unhandled child: " + resource.getResourceType());
            }
        }, "NotFoundException");
        // Only a create that is being rolled back still has it: the stage gets its deployment back.
        undoDeployment(resource, CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR);
    }


    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (API.equals(resourceType) && physicalId != null && !physicalId.isBlank()) {
            deleteApi(region, physicalId);
        }
        if (VPC_LINK.equals(resourceType) && physicalId != null && !physicalId.isBlank()) {
            CfnDeletes.safeDelete("API Gateway V2 VPC link", physicalId,
                    () -> apiGatewayV2Service.deleteVpcLink(region, physicalId), "NotFoundException");
        }
    }

    /**
     * Deletes an api, and with it every child, tolerating one already gone: removed out of band, or
     * deleted by a provision whose Body failed before the update rollback deletes the resource again.
     */
    private void deleteApi(String region, String apiId) {
        CfnDeletes.safeDelete("API Gateway V2 API", apiId, () -> apiGatewayV2Service.deleteApi(region, apiId),
                "NotFoundException");
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        String identity = ReplacementCleanup.cleanupPhysicalId(childCleanupResource(resource));
        return isChild(resource) ? childPhysicalId(identity) : identity;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        UpdateCleanupResult result = ReplacementCleanup.complete(childCleanupResource(resource), this::deleteReplacement);
        if (isChild(resource)) {
            result = new UpdateCleanupResult(result.applicable(), result.complete(),
                    childPhysicalId(result.previousPhysicalId()), result.attempts(), result.failureReason());
        }
        if (!result.applicable()
                && (resource.getAttributes().containsKey(AUTHORIZER_SNAPSHOT)
                        || resource.getAttributes().containsKey(CfnRollback.API_AUTHORIZER_UPDATE_SNAPSHOT_ATTR)
                        || resource.getAttributes().containsKey(API_SNAPSHOT)
                        || resource.getAttributes().containsKey(DEPLOYMENT_SNAPSHOT)
                        || resource.getAttributes().containsKey(ROUTE_SNAPSHOT)
                        || resource.getAttributes().containsKey(STAGE_SNAPSHOT))) {
            return new UpdateCleanupResult(true, true, null, 0, null);
        }
        return result;
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(API_REPLACEMENT_BODY_IDS_ATTR);
        resource.getAttributes().remove(CfnRollback.API_AUTHORIZER_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(AUTHORIZER_SNAPSHOT);
        resource.getAttributes().remove(API_SNAPSHOT);
        resource.getAttributes().remove(DEPLOYMENT_SNAPSHOT);
        resource.getAttributes().remove(ROUTE_SNAPSHOT);
        resource.getAttributes().remove(STAGE_SNAPSHOT);
        resource.getAttributes().remove(CfnRollback.VPC_LINK_UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(CfnRollback.INTEGRATION_CONNECTION_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        StackResource cleanup = childCleanupResource(resource);
        try {
            if (ReplacementCleanup.rollback(cleanup, this::deleteReplacement)) {
                undoDeployment(resource, DEPLOYMENT_SNAPSHOT);
                return true;
            }
        } finally {
            restoreReplacementBodyIds(resource);
            if (isChild(resource)) {
                resource.setPhysicalId(childPhysicalId(cleanup.getPhysicalId()));
            }
        }
        if (AUTHORIZER.equals(resource.getResourceType())) {
            return rollbackAuthorizerUpdate(resource);
        }
        if (VPC_LINK.equals(resource.getResourceType())) {
            return rollbackVpcLinkUpdate(resource);
        }
        if (INTEGRATION.equals(resource.getResourceType())) {
            return rollbackIntegrationConnection(resource);
        }
        if (ROUTE.equals(resource.getResourceType())) {
            return rollbackRouteUpdate(resource);
        }
        if (STAGE.equals(resource.getResourceType())) {
            return rollbackStageUpdate(resource);
        }
        if (API.equals(resource.getResourceType())) {
            return rollbackApiUpdate(resource);
        }
        if (DEPLOYMENT.equals(resource.getResourceType())) {
            return undoDeployment(resource, DEPLOYMENT_SNAPSHOT);
        }
        return false;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        if (AUTHORIZER.equals(previous.getResourceType())) {
            CfnRollback.carryFailedUndoSnapshot(previous, attempted, AUTHORIZER_SNAPSHOT);
            CfnRollback.carryFailedUndoSnapshot(previous, attempted, CfnRollback.API_AUTHORIZER_UPDATE_SNAPSHOT_ATTR);
            return;
        }
        if (ROUTE.equals(previous.getResourceType())) {
            CfnRollback.carryFailedUndoSnapshot(previous, attempted, ROUTE_SNAPSHOT);
            return;
        }
        if (DEPLOYMENT.equals(previous.getResourceType())) {
            CfnRollback.carryFailedUndoSnapshot(previous, attempted, DEPLOYMENT_SNAPSHOT);
            return;
        }
        if (STAGE.equals(previous.getResourceType())) {
            CfnRollback.carryFailedUndoSnapshot(previous, attempted, STAGE_SNAPSHOT);
            return;
        }
        // Only the Api carries body-generated sub-resource ids; keep any the failed attempt created
        // so the restored resource still owns them for the next cleanup or stack delete.
        if (!API.equals(previous.getResourceType())) {
            return;
        }
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, API_SNAPSHOT);
        retainBodyResourceIds(previous, BODY_ROUTE_IDS_ATTR, bodyResourceIds(attempted, BODY_ROUTE_IDS_ATTR));
        retainBodyResourceIds(previous, BODY_INTEGRATION_IDS_ATTR,
                bodyResourceIds(attempted, BODY_INTEGRATION_IDS_ATTR));
        retainBodyResourceIds(previous, BODY_AUTHORIZER_IDS_ATTR,
                bodyResourceIds(attempted, BODY_AUTHORIZER_IDS_ATTR));
    }

    // ── Api ──────────────────────────────────────────────────────────────────

    private void provisionApi(StackResource r, JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        String name = ctx.resolveOptional(props, "Name");
        if (name == null || name.isBlank()) {
            name = ctx.generatePhysicalName(r.getLogicalId(), 255, false);
        }
        Map<String, Object> req = new HashMap<>();
        req.put("name", name);
        req.put("protocolType", ctx.resolveOrDefault(props, "ProtocolType", "HTTP"));
        req.put("routeSelectionExpression", ctx.resolveOptional(props, "RouteSelectionExpression"));
        req.put("description", ctx.resolveOptional(props, "Description"));
        req.put("apiKeySelectionExpression", ctx.resolveOptional(props, "ApiKeySelectionExpression"));
        req.put("version", ctx.resolveOptionalWritten(props, "Version"));
        req.put("disableExecuteApiEndpoint", ctx.resolveOptionalBoolean(props, "DisableExecuteApiEndpoint"));
        req.put("disableSchemaValidation", ctx.resolveOptionalBoolean(props, "DisableSchemaValidation"));
        req.put("ipAddressType", ctx.resolveOptionalWritten(props, "IpAddressType"));
        req.put("target", ctx.resolveOptionalWritten(props, "Target"));
        req.put("routeKey", ctx.resolveOptionalWritten(props, "RouteKey"));
        String credentialsArn = ctx.resolveOptionalWritten(props, "CredentialsArn");
        req.put("credentialsArn", credentialsArn);

        Map<String, String> tags = parseTags(props != null ? props.get("Tags") : null, engine);
        if (!tags.isEmpty() || ctx.previouslyDeclared("Tags")) {
            req.put("tags", tags);
        }
        // Read before anything changes, so a document that cannot be read leaves the API as it was.
        JsonNode body = OpenApiDocuments.resolve(props, engine, documents, ctx.region(), objectMapper);
        Map<String, Object> cors = parseCors(props != null ? props.get("CorsConfiguration") : null, ctx);
        if (cors == null && body != null) {
            cors = corsSettings(body.path(ApiGatewayV2OpenApiImporter.EXT_CORS));
        }
        if (cors != null) {
            req.put("corsConfiguration", cors);
        }
        if (body != null) {
            applyEndpointConfiguration(body, req);
        }
        String basePath = ctx.resolveOptionalWritten(props, "BasePath");
        boolean failOnWarnings = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "FailOnWarnings"));
        String routePrefix = body == null || basePath == null && !failOnWarnings ? ""
                : ApiGatewayV2OpenApiImporter.routePrefix(body.toString(), basePath, failOnWarnings);

        passApiRoles(r, props, credentialsArn, body, ctx);

        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(API_SNAPSHOT);
        if (ctx.isUpdate() && !req.get("protocolType").equals(
                apiGatewayV2Service.getApi(region, ctx.priorPhysicalId()).getProtocolType())) {
            ctx.requireCreate(r, props);
            requireImport(r, body, req, null, ctx);
            replaceApi(r, body, routePrefix, ctx, req);
            return;
        }
        // A Body that cannot be materialized fails the provision after the API exists. Its own
        // rollback has already removed what it generated, or kept the ids of what it could not, and
        // on a kept API put back the routes, integrations and authorizers it replaced; the snapshot
        // puts back what UpdateApi changed. An API this provision created is deleted instead, with
        // every child it still has, or left marked for the stack's rollback when that delete fails.
        if (ctx.isUpdate()) {
            String apiId = ctx.priorPhysicalId();
            boolean anotherDocument = requireImport(r, body, req, apiId, ctx);
            rememberApi(r, region, apiId);
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> rollbackApiUpdate(r), () -> {
                // What the update leaves as it was is not written: it may have been changed outside the stack since.
                if (ctx.changesTagsAlone(r)) {
                    req.keySet().retainAll(Set.of("tags"));
                }
                if (ctx.leavesTags(r)) {
                    req.remove("tags");
                }
                setApiAttributes(r, apiGatewayV2Service.updateApi(region, apiId, req), ctx);
                // The object of a BodyS3Location can be another one at the same place.
                if (body != null && anotherDocument || !ctx.leaves(API, props, DOCUMENT_PROPERTIES)) {
                    rememberBody(r, reconcileBodyRoutes(r, region, apiId, body, routePrefix));
                }
            });
            return;
        }
        ctx.requireCreate(r, props);
        requireImport(r, body, req, null, ctx);
        Api api = apiGatewayV2Service.createApi(region, req);
        setApiAttributes(r, api, ctx);
        CfnRollback.guarded(r, ctx, true,
                () -> deleteApi(region, api.getApiId()),
                () -> { },
                () -> reconcileBodyRoutes(r, region, api.getApiId(), body, routePrefix));
    }

    /**
     * Requires what importing {@code body}, null for none, into the API {@code apiId}, or into a new one where that is
     * null, needs by what it makes. A template that disables the default endpoint beside a definition that says nothing
     * of it is taken to have it do so: AWS does not say what the stack's request holds then. The rollback of an update
     * that imports another definition is asked for with what it puts back.
     *
     * @return as {@link ProvisionContext#requireImport}
     */
    private boolean requireImport(StackResource resource, JsonNode body, Map<String, Object> request, String apiId,
                               ProvisionContext ctx) {
        ObjectNode imported = null;
        if (body instanceof ObjectNode document) {
            ObjectNode definition = document.deepCopy();
            if (Boolean.TRUE.equals(request.get("disableExecuteApiEndpoint"))) {
                definition.putArray("servers").addObject().put("url", "/")
                        .putObject(ApiGatewayV2OpenApiImporter.EXT_ENDPOINT_CONFIGURATION)
                        .put("disableExecuteApiEndpoint", true);
            }
            imported = objectMapper.createObjectNode().put("body", definition.toString());
        }
        boolean another = ctx.requireImport(resource, List.of(apiId == null ? IMPORT : REIMPORT), imported,
                apiId == null ? Map.of() : Map.of("ApiId", apiId));
        Map<String, List<String>> former = another && apiId != null
                ? formerConditions(resource, request, ctx.region(), apiId) : Map.of();
        if (!former.isEmpty()) {
            ctx.undoneBy(resource, CfnHandlerAccess.request(REIMPORT.action(), REIMPORT.operation(), former),
                    objectMapper.createObjectNode().put("ApiId", apiId));
        }
        return another;
    }

    /**
     * The condition keys of an import that makes what the API has of its definition now and the update with
     * {@code request} takes away. They are read from the API, as the rollback puts back what that has: the object of a
     * {@code BodyS3Location} may be another by now.
     */
    private Map<String, List<String>> formerConditions(StackResource resource, Map<String, Object> request,
                                                       String region, String apiId) {
        ApiChildren former = snapshotBodyResources(resource, region, apiId);
        Map<String, List<String>> conditions = new HashMap<>();
        conditions.put("apigateway:Request/RouteAuthorizationType", former.routes().stream()
                .map(route -> Objects.requireNonNullElse(route.getAuthorizationType(), "NONE")).distinct().toList());
        conditions.put("apigateway:Request/AuthorizerType", former.authorizers().stream()
                .map(Authorizer::getAuthorizerType).filter(Objects::nonNull).distinct().toList());
        conditions.put("apigateway:Request/AuthorizerUri", former.authorizers().stream()
                .map(Authorizer::getAuthorizerUri).filter(Objects::nonNull).distinct().toList());
        boolean disabled = apiGatewayV2Service.getApi(region, apiId).isDisableExecuteApiEndpoint();
        if (request.get("disableExecuteApiEndpoint") instanceof Boolean disables && disables != disabled) {
            conditions.put("apigateway:Request/DisableExecuteApiEndpoint", List.of(Boolean.toString(disabled)));
        }
        conditions.values().removeIf(List::isEmpty);
        return conditions;
    }

    /** The role of the integration a quick create makes and those the OpenAPI document names. */
    private static void passApiRoles(StackResource resource, JsonNode props, String credentialsArn, JsonNode body,
                                     ProvisionContext ctx) {
        ObjectNode created = JsonNodeFactory.instance.objectNode();
        if (credentialsArn != null) {
            created.put("credentialsArn", credentialsArn);
        }
        ObjectNode imported = JsonNodeFactory.instance.objectNode();
        if (body != null) {
            imported.put("body", body.toString());
        }
        ctx.passRoles(resource, props, List.of(new RoleRequest("apigateway:CreateApi", created),
                new RoleRequest("apigateway:ImportApi", imported)));
    }

    private void rememberApi(StackResource resource, String region, String apiId) {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("apiId", apiId);
        snapshot.set("api", objectMapper.valueToTree(apiGatewayV2Service.getApi(region, apiId)));
        snapshot.set("quickCreate", objectMapper.valueToTree(quickCreated(region, apiId)));
        snapshot.put("quickCreatedStage", quickCreatedStage(region, apiId).isPresent());
        resource.getAttributes().put(API_SNAPSHOT, snapshot.toString());
    }

    /** Adds the Body resources an update has replaced to its snapshot, for a rollback after a later failure. */
    private void rememberBody(StackResource resource, ApiChildren replaced) {
        ObjectNode snapshot = (ObjectNode) CfnRollback.updateSnapshot(resource, API_SNAPSHOT);
        snapshot.set("body", objectMapper.valueToTree(replaced));
        resource.getAttributes().put(API_SNAPSHOT, snapshot.toString());
    }

    private ApiChildren quickCreated(String region, String apiId) {
        return new ApiChildren(
                apiGatewayV2Service.getRoutes(region, apiId).stream().filter(Route::isApiGatewayManaged).toList(),
                apiGatewayV2Service.getIntegrations(region, apiId).stream()
                        .filter(Integration::isApiGatewayManaged).toList(),
                List.of());
    }

    private Optional<Stage> quickCreatedStage(String region, String apiId) {
        return apiGatewayV2Service.getStages(region, apiId).stream().filter(Stage::isApiGatewayManaged).findFirst();
    }

    /**
     * Puts the API back from the snapshot taken before an in-place update. Its own settings go first, as they say
     * whether the API's endpoint is open.
     */
    private boolean rollbackApiUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, API_SNAPSHOT);
        if (snapshot == null) {
            return false;
        }
        String region = JsonNodes.asText(snapshot.required("region"));
        String apiId = JsonNodes.asText(snapshot.required("apiId"));
        apiGatewayV2Service.restoreApi(region, objectMapper.convertValue(snapshot.required("api"), Api.class));

        ApiChildren quickCreate = objectMapper.convertValue(snapshot.required("quickCreate"), ApiChildren.class);
        ApiChildren body = snapshot.has("body")
                ? objectMapper.convertValue(snapshot.required("body"), ApiChildren.class) : null;
        List<RuntimeException> failures = new ArrayList<>(cleanupBodyResources(region, apiId,
                quickCreated(region, apiId).ids().without(quickCreate.ids())));
        if (!snapshot.required("quickCreatedStage").booleanValue()) {
            quickCreatedStage(region, apiId).ifPresent(
                    stage -> apiGatewayV2Service.deleteStage(region, apiId, stage.getStageName()));
        }
        if (body != null) {
            // Both sets stay on the resource until the restore is through, so that a retry finds them.
            BodyResources replacement = bodyResources(resource).without(body.ids());
            retainBodyResourceIds(resource, body.ids());
            failures.addAll(cleanupBodyResources(region, apiId, replacement));
            restoreChildren(region, apiId, body, replacement.routeIds());
        }
        restoreChildren(region, apiId, quickCreate, List.of());
        if (!failures.isEmpty()) {
            throw failures.getFirst();
        }
        if (body != null) {
            storeBodyResources(resource, body.ids());
        }
        // Spent only once the restore succeeded, so a restore that throws can be tried again.
        resource.getAttributes().remove(API_SNAPSHOT);
        return true;
    }

    private void replaceApi(StackResource resource, JsonNode body, String routePrefix, ProvisionContext ctx,
                            Map<String, Object> request) {
        Map<String, String> previous = new HashMap<>(resource.getAttributes());
        Api replacement = apiGatewayV2Service.createApi(ctx.region(), request);
        setApiAttributes(resource, replacement, ctx);
        ReplacementCleanup.record(resource, ctx, previous);
        ObjectNode bodyIds = objectMapper.createObjectNode();
        bodyIds.put("apiId", ctx.priorPhysicalId());
        for (String key : List.of(BODY_ROUTE_IDS_ATTR, BODY_INTEGRATION_IDS_ATTR, BODY_AUTHORIZER_IDS_ATTR)) {
            if (previous.containsKey(key)) {
                bodyIds.put(key, previous.get(key));
            }
            resource.getAttributes().remove(key);
        }
        resource.getAttributes().put(API_REPLACEMENT_BODY_IDS_ATTR, bodyIds.toString());
        try {
            reconcileBodyRoutes(resource, ctx.region(), replacement.getApiId(), body, routePrefix);
        } catch (RuntimeException failure) {
            try {
                rollbackUpdate(resource);
            } catch (RuntimeException cleanupFailure) {
                if (cleanupFailure != failure) {
                    failure.addSuppressed(cleanupFailure);
                }
                resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                        "Could not delete replacement API " + replacement.getApiId());
            }
            throw failure;
        }
    }

    private void restoreReplacementBodyIds(StackResource resource) {
        String raw = resource.getAttributes().get(API_REPLACEMENT_BODY_IDS_ATTR);
        if (raw == null) {
            return;
        }
        try {
            JsonNode previous = objectMapper.readTree(raw);
            if (!JsonNodes.asText(previous.path("apiId")).equals(resource.getPhysicalId())) {
                return;
            }
            for (String key : List.of(BODY_ROUTE_IDS_ATTR, BODY_INTEGRATION_IDS_ATTR, BODY_AUTHORIZER_IDS_ATTR)) {
                resource.getAttributes().remove(key);
                if (previous.has(key)) {
                    resource.getAttributes().put(key, JsonNodes.asText(previous.path(key)));
                }
            }
            resource.getAttributes().remove(API_REPLACEMENT_BODY_IDS_ATTR);
        } catch (JacksonException failure) {
            throw new IllegalStateException("Could not read replacement API body ownership", failure);
        }
    }

    private void setApiAttributes(StackResource r, Api api, ProvisionContext ctx) {
        r.setPhysicalId(api.getApiId());
        r.getAttributes().put("ApiId", api.getApiId());
        r.getAttributes().put("ApiEndpoint", api.getApiEndpoint());
        // The ARN prefix a Lambda permission's SourceArn is built from; AWS returns
        // arn:<partition>:execute-api:<region>:<account>:<apiId> for this attribute.
        r.getAttributes().put("ExecuteApiArn",
                AwsArnUtils.Arn.of("execute-api", ctx.region(), ctx.accountId(), api.getApiId()).toString());
    }

    /**
     * Reconciles the routes, integrations and authorizers materialized from an ApiGatewayV2 OpenAPI
     * body, {@code null} when the resource declares none. Only ids stored on this resource are
     * removed, so separately declared V2 resources stay outside this generated-resource lifecycle.
     * {@code routePrefix} goes before the path of each route. Returns those it replaced.
     */
    private ApiChildren reconcileBodyRoutes(StackResource r, String region, String apiId, JsonNode body,
                                            String routePrefix) {
        ApiChildren previous = null;
        try {
            previous = snapshotBodyResources(r, region, apiId);
            // API Gateway requires route keys to be unique. Remove only the tracked body-generated
            // resources before creating their replacements; rollback restores this snapshot.
            deleteBodyResources(r, region, apiId);
        } catch (RuntimeException e) {
            rollbackBodyReplacement(r, region, apiId, new BodyResources(List.of(), List.of(), List.of()),
                    previous, e);
            throw e;
        }

        if (body == null) {
            return previous;
        }

        BodyResources replacement;
        try {
            replacement = materializeBodyRoutes(region, apiId, body, routePrefix);
        } catch (BodyMaterializationException e) {
            rollbackBodyReplacement(r, region, apiId, e.resources(), previous, e);
            throw e;
        } catch (RuntimeException e) {
            // materializeBodyRoutes already removed its partial replacement.
            rollbackBodyReplacement(r, region, apiId, new BodyResources(List.of(), List.of(), List.of()),
                    previous, e);
            throw e;
        }
        storeBodyResources(r, replacement);
        return previous;
    }

    private static void storeBodyResources(StackResource r, BodyResources resources) {
        storeBodyResourceIds(r, BODY_ROUTE_IDS_ATTR, resources.routeIds());
        storeBodyResourceIds(r, BODY_INTEGRATION_IDS_ATTR, resources.integrationIds());
        storeBodyResourceIds(r, BODY_AUTHORIZER_IDS_ATTR, resources.authorizerIds());
    }

    private static BodyResources bodyResources(StackResource r) {
        return new BodyResources(bodyResourceIds(r, BODY_ROUTE_IDS_ATTR),
                bodyResourceIds(r, BODY_INTEGRATION_IDS_ATTR), bodyResourceIds(r, BODY_AUTHORIZER_IDS_ATTR));
    }

    /**
     * CloudFormation's ApiGatewayV2 {@code Body} is an OpenAPI document. Materialize each declared
     * HTTP operation as the route API Gateway V2 serves, including its OpenAPI security requirement
     * and a route target when it declares an integration extension.
     */
    private BodyResources materializeBodyRoutes(String region, String apiId, JsonNode body, String routePrefix) {
        List<String> routeIds = new ArrayList<>();
        List<String> integrationIds = new ArrayList<>();
        List<String> authorizerIds = new ArrayList<>();
        try {
            Map<String, OpenApiAuthorizerBinding> authorizers = materializeBodyAuthorizers(
                    region, apiId, body, authorizerIds);
            JsonNode paths = body.path("paths");
            if (!paths.isObject()) {
                return new BodyResources(routeIds, integrationIds, authorizerIds);
            }

            Iterator<Map.Entry<String, JsonNode>> pathEntries = paths.properties().iterator();
            while (pathEntries.hasNext()) {
                Map.Entry<String, JsonNode> pathEntry = pathEntries.next();
                if (!pathEntry.getValue().isObject()) {
                    continue;
                }
                Iterator<Map.Entry<String, JsonNode>> operations = pathEntry.getValue().properties().iterator();
                while (operations.hasNext()) {
                    Map.Entry<String, JsonNode> operation = operations.next();
                    String method = operation.getKey();
                    if (!isHttpApiOperation(method) || !operation.getValue().isObject()) {
                        continue;
                    }

                    Map<String, Object> routeRequest = new HashMap<>();
                    routeRequest.put("routeKey", DEFAULT_ROUTE.equals(pathEntry.getKey()) ? DEFAULT_ROUTE
                            : openApiRouteKey(method, routePrefix + pathEntry.getKey()));
                    applyOpenApiRouteSecurity(body, operation.getValue(), pathEntry.getKey(), method,
                            authorizers, routeRequest);
                    JsonNode integration = operation.getValue().path("x-amazon-apigateway-integration");
                    if (integration.isObject()) {
                        String integrationType = textOrNull(integration, "type");
                        if (integrationType != null && !integrationType.isBlank()) {
                            Map<String, Object> integrationRequest = new HashMap<>();
                            integrationRequest.put("integrationType", integrationType.toUpperCase(Locale.ROOT));
                            putOpenApiIntegrationValue(integrationRequest, "integrationUri", integration, "uri");
                            putOpenApiIntegrationValue(integrationRequest, "credentialsArn", integration, "credentials");
                            putOpenApiIntegrationValue(integrationRequest, "integrationMethod", integration,
                                    "httpMethod");
                            putOpenApiIntegrationValue(integrationRequest, "payloadFormatVersion", integration,
                                    "payloadFormatVersion");
                            putOpenApiIntegrationValue(integrationRequest, "integrationSubtype", integration,
                                    "integrationSubtype");
                            JsonNode timeout = integration.path("timeoutInMillis");
                            if (!timeout.isMissingNode() && !timeout.isNull()) {
                                integrationRequest.put("timeoutInMillis", openApiTimeout(timeout));
                            }
                            JsonNode requestParameters = integration.path("requestParameters");
                            if (requestParameters.isObject() && !requestParameters.isEmpty()) {
                                integrationRequest.put("requestParameters",
                                        ApiGatewayV2OpenApiImporter.stringValues(
                                                objectMapper.convertValue(requestParameters,
                                                        new TypeReference<Map<String, Object>>() {})));
                            }
                            JsonNode responseParameters = integration.path("responseParameters");
                            if (!responseParameters.isMissingNode() && !responseParameters.isNull()) {
                                integrationRequest.put("responseParameters",
                                        objectMapper.convertValue(responseParameters, Object.class));
                            }
                            Integration createdIntegration = apiGatewayV2Service.createIntegration(region, apiId,
                                    integrationRequest);
                            integrationIds.add(createdIntegration.getIntegrationId());
                            routeRequest.put("target", "integrations/" + createdIntegration.getIntegrationId());
                        }
                    }
                    Route createdRoute = apiGatewayV2Service.createRoute(region, apiId, routeRequest);
                    routeIds.add(createdRoute.getRouteId());
                }
            }
            return new BodyResources(routeIds, integrationIds, authorizerIds);
        } catch (RuntimeException e) {
            BodyResources partial = new BodyResources(routeIds, integrationIds, authorizerIds);
            List<RuntimeException> cleanupFailures = cleanupBodyResources(region, apiId, partial);
            if (!cleanupFailures.isEmpty()) {
                cleanupFailures.forEach(e::addSuppressed);
                throw new BodyMaterializationException(e, partial);
            }
            throw e;
        }
    }

    private Map<String, OpenApiAuthorizerBinding> materializeBodyAuthorizers(String region, String apiId,
                                                                            JsonNode body, List<String> authorizerIds) {
        Map<String, OpenApiAuthorizerBinding> bindings = new LinkedHashMap<>();
        JsonNode schemes = body.path("components").path("securitySchemes");
        if (!schemes.isObject()) {
            return bindings;
        }

        Iterator<Map.Entry<String, JsonNode>> entries = schemes.properties().iterator();
        while (entries.hasNext()) {
            Map.Entry<String, JsonNode> entry = entries.next();
            String schemeName = entry.getKey();
            JsonNode scheme = entry.getValue();
            if (!scheme.isObject()) {
                continue;
            }
            JsonNode definition = scheme.path("x-amazon-apigateway-authorizer");
            if (!definition.isObject()) {
                if ("awsSigv4".equalsIgnoreCase(textOrNull(scheme, ApiGatewayV2OpenApiImporter.EXT_AUTH_TYPE))) {
                    bindings.put(schemeName, new OpenApiAuthorizerBinding("AWS_IAM", null));
                }
                continue;
            }

            String type = textOrNull(definition, "type");
            String authorizerType;
            String routeAuthorizationType;
            if ("jwt".equalsIgnoreCase(type)) {
                authorizerType = "JWT";
                routeAuthorizationType = "JWT";
            } else if ("request".equalsIgnoreCase(type)) {
                authorizerType = "REQUEST";
                routeAuthorizationType = "CUSTOM";
            } else {
                throw invalidOpenApiSecurity("Authorizer " + schemeName + " must declare type jwt or request");
            }

            Map<String, Object> request = new HashMap<>();
            request.put("name", schemeName);
            request.put("authorizerType", authorizerType);
            putOpenApiAuthorizerIdentitySource(request, definition);
            putOpenApiAuthorizerValue(request, "authorizerUri", definition, "authorizerUri");
            putOpenApiAuthorizerValue(request, "authorizerCredentialsArn", definition, "authorizerCredentials");
            putOpenApiAuthorizerValue(request, "authorizerPayloadFormatVersion", definition,
                    "authorizerPayloadFormatVersion");
            putOpenApiAuthorizerValue(request, "authorizerResultTtlInSeconds", definition,
                    "authorizerResultTtlInSeconds");
            putOpenApiAuthorizerValue(request, "enableSimpleResponses", definition, "enableSimpleResponses");

            if ("JWT".equals(authorizerType)) {
                JsonNode jwt = definition.path("jwtConfiguration");
                if (!jwt.isObject()) {
                    throw invalidOpenApiSecurity("JWT authorizer " + schemeName
                            + " must declare jwtConfiguration");
                }
                Map<String, Object> jwtConfiguration = new HashMap<>();
                jwtConfiguration.put("issuer", textOrNull(jwt, "issuer"));
                jwtConfiguration.put("audience", openApiStringList(jwt.get("audience"),
                        "jwtConfiguration.audience for authorizer " + schemeName));
                request.put("jwtConfiguration", jwtConfiguration);
            }

            Authorizer created = apiGatewayV2Service.createAuthorizer(region, apiId, request);
            authorizerIds.add(created.getAuthorizerId());
            bindings.put(schemeName, new OpenApiAuthorizerBinding(routeAuthorizationType, created.getAuthorizerId()));
        }
        return bindings;
    }

    private void applyOpenApiRouteSecurity(JsonNode body, JsonNode operation, String path, String method,
                                           Map<String, OpenApiAuthorizerBinding> authorizers,
                                           Map<String, Object> routeRequest) {
        JsonNode security = operation.has("security") ? operation.get("security") : body.get("security");
        if (security == null || security.isNull() || security.isMissingNode()) {
            return;
        }
        if (!security.isArray()) {
            throw invalidOpenApiSecurity("security must be an array");
        }
        if (security.isEmpty()) {
            routeRequest.put("authorizationType", "NONE");
            return; // An operation-level empty array explicitly overrides inherited security.
        }

        // Each object is one alternative in the outer OR-list, but names inside one object are an
        // AND requirement. A V2 route can attach only one authorizer, so accepting a multi-name
        // object would silently weaken its authentication contract; AWS classifies multiple
        // security requirements as an HTTP API import error. Validate every alternative before
        // selecting a representable one. An empty one next to another would open the route, so the
        // number of alternatives is checked first.
        if (security.size() > 1) {
            throw invalidOpenApiSecurity(
                    "HTTP API routes do not support OR security requirements with multiple alternatives");
        }
        for (JsonNode requirement : security) {
            if (!requirement.isObject()) {
                throw invalidOpenApiSecurity("security requirements must be objects");
            }
            if (requirement.isEmpty()) {
                routeRequest.put("authorizationType", "NONE");
                return; // An empty requirement allows anonymous access by OpenAPI definition.
            }
            if (requirement.size() > 1) {
                throw invalidOpenApiSecurity(
                        "HTTP API routes do not support AND security requirements with multiple schemes");
            }
        }

        String unsupportedScheme = null;
        for (JsonNode requirement : security) {
            Iterator<Map.Entry<String, JsonNode>> schemes = requirement.properties().iterator();
            while (schemes.hasNext()) {
                Map.Entry<String, JsonNode> scheme = schemes.next();
                OpenApiAuthorizerBinding binding = authorizers.get(scheme.getKey());
                if (binding == null) {
                    unsupportedScheme = scheme.getKey();
                    continue;
                }
                routeRequest.put("authorizationType", binding.authorizationType());
                if (binding.authorizerId() != null) {
                    routeRequest.put("authorizerId", binding.authorizerId());
                }
                // CreateRoute refuses them for any other type than JWT.
                List<String> scopes = openApiStringList(scheme.getValue(),
                        "security scopes for scheme " + scheme.getKey());
                if (!scopes.isEmpty()) {
                    routeRequest.put("authorizationScopes", scopes);
                }
                return;
            }
        }
        throw invalidOpenApiSecurity("Protected operation " + openApiRouteKey(method, path)
                + " references unsupported security scheme '" + unsupportedScheme + "'");
    }

    private static void putOpenApiAuthorizerIdentitySource(Map<String, Object> request, JsonNode definition) {
        JsonNode identitySource = definition.get("identitySource");
        if (identitySource == null || identitySource.isNull()) {
            return;
        }
        if (identitySource.isString()) {
            request.put("identitySource", JsonNodes.asText(identitySource));
            return;
        }
        request.put("identitySource", openApiStringList(identitySource, "authorizer identitySource"));
    }

    private static void putOpenApiAuthorizerValue(Map<String, Object> request, String requestKey,
                                                  JsonNode definition, String definitionKey) {
        JsonNode value = definition.get(definitionKey);
        if (value == null || value.isNull()) {
            return;
        }
        if (value.isString()) {
            request.put(requestKey, JsonNodes.asText(value));
        } else if (value.isBoolean()) {
            request.put(requestKey, value.booleanValue());
        } else if (value.isIntegralNumber()) {
            request.put(requestKey, JsonNodes.intValue(value));
        } else {
            throw invalidOpenApiSecurity(definitionKey + " has an invalid value");
        }
    }

    private static List<String> openApiStringList(JsonNode value, String fieldName) {
        if (value == null || value.isNull()) {
            return List.of();
        }
        if (!value.isArray()) {
            throw invalidOpenApiSecurity(fieldName + " must be an array of strings");
        }
        List<String> values = new ArrayList<>();
        for (JsonNode element : value) {
            if (!element.isString()) {
                throw invalidOpenApiSecurity(fieldName + " must be an array of strings");
            }
            values.add(JsonNodes.asText(element));
        }
        return values;
    }

    private static AwsException invalidOpenApiSecurity(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private void deleteBodyResources(StackResource r, String region, String apiId) {
        deleteBodyResources(region, apiId, bodyResources(r));
        r.getAttributes().remove(BODY_ROUTE_IDS_ATTR);
        r.getAttributes().remove(BODY_INTEGRATION_IDS_ATTR);
        r.getAttributes().remove(BODY_AUTHORIZER_IDS_ATTR);
    }

    private void deleteBodyResources(String region, String apiId, BodyResources resources) {
        for (String routeId : resources.routeIds()) {
            deleteRouteIfPresent(region, apiId, routeId);
        }
        for (String integrationId : resources.integrationIds()) {
            deleteIntegrationIfPresent(region, apiId, integrationId);
        }
        for (String authorizerId : resources.authorizerIds()) {
            deleteAuthorizerIfPresent(region, apiId, authorizerId);
        }
    }

    private ApiChildren snapshotBodyResources(StackResource r, String region, String apiId) {
        List<Route> routes = new ArrayList<>();
        for (String routeId : bodyResourceIds(r, BODY_ROUTE_IDS_ATTR)) {
            try {
                routes.add(apiGatewayV2Service.getRoute(region, apiId, routeId));
            } catch (AwsException e) {
                if (e.getHttpStatus() != 404) {
                    throw e;
                }
            }
        }
        List<Integration> integrations = new ArrayList<>();
        for (String integrationId : bodyResourceIds(r, BODY_INTEGRATION_IDS_ATTR)) {
            try {
                integrations.add(apiGatewayV2Service.getIntegration(region, apiId, integrationId));
            } catch (AwsException e) {
                if (e.getHttpStatus() != 404) {
                    throw e;
                }
            }
        }
        List<Authorizer> authorizers = new ArrayList<>();
        for (String authorizerId : bodyResourceIds(r, BODY_AUTHORIZER_IDS_ATTR)) {
            try {
                authorizers.add(apiGatewayV2Service.getAuthorizer(region, apiId, authorizerId));
            } catch (AwsException e) {
                if (e.getHttpStatus() != 404) {
                    throw e;
                }
            }
        }
        return new ApiChildren(routes, integrations, authorizers);
    }

    private void rollbackBodyReplacement(StackResource r, String region, String apiId,
                                         BodyResources replacement, ApiChildren previous,
                                         RuntimeException failure) {
        List<RuntimeException> cleanupFailures = cleanupBodyResources(region, apiId, replacement);

        if (previous != null) {
            storeBodyResources(r, previous.ids());
        }
        if (!cleanupFailures.isEmpty()) {
            cleanupFailures.forEach(failure::addSuppressed);
            retainBodyResourceIds(r, replacement);
        }
        if (previous == null) {
            return;
        }
        try {
            restoreChildren(region, apiId, previous, replacement.routeIds());
        } catch (RuntimeException restoreFailure) {
            failure.addSuppressed(restoreFailure);
            String reason = restoreFailure.getMessage() != null
                    ? restoreFailure.getMessage()
                    : restoreFailure.getClass().getSimpleName();
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, reason);
        }
    }

    /** Puts children back under their ids; a route with the key of one of {@code replaceableRouteIds} displaces it. */
    private void restoreChildren(String region, String apiId, ApiChildren children,
                                 List<String> replaceableRouteIds) {
        // Routes refer to integrations and authorizers, so restore both before their routes.
        for (Authorizer authorizer : children.authorizers()) {
            apiGatewayV2Service.restoreAuthorizer(region, apiId, authorizer);
        }
        for (Integration integration : children.integrations()) {
            apiGatewayV2Service.restoreIntegration(region, apiId, integration);
        }
        for (Route route : children.routes()) {
            apiGatewayV2Service.restoreRoute(region, apiId, route, replaceableRouteIds);
        }
    }

    private List<RuntimeException> cleanupBodyResources(String region, String apiId, BodyResources resources) {
        List<RuntimeException> failures = new ArrayList<>();
        for (String routeId : resources.routeIds()) {
            try {
                deleteRouteIfPresent(region, apiId, routeId);
            } catch (RuntimeException e) {
                failures.add(e);
            }
        }
        for (String integrationId : resources.integrationIds()) {
            try {
                deleteIntegrationIfPresent(region, apiId, integrationId);
            } catch (RuntimeException e) {
                failures.add(e);
            }
        }
        for (String authorizerId : resources.authorizerIds()) {
            try {
                deleteAuthorizerIfPresent(region, apiId, authorizerId);
            } catch (RuntimeException e) {
                failures.add(e);
            }
        }
        return failures;
    }

    private void retainBodyResourceIds(StackResource r, BodyResources resources) {
        retainBodyResourceIds(r, BODY_ROUTE_IDS_ATTR, resources.routeIds());
        retainBodyResourceIds(r, BODY_INTEGRATION_IDS_ATTR, resources.integrationIds());
        retainBodyResourceIds(r, BODY_AUTHORIZER_IDS_ATTR, resources.authorizerIds());
    }

    private static void retainBodyResourceIds(StackResource r, String attributeName, List<String> resourceIds) {
        LinkedHashSet<String> retained = new LinkedHashSet<>(bodyResourceIds(r, attributeName));
        retained.addAll(resourceIds);
        storeBodyResourceIds(r, attributeName, new ArrayList<>(retained));
    }

    private static List<String> bodyResourceIds(StackResource r, String attributeName) {
        String ids = r.getAttributes().get(attributeName);
        return ids == null || ids.isBlank() ? List.of() : Arrays.asList(ids.split(","));
    }

    private static void storeBodyResourceIds(StackResource r, String attributeName, List<String> resourceIds) {
        if (resourceIds.isEmpty()) {
            r.getAttributes().remove(attributeName);
        } else {
            r.getAttributes().put(attributeName, String.join(",", resourceIds));
        }
    }

    private void deleteRouteIfPresent(String region, String apiId, String routeId) {
        try {
            apiGatewayV2Service.deleteRoute(region, apiId, routeId);
        } catch (AwsException e) {
            if (e.getHttpStatus() != 404) {
                throw e;
            }
        }
    }

    private void deleteIntegrationIfPresent(String region, String apiId, String integrationId) {
        try {
            apiGatewayV2Service.deleteIntegration(region, apiId, integrationId);
        } catch (AwsException e) {
            if (e.getHttpStatus() != 404) {
                throw e;
            }
        }
    }

    private void deleteAuthorizerIfPresent(String region, String apiId, String authorizerId) {
        try {
            apiGatewayV2Service.deleteAuthorizer(region, apiId, authorizerId);
        } catch (AwsException e) {
            if (e.getHttpStatus() != 404) {
                throw e;
            }
        }
    }

    private record BodyResources(List<String> routeIds, List<String> integrationIds,
                                 List<String> authorizerIds) {

        private BodyResources without(BodyResources kept) {
            return new BodyResources(minus(routeIds, kept.routeIds), minus(integrationIds, kept.integrationIds),
                    minus(authorizerIds, kept.authorizerIds));
        }

        private static List<String> minus(List<String> ids, List<String> kept) {
            return ids.stream().filter(id -> !kept.contains(id)).toList();
        }
    }

    /** Children of an API as the service holds them, for a rollback; written into an update's snapshot as JSON. */
    @RegisterForReflection
    record ApiChildren(List<Route> routes, List<Integration> integrations, List<Authorizer> authorizers) {

        private BodyResources ids() {
            return new BodyResources(routes.stream().map(Route::getRouteId).toList(),
                    integrations.stream().map(Integration::getIntegrationId).toList(),
                    authorizers.stream().map(Authorizer::getAuthorizerId).toList());
        }
    }

    private record OpenApiAuthorizerBinding(String authorizationType, String authorizerId) {}

    private static final class BodyMaterializationException extends RuntimeException {
        private final transient BodyResources resources;

        private BodyMaterializationException(RuntimeException cause, BodyResources resources) {
            super(cause.getMessage(), cause);
            this.resources = resources;
        }

        private BodyResources resources() {
            return resources;
        }
    }

    private static boolean isHttpApiOperation(String method) {
        return switch (method.toLowerCase(Locale.ROOT)) {
            case "get", "put", "post", "delete", "options", "head", "patch", "trace",
                    "x-amazon-apigateway-any-method" -> true;
            default -> false;
        };
    }

    private static String openApiRouteKey(String method, String path) {
        String routeMethod = "x-amazon-apigateway-any-method".equals(method) ? "ANY"
                : method.toUpperCase(Locale.ROOT);
        return routeMethod + " " + path;
    }

    private static int openApiTimeout(JsonNode timeout) {
        try {
            return Integer.parseInt(JsonNodes.asText(timeout));
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", "timeoutInMillis must be an integer", 400);
        }
    }

    private static void putOpenApiIntegrationValue(Map<String, Object> request, String requestKey,
                                                   JsonNode integration, String openApiKey) {
        String value = textOrNull(integration, openApiKey);
        if (value != null) {
            request.put(requestKey, value);
        }
    }

    private Map<String, String> parseTags(JsonNode tagsNode, CloudFormationTemplateEngine engine) {
        Map<String, String> out = new HashMap<>();
        if (tagsNode == null || tagsNode.isNull()) {
            return out;
        }
        JsonNode resolved = engine.resolveNode(tagsNode);
        if (!resolved.isObject()) {
            return out;
        }
        resolved.properties().forEach(e -> out.put(e.getKey(), JsonNodes.asText(e.getValue(), "")));
        return out;
    }

    private Map<String, Object> parseCors(JsonNode corsNode, ProvisionContext ctx) {
        if (corsNode == null || corsNode.isNull()) {
            return null;
        }
        Map<String, Object> settings = corsSettings(ctx.engine().resolveNode(corsNode));
        if (settings != null && settings.containsKey("maxAge")) {
            // A reference to a parameter resolves to text.
            settings.put("maxAge", ctx.resolveOptionalInt(ctx.engine().resolveNode(corsNode), "MaxAge"));
        }
        return settings;
    }

    /**
     * Takes the endpoint settings of the document's servers. The endpoint is disabled when either the document or the
     * template's own property says so, and is left as it is when neither says anything.
     */
    private static void applyEndpointConfiguration(JsonNode body, Map<String, Object> request) {
        for (JsonNode server : body.path("servers")) {
            JsonNode configuration = server.path(ApiGatewayV2OpenApiImporter.EXT_ENDPOINT_CONFIGURATION);
            String disabled = textOrNull(configuration, "disableExecuteApiEndpoint");
            if (disabled != null) {
                request.merge("disableExecuteApiEndpoint", Boolean.parseBoolean(disabled),
                        (one, other) -> (Boolean) one || (Boolean) other);
            }
            if (request.get("ipAddressType") == null) {
                request.put("ipAddressType", textOrNull(configuration, "ipAddressType"));
            }
        }
    }

    private static Map<String, Object> corsSettings(JsonNode resolved) {
        if (!resolved.isObject()) {
            return null;
        }
        Map<String, Object> out = new HashMap<>();
        resolved.properties().forEach(e -> {
            String key = e.getKey();
            String camel = key.isEmpty() || !Character.isUpperCase(key.charAt(0))
                    ? key
                    : Character.toLowerCase(key.charAt(0)) + key.substring(1);
            JsonNode v = e.getValue();
            if (v.isArray()) {
                List<String> list = new ArrayList<>();
                v.forEach(item -> list.add(JsonNodes.asText(item)));
                out.put(camel, list);
            } else if (v.isBoolean()) {
                out.put(camel, v.booleanValue());
            } else if (v.isNumber()) {
                out.put(camel, v.numberValue());
            } else if (!v.isNull()) {
                out.put(camel, JsonNodes.asText(v));
            }
        });
        return out;
    }

    // ── Authorizer ─────────────────────────────────────────────────────────────

    private List<String> resolveIdentitySource(JsonNode props, String source, CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(source) || props.get(source).isNull()) {
            return List.of();
        }
        JsonNode resolved = engine.resolveNode(props.get(source));
        if (resolved == null) {
            return List.of();
        }
        if (resolved.isString()) {
            return List.of(JsonNodes.asText(resolved));
        }
        if (!resolved.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        resolved.forEach(v -> values.add(JsonNodes.asText(v)));
        return values;
    }

    private void provisionAuthorizer(StackResource r, JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "ApiId");
        Map<String, Object> req = new HashMap<>();
        req.put("name", ctx.resolveOptional(props, "Name"));
        req.put("authorizerType", ctx.resolveOptional(props, "AuthorizerType"));
        req.put("identitySource", resolveIdentitySource(props, "IdentitySource", engine));
        req.put("authorizerUri", ctx.resolveOptional(props, "AuthorizerUri"));
        req.put("authorizerCredentialsArn", ctx.resolveOptional(props, "AuthorizerCredentialsArn"));
        req.put("authorizerPayloadFormatVersion", ctx.resolveOptional(props, "AuthorizerPayloadFormatVersion"));
        req.put("identityValidationExpression", ctx.resolveOptionalWritten(props, "IdentityValidationExpression"));

        String ttl = ctx.resolveOptional(props, "AuthorizerResultTtlInSeconds");
        if (ttl != null) {
            try {
                req.put("authorizerResultTtlInSeconds", Integer.parseInt(ttl));
            } catch (NumberFormatException ignored) {
                throw new AwsException("ValidationError",
                        "AuthorizerResultTtlInSeconds must be an integer", 400);
            }
        }
        String simpleResponses = ctx.resolveOptional(props, "EnableSimpleResponses");
        if (simpleResponses != null) {
            req.put("enableSimpleResponses", simpleResponses);
        }

        JsonNode jwtConfigNode = props != null ? props.get("JwtConfiguration") : null;
        if (jwtConfigNode != null && !jwtConfigNode.isNull()) {
            Map<String, Object> jwtConfig = new HashMap<>();
            jwtConfig.put("audience", resolveStringListOrEmpty(jwtConfigNode, "Audience", engine));
            jwtConfig.put("issuer", ctx.resolveOptional(jwtConfigNode, "Issuer"));
            req.put("jwtConfiguration", jwtConfig);
        }

        r.getAttributes().remove(AUTHORIZER_SNAPSHOT);
        r.getAttributes().remove(CfnRollback.API_AUTHORIZER_UPDATE_SNAPSHOT_ATTR);
        String authorizerId;
        if (ctx.isUpdate() && !replacingChild(r, apiId, ctx)) {
            authorizerId = ctx.priorPhysicalId();
            Set<String> dropped = ctx.changes(AUTHORIZER, props).dropped();
            rememberAuthorizer(r, region, apiId, authorizerId);
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> rollbackAuthorizerUpdate(r),
                    () -> updateAuthorizer(region, apiId, authorizerId, req, dropped));

        } else {
            ctx.requireCreate(r, props);
            authorizerId = apiGatewayV2Service.createAuthorizer(region, apiId, req).getAuthorizerId();
        }
        r.setPhysicalId(authorizerId);
        r.getAttributes().put("AuthorizerId", authorizerId);
        r.getAttributes().put("ApiId", apiId);
    }

    private void rememberAuthorizer(StackResource resource, String region, String apiId, String authorizerId) {
        Authorizer prior = apiGatewayV2Service.getAuthorizer(region, apiId, authorizerId);
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("apiId", apiId);
        snapshot.set("authorizer", objectMapper.valueToTree(prior));
        resource.getAttributes().put(AUTHORIZER_SNAPSHOT, snapshot.toString());
    }

    private void updateAuthorizer(String region, String apiId, String authorizerId, Map<String, Object> req,
                                  Set<String> dropped) {
        Authorizer authorizer = apiGatewayV2Service.updateAuthorizer(region, apiId, authorizerId, req);
        if (dropped.contains("AuthorizerUri") || dropped.contains("AuthorizerPayloadFormatVersion")
                || dropped.contains("JwtConfiguration") || dropped.contains("AuthorizerResultTtlInSeconds")
                || dropped.contains("EnableSimpleResponses") || dropped.contains("AuthorizerCredentialsArn")) {
            // UpdateAuthorizer keeps a field it is not given, so a dropped one is cleared here and
            // the others keep what the update left, a value set outside the stack included.
            boolean requestAuthorizer = "REQUEST".equals(authorizer.getAuthorizerType());
            boolean httpRequestAuthorizer = requestAuthorizer
                    && "HTTP".equals(apiGatewayV2Service.getApi(region, apiId).getProtocolType());
            boolean jwtAuthorizer = "JWT".equals(authorizer.getAuthorizerType());
            apiGatewayV2Service.replaceAuthorizerSettings(region, apiId, authorizerId,
                    dropped.contains("AuthorizerUri") && !requestAuthorizer ? null : authorizer.getAuthorizerUri(),
                    dropped.contains("AuthorizerPayloadFormatVersion") && !httpRequestAuthorizer
                            ? null : authorizer.getAuthorizerPayloadFormatVersion(),
                    dropped.contains("JwtConfiguration") && !jwtAuthorizer ? null : authorizer.getJwtConfiguration(),
                    dropped.contains("AuthorizerResultTtlInSeconds")
                            ? null : authorizer.getAuthorizerResultTtlInSeconds(),
                    dropped.contains("EnableSimpleResponses")
                            ? null : authorizer.getEnableSimpleResponses(),
                    dropped.contains("AuthorizerCredentialsArn") ? null : authorizer.getAuthorizerCredentialsArn());
        }
    }

    private boolean rollbackAuthorizerUpdate(StackResource resource) {
        String snapshotKey = resource.getAttributes().containsKey(AUTHORIZER_SNAPSHOT)
                ? AUTHORIZER_SNAPSHOT : CfnRollback.API_AUTHORIZER_UPDATE_SNAPSHOT_ATTR;
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, snapshotKey);
        if (snapshot == null) {
            return false;
        }
        Authorizer prior = objectMapper.convertValue(snapshot.required("authorizer"), Authorizer.class);
        apiGatewayV2Service.restoreAuthorizer(JsonNodes.asText(snapshot.required("region")),
                JsonNodes.asText(snapshot.required("apiId")), prior);
        resource.getAttributes().remove(snapshotKey);
        return true;
    }

    // ── Route ────────────────────────────────────────────────────────────────

    private void provisionRoute(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "ApiId");
        Map<String, Object> req = new HashMap<>();
        req.put("routeKey", ctx.resolveOptional(props, "RouteKey"));
        req.put("authorizationType", ctx.resolveOrDefault(props, "AuthorizationType", NO_AUTHORIZATION));
        req.put("authorizerId", ctx.resolveOptional(props, "AuthorizerId"));
        // Always present (empty when the property is absent) so an UpdateStack that removes
        // AuthorizationScopes from the template clears the route's scopes instead of keeping them.
        req.put("authorizationScopes", resolveStringListOrEmpty(props, "AuthorizationScopes", ctx.engine()));
        req.put("target", ctx.resolveOptional(props, "Target"));
        // UpdateRoute keeps a field it is given no value for, so an update that drops one of these leaves it.
        req.put("apiKeyRequired", ctx.resolveOptionalBoolean(props, "ApiKeyRequired"));
        req.put("modelSelectionExpression", ctx.resolveOptionalWritten(props, "ModelSelectionExpression"));
        req.put("operationName", ctx.resolveOptionalWritten(props, "OperationName"));
        req.put("routeResponseSelectionExpression",
                ctx.resolveOptionalWritten(props, "RouteResponseSelectionExpression"));
        req.put("requestModels", resolveStringMap(props, "RequestModels", ctx.engine()));
        req.put("requestParameters",
                parameterConstraints(objectOrNull(props, "RequestParameters", ctx.engine()), ctx));

        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(ROUTE_SNAPSHOT);
        String routeId;
        if (!ctx.isUpdate() || replacingChild(r, apiId, ctx)) {
            ctx.requireCreate(r, props);
            routeId = apiGatewayV2Service.createRoute(region, apiId, req).getRouteId();
        } else {
            routeId = r.getPhysicalId();
            Set<String> dropped = ctx.changes(ROUTE, props).dropped();
            checkDefaultAuthorization(r, region, apiId, routeId, ctx.resolveOptional(props, "AuthorizationType"), ctx);
            rememberRoute(r, region, apiId, routeId);
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> rollbackRouteUpdate(r),
                    () -> updateRoute(region, apiId, routeId, req, dropped));
        }
        r.setPhysicalId(routeId);
        r.getAttributes().put("RouteId", routeId);
        r.getAttributes().put("ApiId", apiId);
    }

    /**
     * UpdateRoute is given NONE where the template has no AuthorizationType or a blank one, and so is the one that
     * undoes an update giving a route its first.
     *
     * @param type the template's
     */
    private void checkDefaultAuthorization(StackResource r, String region, String apiId, String routeId, String type,
                                           ProvisionContext ctx) {
        boolean open = NO_AUTHORIZATION.equals(Objects.requireNonNullElse(
                apiGatewayV2Service.getRoute(region, apiId, routeId).getAuthorizationType(), NO_AUTHORIZATION));
        ObjectNode request = objectMapper.createObjectNode().put("ApiId", apiId).put("RouteId", routeId)
                .put("authorizationType", NO_AUTHORIZATION);
        boolean opens = type == null || type.isBlank();
        if (opens && !open) {
            ctx.requireUpdateCall(r, "apigateway:UpdateRoute", request);
        } else if (open && !opens && !NO_AUTHORIZATION.equals(type)) {
            ctx.undoneBy(r, "apigateway:UpdateRoute", request);
        }
    }

    private void updateRoute(String region, String apiId, String routeId, Map<String, Object> req,
                             Set<String> dropped) {
        Route route = apiGatewayV2Service.updateRoute(region, apiId, routeId, req);
        if (dropped.contains("AuthorizerId") || dropped.contains("Target")) {
            // UpdateRoute keeps a field it is not given, so a dropped one is cleared here and the
            // other keeps what the update left, a value set outside the stack included.
            // A route that stays JWT or CUSTOM keeps its authorizer: without it the route would be
            // served without any authorizer.
            String type = route.getAuthorizationType();
            boolean protectedRoute = "JWT".equalsIgnoreCase(type) || "CUSTOM".equalsIgnoreCase(type);
            apiGatewayV2Service.replaceRouteLinks(region, apiId, routeId,
                    dropped.contains("AuthorizerId") && !protectedRoute ? null : route.getAuthorizerId(),
                    dropped.contains("Target") ? null : route.getTarget());
        }
    }

    /** The constraints of each request parameter, by its {@code route.request.*} name. */
    private static Map<String, Object> parameterConstraints(JsonNode parameters, ProvisionContext ctx) {
        if (parameters == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (String name : parameters.propertyNames()) {
            JsonNode constraints = objectOrNull(parameters, name, ctx.engine());
            if (constraints != null) {
                Map<String, Object> parameter = new HashMap<>();
                parameter.put("required", ctx.resolveOptionalBoolean(constraints, "Required"));
                out.put(name, parameter);
            }
        }
        return out;
    }

    private void rememberRoute(StackResource resource, String region, String apiId, String routeId) {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("apiId", apiId);
        snapshot.set("route", objectMapper.valueToTree(apiGatewayV2Service.getRoute(region, apiId, routeId)));
        resource.getAttributes().put(ROUTE_SNAPSHOT, snapshot.toString());
    }

    /** Puts the route back from the snapshot taken before an in-place update. */
    private boolean rollbackRouteUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, ROUTE_SNAPSHOT);
        if (snapshot == null) {
            return false;
        }
        apiGatewayV2Service.restoreRoute(JsonNodes.asText(snapshot.required("region")),
                JsonNodes.asText(snapshot.required("apiId")),
                objectMapper.convertValue(snapshot.required("route"), Route.class));
        // Spent only once the restore succeeded, so a restore that throws can be tried again.
        resource.getAttributes().remove(ROUTE_SNAPSHOT);
        return true;
    }

    // ── Integration ──────────────────────────────────────────────────────────

    private void provisionIntegration(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "ApiId");
        Map<String, Object> req = new HashMap<>();
        String integrationSubtype = ctx.resolveOptional(props, "IntegrationSubtype");
        req.put("integrationType", ctx.resolveOptional(props, "IntegrationType"));
        req.put("integrationSubtype", integrationSubtype);
        req.put("integrationUri", ctx.resolveOptional(props, "IntegrationUri"));
        req.put("credentialsArn", ctx.resolveOptional(props, "CredentialsArn"));
        req.put("payloadFormatVersion", ctx.resolveOrDefault(props, "PayloadFormatVersion",
                ApiGatewayV2Service.defaultPayloadFormatVersion(integrationSubtype)));
        String connectionType = ctx.resolveOptional(props, "ConnectionType");
        String connectionId = ctx.resolveOptional(props, "ConnectionId");
        req.put("connectionType", connectionType);
        req.put("connectionId", connectionId);
        JsonNode tlsConfig = objectOrNull(props, "TlsConfig", ctx.engine());
        if (tlsConfig != null) {
            Map<String, Object> tls = new HashMap<>();
            tls.put("serverNameToVerify", ctx.resolveOptionalWritten(tlsConfig, "ServerNameToVerify"));
            req.put("tlsConfig", tls);
        }
        req.put("description", ctx.resolveOptional(props, "Description"));
        req.put("passthroughBehavior", ctx.resolveOptional(props, "PassthroughBehavior"));
        req.put("contentHandlingStrategy", ctx.resolveOptional(props, "ContentHandlingStrategy"));
        req.put("integrationMethod", ctx.resolveOrDefault(props, "IntegrationMethod", null));
        req.put("templateSelectionExpression",
                ctx.resolveOrDefault(props, "TemplateSelectionExpression", null));
        String timeout = ctx.resolveOrDefault(props, "TimeoutInMillis", null);
        int timeoutInMillis = 0;
        if (timeout != null) {
            try {
                timeoutInMillis = Integer.parseInt(timeout);
                req.put("timeoutInMillis", timeoutInMillis);
            } catch (NumberFormatException e) {
                throw new AwsException("ValidationError", "TimeoutInMillis must be an integer", 400);
            }
        }
        Map<String, String> requestParameters = resolveStringMap(props, "RequestParameters", ctx.engine());
        if (requestParameters != null) {
            req.put("requestParameters", requestParameters);
        }
        Map<String, Map<String, String>> responseParameters = resolveResponseParameters(props, ctx.engine());
        if (responseParameters != null) {
            req.put("responseParameters", responseParameters);
        }
        Map<String, String> requestTemplates = resolveStringMap(props, "RequestTemplates", ctx.engine());
        if (requestTemplates != null) {
            req.put("requestTemplates", requestTemplates);
        }
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(CfnRollback.INTEGRATION_CONNECTION_SNAPSHOT_ATTR);

        Integration integration;
        if (!ctx.isUpdate() || replacingChild(r, apiId, ctx)) {
            ctx.requireCreate(r, props);
            integration = apiGatewayV2Service.createIntegration(region, apiId, req);
        } else {
            Integration prior = apiGatewayV2Service.getIntegration(region, apiId, r.getPhysicalId());
            r.getAttributes().put(CfnRollback.INTEGRATION_CONNECTION_SNAPSHOT_ATTR,
                    integrationConnectionSnapshot(region, apiId, prior, req,
                            ctx.changes(INTEGRATION, props).dropped()));
            // Restore the tracked fields if a later part of this update fails.
            try {
                // A connection removed from the template is removed here too. INTERNET is the AWS default.
                apiGatewayV2Service.replaceIntegrationConnection(region, apiId, r.getPhysicalId(),
                        connectionType != null ? connectionType : "INTERNET", connectionId);
                // These fields are exactly what the template says: one it dropped is removed, and a
                // dropped TimeoutInMillis is 0, the value CreateIntegration stores when it is absent.
                apiGatewayV2Service.replaceIntegrationSettings(region, apiId, r.getPhysicalId(),
                        (String) req.get("integrationMethod"),
                        (String) req.get("templateSelectionExpression"), timeoutInMillis,
                        requestParameters, responseParameters, requestTemplates);
                if (integrationSubtype == null && prior.getIntegrationSubtype() != null) {
                    apiGatewayV2Service.replaceIntegrationSubtype(region, apiId, r.getPhysicalId(), null);
                }
                integration = apiGatewayV2Service.updateIntegration(region, apiId, r.getPhysicalId(), req);
                Set<String> dropped = ctx.changes(INTEGRATION, props).dropped();
                if (dropped.contains("CredentialsArn")) {
                    apiGatewayV2Service.replaceIntegrationCredentials(region, apiId, r.getPhysicalId(), null);
                }
                boolean websocketMember = dropped.contains("PassthroughBehavior")
                        || dropped.contains("ContentHandlingStrategy");
                boolean websocket = websocketMember && isWebSocket(region, apiId);
                if (dropped.contains("Description") || websocket) {
                    apiGatewayV2Service.clearIntegrationMembers(region, apiId, r.getPhysicalId(),
                            dropped.contains("Description"),
                            websocket && dropped.contains("PassthroughBehavior"),
                            websocket && dropped.contains("ContentHandlingStrategy"));
                }
            } catch (RuntimeException failure) {
                // The stack skips rollbackUpdate for a resource whose own update failed, so undo it here.
                if (!ctx.mayUndo(r)) {
                    throw failure;
                }
                try {
                    rollbackIntegrationConnection(r);
                } catch (RuntimeException restoreFailure) {
                    r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                            "Could not roll back integration " + r.getPhysicalId() + ": "
                                    + restoreFailure.getMessage());
                    if (restoreFailure != failure) {
                        failure.addSuppressed(restoreFailure);
                    }
                }
                throw failure;
            }
        }
        r.setPhysicalId(integration.getIntegrationId());
        r.getAttributes().put("IntegrationId", integration.getIntegrationId());
        r.getAttributes().put("ApiId", apiId);
    }

    /**
     * The connection, settings, subtype and credentials the integration had before this update, and
     * whether the update also changes another field. UpdateIntegration keeps a field the request
     * leaves out, so only a value that is set and differs counts as a change.
     */
    private String integrationConnectionSnapshot(String region, String apiId, Integration prior,
                                                 Map<String, Object> req, Set<String> dropped) {
        boolean otherFieldChanged = changes(req.get("integrationType"), prior.getIntegrationType())
                || removes(dropped, "Description", prior.getDescription())
                || removes(dropped, "PassthroughBehavior", prior.getPassthroughBehavior())
                || removes(dropped, "ContentHandlingStrategy", prior.getContentHandlingStrategy())
                || changes(req.get("integrationUri"), prior.getIntegrationUri())
                || changes(req.get("payloadFormatVersion"), prior.getPayloadFormatVersion())
                || changes(req.get("description"), prior.getDescription())
                || ((req.get("passthroughBehavior") != null || req.get("contentHandlingStrategy") != null)
                    && isWebSocket(region, apiId)
                    && (changes(req.get("passthroughBehavior"), prior.getPassthroughBehavior())
                        || changes(req.get("contentHandlingStrategy"), prior.getContentHandlingStrategy())));
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("apiId", apiId);
        snapshot.put("connectionType", prior.getConnectionType());
        snapshot.put("connectionId", prior.getConnectionId());
        snapshot.put("integrationMethod", prior.getIntegrationMethod());
        snapshot.put("templateSelectionExpression", prior.getTemplateSelectionExpression());
        snapshot.put("timeoutInMillis", prior.getTimeoutInMillis());
        snapshot.set("requestParameters", objectMapper.valueToTree(prior.getRequestParameters()));
        snapshot.set("responseParameters", objectMapper.valueToTree(prior.getResponseParameters()));
        snapshot.set("requestTemplates", objectMapper.valueToTree(prior.getRequestTemplates()));
        snapshot.put("integrationSubtype", prior.getIntegrationSubtype());
        snapshot.put("credentialsArn", prior.getCredentialsArn());
        snapshot.set("tlsConfig", objectMapper.valueToTree(prior.getTlsConfig()));
        snapshot.put("otherFieldChanged", otherFieldChanged);
        return snapshot.toString();
    }

    // UpdateIntegration applies PassthroughBehavior and ContentHandlingStrategy on WebSocket APIs only.
    private boolean isWebSocket(String region, String apiId) {
        return "WEBSOCKET".equals(apiGatewayV2Service.getApi(region, apiId).getProtocolType());
    }

    private static boolean removes(Set<String> dropped, String property, String current) {
        return current != null && dropped.contains(property);
    }

    private static boolean changes(Object requested, String current) {
        return requested != null && !requested.equals(current);
    }

    /**
     * Puts the connection, settings and credentials back from the snapshot taken before the update. Answers
     * true only when the update changed nothing else: this provisioner keeps no copy of the other
     * fields, so the stack must still report that their rollback is not implemented.
     */
    private boolean rollbackIntegrationConnection(StackResource resource) {
        String raw = resource.getAttributes().get(CfnRollback.INTEGRATION_CONNECTION_SNAPSHOT_ATTR);
        if (raw == null) {
            return false;
        }
        JsonNode snapshot;
        try {
            snapshot = objectMapper.readTree(raw);
        } catch (JacksonException e) {
            LOG.errorv("Could not parse integration connection snapshot for {0}: {1}",
                    resource.getLogicalId(), e.getMessage());
            return false;
        }
        apiGatewayV2Service.replaceIntegrationConnection(JsonNodes.asText(snapshot.path("region")),
                JsonNodes.asText(snapshot.path("apiId")), resource.getPhysicalId(),
                textOrNull(snapshot, "connectionType"), textOrNull(snapshot, "connectionId"));
        apiGatewayV2Service.replaceIntegrationSettings(JsonNodes.asText(snapshot.path("region")),
                JsonNodes.asText(snapshot.path("apiId")), resource.getPhysicalId(),
                textOrNull(snapshot, "integrationMethod"), textOrNull(snapshot, "templateSelectionExpression"),
                JsonNodes.asInt(snapshot.path("timeoutInMillis"), 0), stringMapOrNull(snapshot.path("requestParameters")),
                responseParametersOrNull(snapshot.path("responseParameters")),
                stringMapOrNull(snapshot.path("requestTemplates")));
        if (snapshot.has("integrationSubtype")) {
            apiGatewayV2Service.replaceIntegrationSubtype(JsonNodes.asText(snapshot.path("region")),
                    JsonNodes.asText(snapshot.path("apiId")), resource.getPhysicalId(),
                    textOrNull(snapshot, "integrationSubtype"));
        }
        if (snapshot.has("credentialsArn")) {
            apiGatewayV2Service.replaceIntegrationCredentials(JsonNodes.asText(snapshot.path("region")),
                    JsonNodes.asText(snapshot.path("apiId")), resource.getPhysicalId(),
                    textOrNull(snapshot, "credentialsArn"));
        }
        if (snapshot.has("tlsConfig")) {
            apiGatewayV2Service.replaceIntegrationTlsConfig(JsonNodes.asText(snapshot.path("region")),
                    JsonNodes.asText(snapshot.path("apiId")), resource.getPhysicalId(),
                    objectMapper.convertValue(snapshot.get("tlsConfig"), Integration.TlsConfig.class));
        }
        // Spent only once the restore succeeded, so a restore that throws can be tried again.
        resource.getAttributes().remove(CfnRollback.INTEGRATION_CONNECTION_SNAPSHOT_ATTR);
        return !JsonNodes.asBoolean(snapshot.path("otherFieldChanged"), false);
    }

    private static Map<String, String> stringMapOrNull(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        node.properties().iterator().forEachRemaining(e -> out.put(e.getKey(), JsonNodes.asText(e.getValue())));
        return out;
    }

    private Map<String, Map<String, String>> responseParametersOrNull(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        return objectMapper.convertValue(node, new TypeReference<Map<String, Map<String, String>>>() {});
    }

    // ── Stage ────────────────────────────────────────────────────────────────

    private void provisionStage(StackResource r, JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "ApiId");
        String stageName = ctx.resolveOptional(props, "StageName");

        Map<String, Object> req = new HashMap<>();
        req.put("stageName", stageName);
        req.put("autoDeploy", ctx.resolveOrDefault(props, "AutoDeploy", "false"));
        Map<String, String> stageVariables = parseStageVariables(props, engine);
        if (stageVariables == null && ctx.changes(STAGE, props).dropped().contains("StageVariables")) {
            // The service replaces the variables on a non-null map, so an empty one clears them.
            stageVariables = new LinkedHashMap<>();
        }
        if (stageVariables != null) {
            req.put("stageVariables", stageVariables);
        }
        // The service keeps a field it is given no value for, so an update that drops one of these leaves it.
        req.put("deploymentId", ctx.resolveOptionalWritten(props, "DeploymentId"));
        req.put("description", ctx.resolveOptionalWritten(props, "Description"));
        req.put("clientCertificateId", ctx.resolveOptionalWritten(props, "ClientCertificateId"));
        req.put("accessLogSettings", accessLogSettings(objectOrNull(props, "AccessLogSettings", engine), ctx));
        req.put("defaultRouteSettings", routeSettings(objectOrNull(props, "DefaultRouteSettings", engine), ctx));
        req.put("routeSettings", routeSettingsByKey(objectOrNull(props, "RouteSettings", engine), ctx));
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(STAGE_SNAPSHOT);
        if (!ctx.isUpdate() || replacingChild(r, apiId, ctx)
                || stageName != null && !stageName.equals(ctx.priorPhysicalId())) {
            req.put("tags", tags);
            ctx.requireCreate(r, props);
            apiGatewayV2Service.createStage(region, apiId, req);
            r.setPhysicalId(stageName);
        } else {
            String stage = r.getPhysicalId();
            boolean reconcilesTags = !tags.isEmpty() || ctx.changes(STAGE, props).dropped().contains("Tags");
            rememberStage(r, region, apiId, stage);
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> rollbackStageUpdate(r), () -> {
                if (reconcilesTags && !ctx.leavesTags(r)) {
                    reconcileTags(ApiGatewayResourceType.API.resource(apiId)
                            + ApiGatewayResourceType.STAGE.resource(stage), region, tags);
                }
                if (!ctx.changesTagsAlone(r)) {
                    apiGatewayV2Service.updateStage(region, apiId, stage, req);
                }
            });
        }
        r.getAttributes().put("ApiId", apiId);
    }

    private static Map<String, Object> accessLogSettings(JsonNode settings, ProvisionContext ctx) {
        if (settings == null) {
            return null;
        }
        Map<String, Object> out = new HashMap<>();
        out.put("destinationArn", ctx.resolveOptionalWritten(settings, "DestinationArn"));
        out.put("format", ctx.resolveOptionalWritten(settings, "Format"));
        return out;
    }

    private static Map<String, Object> routeSettings(JsonNode settings, ProvisionContext ctx) {
        if (settings == null) {
            return null;
        }
        Map<String, Object> out = new HashMap<>();
        out.put("detailedMetricsEnabled", ctx.resolveOptionalBoolean(settings, "DetailedMetricsEnabled"));
        out.put("dataTraceEnabled", ctx.resolveOptionalBoolean(settings, "DataTraceEnabled"));
        out.put("loggingLevel", ctx.resolveOptionalWritten(settings, "LoggingLevel"));
        out.put("throttlingBurstLimit", ctx.resolveOptionalInt(settings, "ThrottlingBurstLimit"));
        String rateLimit = ctx.resolveOptionalWritten(settings, "ThrottlingRateLimit");
        if (rateLimit != null) {
            try {
                out.put("throttlingRateLimit", new BigDecimal(rateLimit.trim()));
            } catch (NumberFormatException e) {
                throw new AwsException("ValidationError",
                        "Value of property ThrottlingRateLimit must be a number.", 400);
            }
        }
        return out;
    }

    /** The settings of each route the stage overrides, by route key. */
    private static Map<String, Object> routeSettingsByKey(JsonNode settings, ProvisionContext ctx) {
        if (settings == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (String routeKey : settings.propertyNames()) {
            Map<String, Object> route = routeSettings(objectOrNull(settings, routeKey, ctx.engine()), ctx);
            if (route != null) {
                out.put(routeKey, route);
            }
        }
        return out;
    }

    /** The object a property holds once resolved, or null when it is absent or {@code AWS::NoValue}. */
    private static JsonNode objectOrNull(JsonNode props, String name, CloudFormationTemplateEngine engine) {
        JsonNode resolved = props == null ? null : engine.resolveNodeOmittingNoValue(props.get(name));
        if (resolved == null || resolved.isNull() || resolved.isMissingNode()) {
            return null;
        }
        CfnPropertyTypes.requireType(name, resolved, JsonNodeType.OBJECT);
        return resolved;
    }

    private void rememberStage(StackResource resource, String region, String apiId, String stageName) {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("apiId", apiId);
        snapshot.set("stage", objectMapper.valueToTree(apiGatewayV2Service.getStage(region, apiId, stageName)));
        resource.getAttributes().put(STAGE_SNAPSHOT, snapshot.toString());
    }

    /** Puts the stage back from the snapshot taken before an in-place update. */
    private boolean rollbackStageUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, STAGE_SNAPSHOT);
        if (snapshot == null) {
            return false;
        }
        apiGatewayV2Service.restoreStage(JsonNodes.asText(snapshot.required("region")),
                JsonNodes.asText(snapshot.required("apiId")),
                objectMapper.convertValue(snapshot.required("stage"), Stage.class));
        // Spent only once the restore succeeded, so a restore that throws can be tried again.
        resource.getAttributes().remove(STAGE_SNAPSHOT);
        return true;
    }

    // ── Deployment ───────────────────────────────────────────────────────────

    private void provisionDeployment(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String apiId = ctx.resolveOptional(props, "ApiId");
        String stageName = ctx.resolveOptional(props, "StageName");
        Map<String, Object> req = new HashMap<>();
        req.put("description", ctx.resolveOptional(props, "Description"));

        // A snapshot describes the operation in flight; one an earlier one left behind is stale.
        r.getAttributes().remove(DEPLOYMENT_SNAPSHOT);
        r.getAttributes().remove(CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR);
        if (ctx.isUpdate() && !replacingChild(r, apiId, ctx)) {
            // A deployment is a point-in-time snapshot: an update keeps it and changes only what is said about it.
            PropertyChanges.Kind stageChange = ctx.changes(DEPLOYMENT, props).kindOf("StageName");
            boolean associates = stageName != null && (stageChange == PropertyChanges.Kind.ADDED
                    || stageChange == PropertyChanges.Kind.CHANGED);
            String deploymentId = r.getPhysicalId();
            ObjectNode snapshot = deploymentSnapshot(region, apiId, deploymentId, associates ? stageName : null);
            snapshot.set("deployment",
                    objectMapper.valueToTree(apiGatewayV2Service.getDeployment(region, apiId, deploymentId)));
            r.getAttributes().put(DEPLOYMENT_SNAPSHOT, snapshot.toString());
            CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoDeployment(r, DEPLOYMENT_SNAPSHOT), () -> {
                apiGatewayV2Service.updateDeployment(region, apiId, deploymentId, req);
                if (associates) {
                    apiGatewayV2Service.updateStage(region, apiId, stageName, Map.of("deploymentId", deploymentId));
                }
            });
            return;
        }
        req.put("stageName", stageName);
        ObjectNode snapshot = deploymentSnapshot(region, apiId, null, stageName);
        ctx.requireCreate(r, props);
        Deployment deployment = apiGatewayV2Service.createDeployment(region, apiId, req);
        if (stageName != null) {
            snapshot.put("deploymentId", deployment.getDeploymentId());
            r.getAttributes().put(ctx.isUpdate() ? DEPLOYMENT_SNAPSHOT : CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR,
                    snapshot.toString());
        }
        r.setPhysicalId(deployment.getDeploymentId());
        r.getAttributes().put("DeploymentId", deployment.getDeploymentId());
        r.getAttributes().put("ApiId", apiId);
    }

    /** What undoes giving the stage {@code stageName}, null for none, the deployment {@code deploymentId}. */
    private ObjectNode deploymentSnapshot(String region, String apiId, String deploymentId, String stageName) {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("apiId", apiId);
        snapshot.put("deploymentId", deploymentId);
        if (stageName != null) {
            snapshot.put("stageName", stageName);
            snapshot.put("previousId",
                    apiGatewayV2Service.getStage(region, apiId, stageName).getDeploymentId());
        }
        return snapshot;
    }

    private boolean undoDeployment(StackResource resource, String snapshotKey) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, snapshotKey);
        if (snapshot == null) {
            return false;
        }
        String region = JsonNodes.asText(snapshot.required("region"));
        String apiId = JsonNodes.asText(snapshot.required("apiId"));
        if (snapshot.has("stageName")) {
            apiGatewayV2Service.restoreStageDeployment(region, apiId, JsonNodes.asText(snapshot.required("stageName")),
                    JsonNodes.asText(snapshot.required("deploymentId")), textOrNull(snapshot, "previousId"));
        }
        if (snapshot.has("deployment")) {
            apiGatewayV2Service.restoreDeployment(region, apiId,
                    objectMapper.convertValue(snapshot.required("deployment"), Deployment.class));
        }
        // Spent only once the restore succeeded, so a restore that throws can be tried again.
        resource.getAttributes().remove(snapshotKey);
        return true;
    }

    // ── VpcLink ──────────────────────────────────────────────────────────────

    /**
     * Creates the VPC link, or updates it in place when its subnets and security groups did not
     * change: on AWS only {@code Name} and {@code Tags} update without replacement. Any other change
     * creates a new link, and {@link ReplacementCleanup} deletes the old one after the update.
     */
    private void provisionVpcLink(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String name = ctx.resolveOptional(props, "Name");
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationError", VPC_LINK + " requires Name", 400);
        }
        List<String> subnetIds = ctx.resolveStringList(props, "SubnetIds");
        if (subnetIds.isEmpty()) {
            throw new AwsException("ValidationError", VPC_LINK + " requires SubnetIds", 400);
        }
        List<String> securityGroupIds = ctx.resolveStringList(props, "SecurityGroupIds");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(CfnRollback.VPC_LINK_UPDATE_SNAPSHOT_ATTR);
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());

        VpcLink prior = ctx.isUpdate() ? findVpcLink(region, ctx.priorPhysicalId()) : null;
        String vpcLinkId;
        if (prior != null && subnetIds.equals(listOrEmpty(prior.getSubnetIds()))
                && securityGroupIds.equals(listOrEmpty(prior.getSecurityGroupIds()))) {
            vpcLinkId = prior.getVpcLinkId();
            r.getAttributes().put(CfnRollback.VPC_LINK_UPDATE_SNAPSHOT_ATTR, vpcLinkSnapshot(prior, region));
            r.setPhysicalId(vpcLinkId);
            // Tags go first: the service refuses a reserved tag key, and refusing it before the
            // rename leaves the name as the stack last committed it.
            try {
                if (!ctx.leavesTags(r)) {
                    reconcileTags(ApiGatewayResourceType.VPC_LINK.resource(vpcLinkId), region, tags);
                }
                if (!ctx.changesTagsAlone(r)) {
                    apiGatewayV2Service.updateVpcLink(region, vpcLinkId, Map.of("name", name));
                }
            } catch (RuntimeException failure) {
                // The stack skips rollbackUpdate for a resource whose own update failed, so undo it here.
                if (!ctx.mayUndo(r)) {
                    throw failure;
                }
                try {
                    rollbackVpcLinkUpdate(r);
                } catch (RuntimeException restoreFailure) {
                    r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                            "Could not roll back the update of VPC link " + vpcLinkId + ": "
                                    + restoreFailure.getMessage());
                    if (restoreFailure != failure) {
                        failure.addSuppressed(restoreFailure);
                    }
                }
                throw failure;
            }
        } else {
            Map<String, Object> req = new HashMap<>();
            req.put("name", name);
            req.put("subnetIds", subnetIds);
            req.put("securityGroupIds", securityGroupIds);
            if (!tags.isEmpty()) {
                req.put("tags", tags);
            }
            ctx.requireCreate(r, props);
            vpcLinkId = apiGatewayV2Service.createVpcLink(region, req).getVpcLinkId();
        }
        r.setPhysicalId(vpcLinkId);
        r.getAttributes().put("VpcLinkId", vpcLinkId);
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    private VpcLink findVpcLink(String region, String vpcLinkId) {
        try {
            return apiGatewayV2Service.getVpcLink(region, vpcLinkId);
        } catch (AwsException e) {
            if (!"NotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            // The prior link is gone, so the update creates a new one.
            return null;
        }
    }

    private void reconcileTags(String arnResource, String region, Map<String, String> desired) {
        String arn = AwsArnUtils.Arn.of("apigateway", region, "", arnResource).toString();
        Map<String, String> current = apiGatewayV2Service.getTags(arn);
        // Only new or changed tags are sent: TagResource refuses a reserved key, even one the resource
        // already carries from its creation.
        Map<String, String> changed = new LinkedHashMap<>();
        desired.forEach((key, value) -> {
            if (!value.equals(current.get(key))) {
                changed.put(key, value);
            }
        });
        if (!changed.isEmpty()) {
            apiGatewayV2Service.tagResource(arn, changed);
        }
        List<String> stale = ProvisionContext.staleTagKeys(current, desired);
        if (!stale.isEmpty()) {
            apiGatewayV2Service.untagResource(arn, stale);
        }
    }

    private String vpcLinkSnapshot(VpcLink link, String region) {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("region", region);
        snapshot.put("name", link.getName());
        ObjectNode tags = snapshot.putObject("tags");
        if (link.getTags() != null) {
            link.getTags().forEach(tags::put);
        }
        return snapshot.toString();
    }

    /**
     * Puts the name and tags back from the snapshot taken before an in-place update. With no
     * snapshot, this update did not change the link.
     */
    private boolean rollbackVpcLinkUpdate(StackResource resource) {
        String raw = resource.getAttributes().get(CfnRollback.VPC_LINK_UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return true;
        }
        JsonNode snapshot;
        try {
            snapshot = objectMapper.readTree(raw);
        } catch (JacksonException e) {
            LOG.errorv("Could not parse VPC link update snapshot for {0}: {1}",
                    resource.getLogicalId(), e.getMessage());
            return false;
        }
        String region = JsonNodes.asText(snapshot.path("region"));
        Map<String, String> tags = new LinkedHashMap<>();
        snapshot.path("tags").properties().forEach(e -> tags.put(e.getKey(), JsonNodes.asText(e.getValue())));
        if (snapshot.path("name").isString()) {
            apiGatewayV2Service.updateVpcLink(region, resource.getPhysicalId(),
                    Map.of("name", JsonNodes.asText(snapshot.path("name"))));
        }
        reconcileTags(ApiGatewayResourceType.VPC_LINK.resource(resource.getPhysicalId()), region, tags);
        // Spent only once the restore succeeded, so a restore that throws can be tried again.
        resource.getAttributes().remove(CfnRollback.VPC_LINK_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    private static List<String> listOrEmpty(List<String> values) {
        return values == null ? List.of() : values;
    }

    // ── Local copies of shared utilities (still used by staying monolith types) ──

    private static String textOrNull(JsonNode node, String field) {
        return node != null && node.hasNonNull(field) ? JsonNodes.asText(node.path(field)) : null;
    }

    private List<String> resolveStringListOrEmpty(JsonNode props, String source,
                                                  CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(source) || props.get(source).isNull()) {
            return List.of();
        }
        JsonNode resolved = engine.resolveNode(props.get(source));
        if (resolved == null || !resolved.isArray()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        resolved.forEach(v -> values.add(JsonNodes.asText(v)));
        return values;
    }

    private Map<String, String> parseStageVariables(JsonNode props, CloudFormationTemplateEngine engine) {
        return resolveStringMap(props, "StageVariables", engine);
    }

    /**
     * Resolves an object property to a string map in template order, or null when absent or not an
     * object. An entry whose value is a selected {@code AWS::NoValue} is left out.
     */
    private static Map<String, String> resolveStringMap(JsonNode props, String name,
                                                        CloudFormationTemplateEngine engine) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        JsonNode resolved = engine.resolveNodeOmittingNoValue(props.get(name));
        if (resolved == null || !resolved.isObject()) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        resolved.properties().iterator().forEachRemaining(e -> out.put(e.getKey(), JsonNodes.asText(e.getValue())));
        return out;
    }

    /**
     * Resolves ResponseParameters from its template shape, a {@code ResponseParameters} list of
     * Destination and Source pairs under each status code, to the API's map of status code to
     * mappings, or null when absent or not an object.
     */
    private static Map<String, Map<String, String>> resolveResponseParameters(JsonNode props,
                                                                           CloudFormationTemplateEngine engine) {
        if (props == null || !props.has("ResponseParameters") || props.get("ResponseParameters").isNull()) {
            return null;
        }
        JsonNode resolved = engine.resolveNodeOmittingNoValue(props.get("ResponseParameters"));
        if (resolved == null || !resolved.isObject()) {
            return null;
        }
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        resolved.properties().iterator().forEachRemaining(statusCode -> {
            Map<String, String> mappings = new LinkedHashMap<>();
            statusCode.getValue().path("ResponseParameters").forEach(parameter ->
                    mappings.put(JsonNodes.asText(parameter.path("Destination")), JsonNodes.asText(parameter.path("Source"))));
            out.put(statusCode.getKey(), mappings);
        });
        return out;
    }
}
