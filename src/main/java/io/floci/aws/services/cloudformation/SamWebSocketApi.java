package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ServicePrincipals;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * The API, stage, routes and authorizer of an {@code AWS::Serverless::WebSocketApi}. The rules are those of
 * {@code websocket_api_generator.py} in
 * <a href="https://github.com/aws/serverless-application-model/tree/develop/samtranslator">AWS SAM</a>.
 */
final class SamWebSocketApi {

    private static final Set<String> PROPERTIES = Set.of("AccessLogSettings", "ApiKeySelectionExpression", "Auth",
            "DefaultRouteSettings", "Description", "DisableExecuteApiEndpoint", "DisableSchemaValidation", "Domain",
            "FailOnWarnings", "IpAddressType", "Name", "PropagateTags", "RouteSelectionExpression", "RouteSettings",
            "Routes", "StageName", "StageVariables", "Tags");
    private static final String CONNECT = "$connect";
    private static final String DEFAULT_STAGE = "default";
    private static final Set<String> PREDEFINED_ROUTES = Set.of(CONNECT, "$disconnect", "$default");
    private static final Pattern ROUTE_KEY = Pattern.compile("[A-Za-z0-9]+");

    private final ObjectMapper mapper;
    private final ObjectNode resources;
    private final UnaryOperator<JsonNode> parameters;
    private final String apiId;
    private final JsonNode source;
    private final JsonNode properties;

    SamWebSocketApi(ObjectMapper mapper, ObjectNode resources, UnaryOperator<JsonNode> parameters, String apiId,
                    JsonNode source, JsonNode properties) {
        this.mapper = mapper;
        this.resources = resources;
        this.parameters = parameters;
        this.apiId = apiId;
        this.source = source;
        this.properties = properties;
    }

    /** Replaces the API by what it expands into and returns the logical ID of its stage. */
    String expand() {
        properties.propertyNames().stream().filter(property -> !PROPERTIES.contains(property)).forEach(property -> {
            throw invalid("property " + property + " not defined for resource of type AWS::Serverless::WebSocketApi");
        });
        JsonNode routes = parameters.apply(required("Routes"));
        if (!routes.isObject() || routes.isEmpty()) {
            throw invalid("WebSocket API must have at least one route.");
        }
        JsonNode auth = auth(routes);
        resources.set(apiId, api());

        List<String> routeIds = new ArrayList<>();
        routes.properties().forEach(route -> routeIds.add(addRoute(route.getKey(), route.getValue(), auth)));
        if ("CUSTOM".equals(authType(auth))) {
            addAuthorizer(auth);
        }
        return addStage(routeIds);
    }

    private ObjectNode api() {
        ObjectNode definition = mapper.createObjectNode().put("Type", "AWS::ApiGatewayV2::Api");
        ObjectNode api = definition.putObject("Properties").put("ProtocolType", "WEBSOCKET").put("Name", apiId);
        api.set("RouteSelectionExpression", required("RouteSelectionExpression").deepCopy());
        for (String property : List.of("Name", "ApiKeySelectionExpression", "Description",
                "DisableExecuteApiEndpoint", "DisableSchemaValidation", "IpAddressType")) {
            copy(properties, property, api, property);
        }
        JsonNode addressType = api.path("IpAddressType");
        if (addressType.isString() && !Set.of("ipv4", "dualstack").contains(JsonNodes.asText(addressType))) {
            throw invalid("IpAddressType must be 'ipv4' or 'dualstack'.");
        }
        api.set("Tags", tags(properties.path("Tags")));
        return definition;
    }

    private JsonNode tags(JsonNode declared) {
        if (SamTransformProcessor.isIntrinsicObject(declared)) {
            return declared.deepCopy();
        }
        ObjectNode tags = declared.isObject() ? (ObjectNode) declared.deepCopy() : mapper.createObjectNode();
        return tags.put("websocketapi:createdBy", "SAM");
    }

