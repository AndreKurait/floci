package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service.ResponseAddress;
import io.floci.aws.services.apigatewayv2.model.IntegrationResponse;
import io.floci.aws.services.apigatewayv2.model.RouteResponse;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Provisions the responses of a WebSocket API's routes and integrations. {@code Ref} is the id alone, so what works on
 * a response later looks up its API and its route or integration.
 */
@ApplicationScoped
public class ApiGatewayV2ResponseCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String ROUTE_RESPONSE = "AWS::ApiGatewayV2::RouteResponse";
    private static final String INTEGRATION_RESPONSE = "AWS::ApiGatewayV2::IntegrationResponse";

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
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        switch (r.getResourceType()) {
            case ROUTE_RESPONSE -> routeResponse(r, values, creates, ctx);
            case INTEGRATION_RESPONSE -> integrationResponse(r, values, creates, ctx);
            default -> throw new IllegalStateException("Unhandled type: " + r.getResourceType());
        }
        settle(r, Map.of(), digest);
    }

    private void routeResponse(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String api = text(values, "ApiId");
        String route = text(values, "RouteId");
        Map<String, Object> request = new HashMap<>();
        request.put("routeResponseKey", text(values, "RouteResponseKey"));
        request.put("modelSelectionExpression", text(values, "ModelSelectionExpression"));
        request.put("responseModels", strings(values, "ResponseModels"));
        request.put("responseParameters", constraints(values.path("ResponseParameters")));
        if (creates) {
            r.setPhysicalId(apiGateway.createRouteResponse(region, api, route, request).getRouteResponseId());
        } else {
            change(r, null, Map.of(), ctx,
                    () -> apiGateway.updateRouteResponse(region, api, route, r.getPhysicalId(), request));
        }
        r.getAttributes().put("RouteResponseId", r.getPhysicalId());
    }

    private void integrationResponse(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String api = text(values, "ApiId");
        String integration = text(values, "IntegrationId");
        Map<String, Object> request = new HashMap<>();
        request.put("integrationResponseKey", text(values, "IntegrationResponseKey"));
        request.put("contentHandlingStrategy", text(values, "ContentHandlingStrategy"));
        request.put("templateSelectionExpression", text(values, "TemplateSelectionExpression"));
        request.put("responseTemplates", strings(values, "ResponseTemplates"));
        request.put("responseParameters", strings(values, "ResponseParameters"));
        if (creates) {
            r.setPhysicalId(apiGateway.createIntegrationResponse(region, api, integration, request)
                    .getIntegrationResponseId());
        } else {
            change(r, null, Map.of(), ctx,
                    () -> apiGateway.updateIntegrationResponse(region, api, integration, r.getPhysicalId(), request));
        }
        r.getAttributes().put("IntegrationResponseId", r.getPhysicalId());
    }

    private static Map<String, String> strings(JsonNode values, String name) {
        return values.hasNonNull(name)
                ? MAPPER.convertValue(values.get(name), new TypeReference<Map<String, String>>() { }) : null;
    }

    /** The API's {@code required} for each parameter's {@code Required}. */
    private static Map<String, Object> constraints(JsonNode parameters) {
        if (!parameters.isObject()) {
            return null;
        }
        Map<String, Object> constraints = new TreeMap<>();
        parameters.properties().forEach(parameter -> constraints.put(parameter.getKey(),
                Map.of("required", JsonNodes.asBoolean(parameter.getValue().path("Required"), false))));
        return constraints;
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
    Object held(String resourceType, String physicalId, String region) {
        if (ROUTE_RESPONSE.equals(resourceType)) {
            ResponseAddress at = apiGateway.routeResponseAddress(region, physicalId);
            return apiGateway.getRouteResponse(region, at.apiId(), at.parentId(), physicalId);
        }
        ResponseAddress at = apiGateway.integrationResponseAddress(region, physicalId);
        return apiGateway.getIntegrationResponse(region, at.apiId(), at.parentId(), physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (ROUTE_RESPONSE.equals(resourceType)) {
            apiGateway.restoreRouteResponse(region, apiGateway.routeResponseAddress(region, physicalId).apiId(),
                    MAPPER.convertValue(held, RouteResponse.class));
        } else {
            apiGateway.restoreIntegrationResponse(region,
                    apiGateway.integrationResponseAddress(region, physicalId).apiId(),
                    MAPPER.convertValue(held, IntegrationResponse.class));
        }
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return Map.of();
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("Responses have no tags");
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        throw new UnsupportedOperationException("Responses have no tags");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
