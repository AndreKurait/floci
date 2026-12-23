package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * The {@code Auth.Authorizers} of one {@code AWS::Serverless::Api}, as security schemes of its definition. The rules
 * are those of {@code ApiGatewayAuthorizer} in
 * <a href="https://github.com/aws/serverless-application-model/tree/develop/samtranslator">AWS SAM</a>, except that a
 * property which the authorizer's type does not have is refused: SAM drops it, and with it the check it stands for.
 */
final class SamRestApiAuthorizers {

    private static final Set<String> RESERVED = Set.of("AWS_IAM", "NONE", "api_key", "api_key_false");
    /** {@code AuthType} says again what the other properties say, and is not read. */
    private static final Set<String> COGNITO_PROPERTIES = Set.of("AuthType", "AuthorizationScopes", "Identity",
            "UserPoolArn");
    private static final Set<String> LAMBDA_PROPERTIES = Set.of("AuthType", "AuthorizationScopes",
            "DisableFunctionDefaultPermissions", "FunctionArn", "FunctionInvokeRole", "FunctionPayloadType",
            "Identity");
    private static final Pattern TTL = Pattern.compile("[0-9]{1,3}|[1-2][0-9]{3}|3[0-5][0-9]{2}|3600");
    private static final Set<String> HEADER_IDENTITY = Set.of("Header", "ReauthorizeEvery", "ValidationExpression");
    private static final Set<String> REQUEST_IDENTITY = Set.of("Context", "Headers", "QueryStrings",
            "ReauthorizeEvery", "StageVariables");

    private record Authorizer(ObjectNode scheme, JsonNode scopes, JsonNode functionToPermit) {}

    private final ObjectMapper mapper;
    private final UnaryOperator<JsonNode> parameters;
    private final Map<String, Authorizer> authorizers = new LinkedHashMap<>();

    /**
     * @param parameters replaces the references to template parameters in a node, as SAM does before it reads one
     */
    SamRestApiAuthorizers(ObjectMapper mapper, JsonNode declared, UnaryOperator<JsonNode> parameters) {
        this.mapper = mapper;
        this.parameters = parameters;
        if (!isSet(declared)) {
            return;
        }
        if (!declared.isObject()) {
            throw invalid("Auth.Authorizers must be a map.");
        }
        declared.properties().forEach(entry -> {
            if (RESERVED.contains(entry.getKey())) {
                throw invalid("Auth.Authorizers cannot define an authorizer called " + entry.getKey() + ".");
            }
            authorizers.put(entry.getKey(), authorizer(entry.getKey(), entry.getValue()));
        });
    }

    boolean contains(String name) {
        return authorizers.containsKey(name);
    }

    Set<String> names() {
        return authorizers.keySet();
    }

    ObjectNode scheme(String name) {
        return authorizers.get(name).scheme().deepCopy();
    }

    /** The scopes an operation asks for when it names the authorizer without scopes of its own. */
    ArrayNode scopes(String name) {
        return authorizers.containsKey(name) && authorizers.get(name).scopes() instanceof ArrayNode scopes
                ? scopes.deepCopy() : mapper.createArrayNode();
    }

    /** The function of each authorizer that API Gateway is to be let invoke, by the authorizer's name. */
    Map<String, JsonNode> functionsToPermit() {
        Map<String, JsonNode> functions = new LinkedHashMap<>();
        authorizers.forEach((name, authorizer) -> {
            if (authorizer.functionToPermit() != null) {
                functions.put(name, authorizer.functionToPermit());
            }
        });
        return functions;
    }

    private Authorizer authorizer(String name, JsonNode declared) {
        if (!declared.isObject()) {
            throw invalid("Auth.Authorizers." + name + " must be a map.");
        }
        boolean cognito = isSet(declared.path("UserPoolArn"));
        if (cognito == isSet(declared.path("FunctionArn"))) {
            throw invalid("Auth.Authorizers." + name + " must define either UserPoolArn or FunctionArn.");
        }
        requireProperties(name, declared, cognito ? COGNITO_PROPERTIES : LAMBDA_PROPERTIES);
        String payloadType = payloadType(name, declared.path("FunctionPayloadType"));
        boolean request = "REQUEST".equals(payloadType);
        JsonNode identity = declared.path("Identity");
        if (isSet(identity)) {
            if (!identity.isObject()) {
                throw invalid("Auth.Authorizers." + name + ".Identity must be a map.");
            }
            requireProperties(name + ".Identity", identity, request ? REQUEST_IDENTITY : HEADER_IDENTITY);
        }
        JsonNode scopes = parameters.apply(declared.path("AuthorizationScopes"));
        if (isSet(scopes) && !scopes.isArray()) {
            throw invalid("Auth.Authorizers." + name + ".AuthorizationScopes must be a list.");
        }
        ObjectNode scheme = mapper.createObjectNode().put("type", "apiKey");
        JsonNode header = identity.path("Header");
        if (request) {
            scheme.put("name", "Unused");
        } else if (isSet(header)) {
            scheme.set("name", header.deepCopy());
        } else {
            scheme.put("name", "Authorization");
        }
        scheme.put("in", "header").put("x-amazon-apigateway-authtype", cognito ? "cognito_user_pools" : "custom");
        ObjectNode definition = scheme.putObject("x-amazon-apigateway-authorizer");
        if (cognito) {
            definition.put("type", "cognito_user_pools");
            JsonNode pools = declared.path("UserPoolArn").deepCopy();
            definition.set("providerARNs", pools.isArray() ? pools : mapper.createArrayNode().add(pools));
        } else {
            definition.put("type", request ? "request" : "token");
            defineFunction(name, declared, identity, request, definition);
        }
        if (isSet(identity.path("ValidationExpression"))) {
            definition.set("identityValidationExpression", identity.path("ValidationExpression").deepCopy());
        }
        return new Authorizer(scheme, scopes, cognito ? null : functionToPermit(name, declared));
    }

