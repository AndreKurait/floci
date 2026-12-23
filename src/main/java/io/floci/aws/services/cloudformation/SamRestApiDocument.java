package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Adds the {@code Cors}, {@code GatewayResponses} and {@code Models} of an {@code AWS::Serverless::Api} to its
 * definition, and the {@code RequestModel} of an event to its operation. The rules are those of
 * {@code api_generator.py} and {@code swagger.py} in
 * <a href="https://github.com/aws/serverless-application-model/tree/develop/samtranslator">AWS SAM</a>.
 */
final class SamRestApiDocument {

    private static final Set<String> CORS_PROPERTIES = Set.of("AllowCredentials", "AllowHeaders", "AllowMethods",
            "AllowOrigin", "MaxAge");
    private static final Set<String> RESPONSE_PROPERTIES = Set.of("ResponseParameters", "ResponseTemplates",
            "StatusCode");
    private static final Map<String, String> RESPONSE_PARAMETERS = Map.of("Headers", "gatewayresponse.header.",
            "Paths", "gatewayresponse.path.", "QueryStrings", "gatewayresponse.querystring.");
    private static final Set<String> MODEL_PROPERTIES = Set.of("Model", "Required", "ValidateBody",
            "ValidateParameters");
    private static final Set<String> EVERY_METHOD = Set.of("DELETE", "GET", "HEAD", "OPTIONS", "PATCH", "POST", "PUT");
    private static final String ANY_ORIGIN = "'*'";
    private static final Pattern STATUS_CODE = Pattern.compile("[0-9]{1,3}");

    private final ObjectMapper mapper;
    private final String apiId;
    private final JsonNode body;
    private final UnaryOperator<JsonNode> parameters;

    /**
     * @param parameters replaces the references to template parameters in a node, as SAM does before it reads one
     */
    SamRestApiDocument(ObjectMapper mapper, String apiId, JsonNode body, UnaryOperator<JsonNode> parameters) {
        this.mapper = mapper;
        this.apiId = apiId;
        this.body = body;
        this.parameters = parameters;
    }

    /** Whether the API needs a definition for its settings, even without an operation. */
    static boolean isNeededBy(JsonNode api) {
        for (String property : new String[] {"Auth", "Cors", "GatewayResponses", "Models"}) {
            if (SamTransformProcessor.isTruthy(api.path(property))) {
                return true;
            }
        }
        return false;
    }

    static boolean isSwagger(JsonNode document) {
        return document.hasNonNull("swagger");
    }

    // ── Cors ─────────────────────────────────────────────────────────────────

    /** Answers {@code OPTIONS} with the CORS headers on every path without such an operation. */
    void addCors(JsonNode declared) {
        JsonNode cors = parameters.apply(declared);
        if (!isSet(cors)) {
            return;
        }
        ObjectNode settings = mapper.createObjectNode();
        if (cors.isString() || CloudFormationTemplateEngine.callsIntrinsic(cors)) {
            settings.set("AllowOrigin", cors);
        } else if (cors instanceof ObjectNode map) {
            requireProperties("Cors", map, CORS_PROPERTIES);
            settings = map;
        } else {
            throw invalid("Invalid value for 'Cors' property");
        }
        JsonNode origin = settings.has("AllowOrigin") ? settings.path("AllowOrigin") : StringNode.valueOf(ANY_ORIGIN);
        if (!isSet(origin)) {
            throw invalid("Invalid input. Value for AllowedOrigins is required");
        }
        boolean credentials = JsonNodes.asBoolean(settings.path("AllowCredentials"), false);
        if (credentials && ANY_ORIGIN.equals(JsonNodes.asText(origin, null))) {
            throw invalid("Unable to add Cors configuration because 'AllowCredentials' can not be true when "
                    + "'AllowOrigin' is \"'*'\" or not set");
        }
        ObjectNode document = document("Cors");
        Set<String> resources = new HashSet<>();
        for (Map.Entry<String, JsonNode> path : document.path("paths").properties()) {
            // API Gateway has one resource for a path with and without a slash at its end.
            if (!resources.add(path.getKey().replaceAll("(?<=.)/+$", ""))) {
                continue;
            }
            for (JsonNode branch : SamRestApiAuth.conditionalContents(path.getValue())) {
                if (!(branch instanceof ObjectNode pathItem) || CloudFormationTemplateEngine.callsIntrinsic(branch)) {
                    throw invalid("Cors needs the paths of 'DefinitionBody' written in the template.");
                }
                if (!pathItem.has("options")) {
                    pathItem.set("options", preflight(origin, settings, credentials, methods(pathItem),
                            isSwagger(document)));
                }
            }
        }
    }

