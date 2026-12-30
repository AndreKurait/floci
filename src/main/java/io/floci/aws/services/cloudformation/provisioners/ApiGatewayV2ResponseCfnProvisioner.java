package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service.ResponseAddress;
import io.floci.aws.services.apigatewayv2.model.IntegrationResponse;
import io.floci.aws.services.apigatewayv2.model.RouteResponse;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * The responses of a WebSocket API's routes and integrations. {@code Ref} is the ID alone, so a delete looks up the API
 * and the route or integration that has the response.
 */
@ApplicationScoped
public class ApiGatewayV2ResponseCfnProvisioner implements CfnSnapshotUndo {

    private static final String ROUTE_RESPONSE = "AWS::ApiGatewayV2::RouteResponse";
    private static final String INTEGRATION_RESPONSE = "AWS::ApiGatewayV2::IntegrationResponse";
    private static final String SNAPSHOT = CfnRollback.APIGW_DESCRIPTIVE_UPDATE_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final ApiGatewayV2Service apiGateway;

    @Inject
    public ApiGatewayV2ResponseCfnProvisioner(ApiGatewayV2Service apiGateway) {
        this.apiGateway = apiGateway;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(ROUTE_RESPONSE, INTEGRATION_RESPONSE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        String type = r.getResourceType();
        boolean ofRoute = ROUTE_RESPONSE.equals(type);
        JsonNode given = CfnPropertyTypes.readValidated(type, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(type).readOnly());
        Map<String, Object> request = ofRoute
                ? request(given, "RouteResponseKey", "ModelSelectionExpression", "ResponseModels", "ResponseParameters")
                : request(given, "IntegrationResponseKey", "ContentHandlingStrategy", "TemplateSelectionExpression",
                        "ResponseTemplates", "ResponseParameters");
        String region = ctx.region();
        String api = given.path("ApiId").stringValue();
        String parent = (ofRoute ? given.path("RouteId") : given.path("IntegrationId")).stringValue();
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(type, props).requiresReplacement()) {
            updateInPlace(r, ctx, api, parent, request);
        } else if (ofRoute) {
            r.setPhysicalId(apiGateway.createRouteResponse(region, api, parent, request).getRouteResponseId());
        } else {
            r.setPhysicalId(apiGateway.createIntegrationResponse(region, api, parent, request)
                    .getIntegrationResponseId());
        }
        if (ofRoute) {
            r.getAttributes().put("RouteResponseId", r.getPhysicalId());
        } else {
            r.getAttributes().put("IntegrationResponseId", r.getPhysicalId());
        }
    }

    /** The {@code properties} given, under the names the API has for them. The keys of a map stay as written. */
    private static Map<String, Object> request(JsonNode given, String... properties) {
        Map<String, Object> request = new HashMap<>();
        for (String property : properties) {
            if (given.has(property)) {
                request.put(ApiShapeConverter.lowerFirst(property),
                        MAPPER.convertValue(given.get(property), Object.class));
            }
        }
        return request;
    }

    private void updateInPlace(StackResource r, ProvisionContext ctx, String api, String parent,
                               Map<String, Object> request) {
        boolean ofRoute = ROUTE_RESPONSE.equals(r.getResourceType());
        String region = ctx.region();
        String id = ctx.priorPhysicalId();
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("api", api);
        snapshot.set("response", MAPPER.valueToTree(ofRoute ? apiGateway.getRouteResponse(region, api, parent, id)
                : apiGateway.getIntegrationResponse(region, api, parent, id)));
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r), () -> {
            if (ofRoute) {
                apiGateway.updateRouteResponse(region, api, parent, id, request);
            } else {
                apiGateway.updateIntegrationResponse(region, api, parent, id, request);
            }
        });
        r.setPhysicalId(id);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (ROUTE_RESPONSE.equals(resourceType)) {
                ResponseAddress at = apiGateway.routeResponseAddress(region, physicalId);
                apiGateway.deleteRouteResponse(region, at.apiId(), at.parentId(), physicalId);
            } else {
                ResponseAddress at = apiGateway.integrationResponseAddress(region, physicalId);
                apiGateway.deleteIntegrationResponse(region, at.apiId(), at.parentId(), physicalId);
            }
        }, "NotFoundException");
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        String region = snapshot.path("region").stringValue();
        String api = snapshot.path("api").stringValue();
        JsonNode response = snapshot.path("response");
        if (ROUTE_RESPONSE.equals(resource.getResourceType())) {
            apiGateway.restoreRouteResponse(region, api, MAPPER.convertValue(response, RouteResponse.class));
        } else {
            apiGateway.restoreIntegrationResponse(region, api,
                    MAPPER.convertValue(response, IntegrationResponse.class));
        }
    }
}