    /** The {@code Auth} of the {@code $connect} route. One that can't be read is refused, not left out. */
    private JsonNode auth(JsonNode routes) {
        JsonNode auth = parameters.apply(properties.path("Auth"));
        if (auth.isMissingNode() || auth.isObject() && auth.isEmpty()) {
            return auth;
        }
        if (!auth.isObject()) {
            throw invalid("Property 'Auth' should be a map.");
        }
        if (!routes.has(CONNECT)) {
            throw invalid("Authorization is only available if there is a $connect route.");
        }
        String type = authType(auth);
        switch (type) {
            case "" -> throw invalid("AuthType must be specified for additional auth configurations.");
            case "CUSTOM" -> {
                if (!SamTransformProcessor.isTruthy(auth.path("AuthArn"))) {
                    throw invalid("AuthArn must be specified if AuthType is CUSTOM.");
                }
            }
            case "AWS_IAM", "NONE" -> {
                if (auth.size() > 1) {
                    throw invalid("No additional configurations supported for AuthType " + type + ".");
                }
            }
            default -> throw invalid("AuthType '" + type + "' is not one of AWS_IAM, CUSTOM or NONE.");
        }
        return auth;
    }

    private static String authType(JsonNode auth) {
        JsonNode type = auth.path("AuthType");
        return type.isObject() ? type.toString() : JsonNodes.asText(type, "");
    }

    private String addRoute(String routeKey, JsonNode declared, JsonNode auth) {
        if (!declared.isObject() || !declared.hasNonNull("FunctionArn")) {
            throw invalid("Route must have associated function.");
        }
        // SAM drops these without a word, which leaves the API open.
        declared.propertyNames().stream().filter(property -> property.startsWith("Auth")).forEach(property -> {
            throw invalid("Route '" + routeKey + "' has no property '" + property
                    + "'. The 'Auth' of the API applies to its $connect route.");
        });
        if (!PREDEFINED_ROUTES.contains(routeKey) && !ROUTE_KEY.matcher(routeKey).matches()) {
            throw invalid("Route key '" + routeKey + "' must be alphanumeric. Only $connect, $disconnect, and "
                    + "$default special routes are supported.");
        }
        if (SamTransformProcessor.isTruthy(declared.path("RequestParameters")) && !CONNECT.equals(routeKey)) {
            throw invalid("Request parameters are only supported for the $connect route in WebSocket APIs.");
        }
        String name = routeKey.replace("$", "");
        String base = apiId + name.substring(0, 1).toUpperCase(Locale.ROOT)
                + name.substring(1).toLowerCase(Locale.ROOT);
        String integrationId = base + "Integration";

        ObjectNode route = add(base + "Route", "AWS::ApiGatewayV2::Route");
        route.put("RouteKey", routeKey).set("ApiId", reference(apiId));
        for (String property : List.of("ApiKeyRequired", "ModelSelectionExpression", "OperationName", "RequestModels",
                "RequestParameters", "RouteResponseSelectionExpression")) {
            copy(declared, property, route, property);
        }
        route.putObject("Target").putArray("Fn::Join").add("/").addArray().add("integrations")
                .add(reference(integrationId));
        if (CONNECT.equals(routeKey) && !authType(auth).isEmpty()) {
            route.put("AuthorizationType", authType(auth));
            if ("CUSTOM".equals(authType(auth))) {
                route.set("AuthorizerId", reference(authorizerId()));
            }
        }

        ObjectNode integration = add(integrationId, "AWS::ApiGatewayV2::Integration");
        integration.put("IntegrationType", "AWS_PROXY").set("ApiId", reference(apiId));
        integration.set("IntegrationUri", SamTransformProcessor.lambdaInvokeUri(mapper, "FunctionArn",
                declared.path("FunctionArn").deepCopy()));
        copy(declared, "IntegrationTimeout", integration, "TimeoutInMillis");

        addPermission(base + "Permission", declared.path("FunctionArn"), "${__StageName__}/" + routeKey)
                .set("__StageName__", stageName());
        return base + "Route";
    }