    private static String methods(ObjectNode pathItem) {
        Set<String> methods = new TreeSet<>();
        if (pathItem.has(SamTransformProcessor.ANY_METHOD)) {
            methods.addAll(EVERY_METHOD);
        } else {
            pathItem.propertyNames().forEach(method -> methods.add(method.toUpperCase(Locale.ROOT)));
            methods.add("OPTIONS");
        }
        return "'" + String.join(",", methods) + "'";
    }

    private ObjectNode preflight(JsonNode origin, ObjectNode settings, boolean credentials, String methods,
                                 boolean swagger) {
        ObjectNode values = mapper.createObjectNode();
        ObjectNode headers = mapper.createObjectNode();
        addHeader("Access-Control-Allow-Origin", origin, "string", values, headers, swagger);
        if (isSet(settings.path("AllowHeaders"))) {
            addHeader("Access-Control-Allow-Headers", settings.path("AllowHeaders"), "string", values, headers,
                    swagger);
        }
        addHeader("Access-Control-Allow-Methods", isSet(settings.path("AllowMethods"))
                ? settings.path("AllowMethods") : StringNode.valueOf(methods), "string", values, headers, swagger);
        if (settings.hasNonNull("MaxAge") && !SamTransformProcessor.isNoValue(settings.path("MaxAge"))) {
            addHeader("Access-Control-Max-Age", settings.path("MaxAge"), "integer", values, headers, swagger);
        }
        if (credentials) {
            addHeader("Access-Control-Allow-Credentials", StringNode.valueOf("'true'"), "string", values, headers,
                    swagger);
        }
        ObjectNode operation = mapper.createObjectNode().put("summary", "CORS support");
        if (swagger) {
            operation.putArray("consumes").add("application/json");
            operation.putArray("produces").add("application/json");
        }
        ObjectNode integration = operation.putObject("x-amazon-apigateway-integration").put("type", "mock");
        integration.putObject("requestTemplates").put("application/json", "{\n  \"statusCode\" : 200\n}\n");
        ObjectNode response = integration.putObject("responses").putObject("default").put("statusCode", "200");
        response.set("responseParameters", values);
        response.putObject("responseTemplates").put("application/json", "{}\n");
        operation.putObject("responses").putObject("200").put("description", "Default response for CORS method")
                .set("headers", headers);
        return operation;
    }

    private static void addHeader(String name, JsonNode value, String type, ObjectNode values, ObjectNode headers,
                                  boolean swagger) {
        values.set("method.response.header." + name, value.deepCopy());
        ObjectNode header = headers.putObject(name);
        (swagger ? header : header.putObject("schema")).put("type", type);
    }

    // ── GatewayResponses ─────────────────────────────────────────────────────

    void addGatewayResponses(JsonNode declared) {
        if (!isSet(declared)) {
            return;
        }
        if (!declared.isObject()) {
            throw invalid("Property 'GatewayResponses' should be a map.");
        }
        ObjectNode responses = map(document("GatewayResponses"), "x-amazon-apigateway-gateway-responses");
        declared.properties().forEach(entry ->
                responses.set(entry.getKey(), gatewayResponse(entry.getKey(), entry.getValue())));
    }

    private ObjectNode gatewayResponse(String type, JsonNode declared) {
        if (!declared.isObject() || CloudFormationTemplateEngine.callsIntrinsic(declared)) {
            throw invalid("Property 'GatewayResponses." + type + "' should be a map.");
        }
        requireProperties("GatewayResponses." + type, declared, RESPONSE_PROPERTIES);
        ObjectNode response = mapper.createObjectNode();
        ObjectNode values = response.putObject("responseParameters");
        JsonNode declaredValues = declared.path("ResponseParameters");
        if (isSet(declaredValues)) {
            requireProperties("GatewayResponses." + type + ".ResponseParameters", declaredValues,
                    RESPONSE_PARAMETERS.keySet());
            declaredValues.properties().forEach(group -> {
                if (!group.getValue().isObject()) {
                    throw invalid("Property 'GatewayResponses." + type + ".ResponseParameters." + group.getKey()
                            + "' should be a map.");
                }
                group.getValue().properties().forEach(value -> values.set(RESPONSE_PARAMETERS.get(group.getKey())
                        + value.getKey(), value.getValue().deepCopy()));
            });
        }
        response.set("responseTemplates", isSet(declared.path("ResponseTemplates"))
                ? declared.path("ResponseTemplates").deepCopy() : mapper.createObjectNode());
        JsonNode statusCode = parameters.apply(declared.path("StatusCode"));
        if (isSet(statusCode)) {
            if (!STATUS_CODE.matcher(JsonNodes.asText(statusCode, "")).matches()) {
                throw invalid("Property 'StatusCode' must be numeric");
            }
            response.put("statusCode", JsonNodes.asText(statusCode));
        }
        return response;
    }

    // ── Models ───────────────────────────────────────────────────────────────