    private void defineFunction(String name, JsonNode declared, JsonNode identity, boolean request,
                                ObjectNode definition) {
        definition.set("authorizerUri", SamTransformProcessor.lambdaInvokeUri(mapper, "AuthorizerArn",
                declared.path("FunctionArn").deepCopy()));
        JsonNode role = parameters.apply(declared.path("FunctionInvokeRole"));
        if (isSet(role) && !"NONE".equals(JsonNodes.asText(role, null))) {
            definition.set("authorizerCredentials", role.deepCopy());
        }
        JsonNode ttl = parameters.apply(identity.path("ReauthorizeEvery"));
        boolean ttlSet = !ttl.isMissingNode() && !ttl.isNull() && !SamTransformProcessor.isNoValue(ttl);
        if (ttlSet) {
            if (ttl.isValueNode() && !TTL.matcher(JsonNodes.asText(ttl, "")).matches()) {
                throw invalid("Auth.Authorizers." + name + ".Identity.ReauthorizeEvery must be an integer from 0 to "
                        + "3600.");
            }
            definition.set("authorizerResultTtlInSeconds", ttl.deepCopy());
        }
        if (request) {
            List<String> sources = identitySources(name, identity);
            if (!sources.isEmpty()) {
                definition.put("identitySource", String.join(", ", sources));
            } else if (!ttlSet || !"0".equals(JsonNodes.asText(ttl, null))) {
                throw invalid(name + " Authorizer must specify Identity with at least one of Headers, QueryStrings, "
                        + "StageVariables, or Context.");
            }
        }
    }

    private List<String> identitySources(String name, JsonNode identity) {
        Map<String, String> prefixes = new LinkedHashMap<>();
        prefixes.put("Headers", "method.request.header.");
        prefixes.put("QueryStrings", "method.request.querystring.");
        prefixes.put("StageVariables", "stageVariables.");
        prefixes.put("Context", "context.");
        List<String> sources = new ArrayList<>();
        prefixes.forEach((property, prefix) -> {
            JsonNode values = parameters.apply(identity.path(property));
            if (!isSet(values)) {
                return;
            }
            if (!values.isArray()) {
                throw invalid("Auth.Authorizers." + name + ".Identity." + property + " must be a list of strings.");
            }
            for (JsonNode value : values) {
                if (!value.isString()) {
                    throw invalid("Auth.Authorizers." + name + ".Identity." + property
                            + " must be a list of strings.");
                }
                sources.add(prefix + JsonNodes.asText(value));
            }
        });
        return sources;
    }

    private String payloadType(String name, JsonNode declared) {
        JsonNode payloadType = parameters.apply(declared);
        if (payloadType.isMissingNode() || payloadType.isNull() || SamTransformProcessor.isNoValue(payloadType)) {
            return "TOKEN";
        }
        String type = JsonNodes.asText(payloadType, null);
        if (!"TOKEN".equals(type) && !"REQUEST".equals(type)) {
            throw invalid(name + " Authorizer has invalid 'FunctionPayloadType': " + payloadType + ".");
        }
        return type;
    }

    private JsonNode functionToPermit(String name, JsonNode declared) {
        JsonNode disabled = parameters.apply(declared.path("DisableFunctionDefaultPermissions"));
        if (!disabled.isMissingNode() && !disabled.isNull() && !disabled.isBoolean()) {
            throw invalid("Auth.Authorizers." + name + ".DisableFunctionDefaultPermissions must be a boolean.");
        }
        return disabled.isBoolean() && disabled.booleanValue() ? null : declared.path("FunctionArn").deepCopy();
    }

    private static void requireProperties(String name, JsonNode declared, Set<String> supported) {
        Set<String> unknown = new HashSet<>(declared.propertyNames());
        unknown.removeAll(supported);
        if (!unknown.isEmpty()) {
            throw invalid("Unsupported Auth.Authorizers." + name + " property: " + unknown.iterator().next() + ".");
        }
    }

    private static boolean isSet(JsonNode node) {
        return SamTransformProcessor.isTruthy(node) && !SamTransformProcessor.isNoValue(node);
    }

    private static AwsException invalid(String reason) {
        return new AwsException("ValidationError", "SAM AWS::Serverless::Api " + reason, 400);
    }
}