    private void addAuthorizer(JsonNode auth) {
        ObjectNode authorizer = add(authorizerId(), "AWS::ApiGatewayV2::Authorizer");
        authorizer.put("AuthorizerType", "REQUEST").put("Name", authorizerId()).set("ApiId", reference(apiId));
        authorizer.set("AuthorizerUri", SamTransformProcessor.lambdaInvokeUri(mapper, "AuthArn",
                auth.path("AuthArn").deepCopy()));
        copy(auth, "InvokeRole", authorizer, "AuthorizerCredentialsArn");
        copy(auth, "IdentitySource", authorizer, "IdentitySource");
        copy(auth, "Name", authorizer, "Name");
        if (!authorizer.has("AuthorizerCredentialsArn")) {
            addPermission(apiId + "AuthorizerPermission", auth.path("AuthArn"), "authorizers/*");
        }
    }

    private String addStage(List<String> routeIds) {
        JsonNode name = stageName();
        String text = name.isString() ? JsonNodes.asText(name) : "";
        if ("$default".equals(text)) {
            throw invalid("Stages cannot be named $default for WebSocket APIs.");
        }
        String stageId = apiId + (DEFAULT_STAGE.equals(text) ? "Default" : text) + "Stage";
        ObjectNode stage = add(stageId, "AWS::ApiGatewayV2::Stage");
        stage.put("AutoDeploy", true).set("ApiId", reference(apiId));
        stage.set("StageName", name);
        for (String property : List.of("StageVariables", "AccessLogSettings", "DefaultRouteSettings",
                "RouteSettings")) {
            copy(properties, property, stage, property);
        }
        boolean propagate = JsonNodes.asBoolean(parameters.apply(properties.path("PropagateTags")), false);
        stage.set("Tags", tags(propagate ? properties.path("Tags") : mapper.createObjectNode()));
        if (stage.has("RouteSettings")) {
            routeIds.forEach(((ObjectNode) resources.get(stageId)).putArray("DependsOn")::add);
        }
        return stageId;
    }

    private JsonNode stageName() {
        JsonNode name = properties.path("StageName");
        return name.isMissingNode() || name.isNull() ? mapper.getNodeFactory().stringNode(DEFAULT_STAGE)
                : name.deepCopy();
    }

    private String authorizerId() {
        return apiId + "ConnectAuthorizer";
    }

    /** Lets this API invoke a function for {@code invoked}, and returns the variables in that part of the ARN. */
    private ObjectNode addPermission(String permissionId, JsonNode functionArn, String invoked) {
        ObjectNode permission = add(permissionId, "AWS::Lambda::Permission");
        permission.put("Action", "lambda:InvokeFunction").put("Principal", ServicePrincipals.of("apigateway"));
        permission.set("FunctionName", functionArn.deepCopy());
        ArrayNode sourceArn = permission.putObject("SourceArn").putArray("Fn::Sub");
        sourceArn.add(new AwsArnUtils.Arn("${AWS::Partition}", "execute-api", "${AWS::Region}", "${AWS::AccountId}",
                "${__ApiId__}/" + invoked).toString());
        ObjectNode variables = sourceArn.addObject();
        variables.set("__ApiId__", reference(apiId));
        return variables;
    }

    private ObjectNode add(String logicalId, String type) {
        SamTransformProcessor.requireUnused(resources, apiId, logicalId, type);
        ObjectNode resource = mapper.createObjectNode().put("Type", type);
        ObjectNode added = resource.putObject("Properties");
        SamTransformProcessor.passThrough(source, resource);
        resources.set(logicalId, resource);
        return added;
    }

    private JsonNode required(String property) {
        if (!properties.hasNonNull(property)) {
            throw invalid("Missing required property '" + property + "'.");
        }
        return properties.get(property);
    }

    private static void copy(JsonNode from, String property, ObjectNode to, String target) {
        if (from.hasNonNull(property)) {
            to.set(target, from.get(property).deepCopy());
        }
    }

    private ObjectNode reference(String logicalId) {
        return mapper.createObjectNode().put("Ref", logicalId);
    }

    private AwsException invalid(String reason) {
        return SamTransformProcessor.invalidResource(apiId, reason);
    }
}