    void addModels(JsonNode declared) {
        if (!isSet(declared)) {
            return;
        }
        if (!declared.isObject()) {
            throw invalid("Invalid value for 'Models' property");
        }
        ObjectNode document = document("Models");
        ObjectNode models = isSwagger(document) ? map(document, "definitions")
                : map(map(document, "components"), "schemas");
        declared.properties().forEach(entry -> {
            if (!entry.getValue().isObject()) {
                throw invalid("Invalid value for 'Models' property");
            }
            if (!isSet(entry.getValue().path("type"))) {
                throw invalid("'Models' schema is missing 'type'.");
            }
            models.set(entry.getKey().toLowerCase(Locale.ROOT), entry.getValue().deepCopy());
        });
    }

    /** Has {@code operation} take the model that an event names, and validate what the event says. */
    void addRequestModel(SamFunctionEvent event, JsonNode models, ObjectNode operation) {
        JsonNode declared = parameters.apply(event.properties().path("RequestModel"));
        if (!isSet(declared)) {
            return;
        }
        if (!declared.isObject() || !MODEL_PROPERTIES.containsAll(declared.propertyNames())) {
            throw event.invalid("Property 'RequestModel' should be a map of " + new TreeSet<>(MODEL_PROPERTIES) + ".");
        }
        String name = event.requiredText("RequestModel.Model", declared.path("Model"));
        if (!isSet(models.path(name))) {
            throw event.invalid("Unable to set RequestModel [" + name + "] because it wasn't defined in the API's "
                    + "Models.");
        }
        ObjectNode document = document("Models");
        String model = name.toLowerCase(Locale.ROOT);
        ObjectNode input;
        if (isSwagger(document)) {
            input = (operation.path("parameters") instanceof ArrayNode existing ? existing
                    : operation.putArray("parameters")).addObject().put("in", "body").put("name", model);
            input.putObject("schema").put("$ref", "#/definitions/" + model);
        } else {
            input = operation.putObject("requestBody");
            input.putObject("content").putObject("application/json").putObject("schema")
                    .put("$ref", "#/components/schemas/" + model);
        }
        if (declared.hasNonNull("Required")) {
            input.set("required", declared.path("Required").deepCopy());
        }
        if (declared.hasNonNull("ValidateBody") || declared.hasNonNull("ValidateParameters")) {
            boolean validateBody = flag(event, declared, "ValidateBody");
            boolean validateParameters = flag(event, declared, "ValidateParameters");
            String validator = validateBody ? validateParameters ? "body-and-params" : "body-only"
                    : validateParameters ? "params-only" : "no-validation";
            map(document, "x-amazon-apigateway-request-validators").putObject(validator)
                    .put("validateRequestBody", validateBody).put("validateRequestParameters", validateParameters);
            operation.put("x-amazon-apigateway-request-validator", validator);
        }
    }

    private static boolean flag(SamFunctionEvent event, JsonNode declared, String property) {
        JsonNode flag = declared.path(property);
        if (!flag.isMissingNode() && !flag.isNull() && !flag.isBoolean()) {
            throw event.invalid("Unable to set Validator to RequestModel. " + property + " must be a boolean type, "
                    + "strings or intrinsics are not supported.");
        }
        return flag.isBoolean() && flag.booleanValue();
    }

    // ── The document ─────────────────────────────────────────────────────────

    /** The template engine keeps only the result of an intrinsic function, so nothing can be written beside one. */
    private ObjectNode document(String property) {
        if (body instanceof ObjectNode document && !CloudFormationTemplateEngine.callsIntrinsic(document)
                && document.path("paths").isObject()
                && !CloudFormationTemplateEngine.callsIntrinsic(document.path("paths"))) {
            return document;
        }
        throw invalid(property + " works only with inline Swagger specified in 'DefinitionBody' property.");
    }

    private ObjectNode map(ObjectNode parent, String name) {
        JsonNode existing = parent.path(name);
        if (existing.isMissingNode() || existing.isNull()) {
            return parent.putObject(name);
        }
        if (!(existing instanceof ObjectNode map) || CloudFormationTemplateEngine.callsIntrinsic(map)) {
            throw invalid("Property 'DefinitionBody." + name + "' should be a map.");
        }
        return map;
    }

    private void requireProperties(String name, JsonNode declared, Set<String> supported) {
        for (String property : declared.propertyNames()) {
            if (!supported.contains(property)) {
                throw invalid("Invalid property '" + property + "' in '" + name + "'.");
            }
        }
    }

    private static boolean isSet(JsonNode node) {
        return SamTransformProcessor.isTruthy(node) && !SamTransformProcessor.isNoValue(node);
    }

    private AwsException invalid(String reason) {
        return SamTransformProcessor.invalidResource(apiId, reason);
    }
}
