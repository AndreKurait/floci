package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * The {@code Auth} of one {@code AWS::Serverless::HttpApi}: the authorizers it defines, and what guards each of its
 * routes. What SAM's translator refuses is refused here too, so that no route is deployed open because its authorizer
 * is unknown. The rules are those of {@code http_api_generator.py}, {@code open_api.py} and {@code push.py} in
 * <a href="https://github.com/aws/serverless-application-model/tree/develop/samtranslator">AWS SAM</a>.
 */
final class SamHttpApiAuth {

    private static final String AWS_IAM = "AWS_IAM";
    private static final String NONE = "NONE";
    private static final Set<String> PROPERTIES = Set.of("Authorizers", "DefaultAuthorizer", "EnableIamAuthorizer");
    private static final Set<String> JWT_PROPERTIES = Set.of("AuthorizationScopes", "IdentitySource",
            "JwtConfiguration");
    private static final Set<String> LAMBDA_PROPERTIES = Set.of("AuthorizerPayloadFormatVersion",
            "EnableFunctionDefaultPermissions", "EnableSimpleResponses", "FunctionArn", "FunctionInvokeRole",
            "Identity");
    private static final Map<String, String> IDENTITY_PREFIXES = identityPrefixes();
    private static final Pattern OPENAPI_3 = Pattern.compile("3(\\.\\d)(\\.\\d)?");

    /** What guards a route: an authorizer's name and the scopes it asks for, or no authorizer for a public route. */
    record Guard(String authorizer, JsonNode scopes) {

        boolean isPublic() {
            return authorizer == null;
        }
    }

    private final ObjectMapper mapper;
    private final String apiId;
    private final UnaryOperator<JsonNode> parameters;
    private final Map<String, JsonNode> authorizers = new LinkedHashMap<>();
    private final boolean declared;
    private final boolean iamEnabled;
    private final String defaultAuthorizer;

    /**
     * @param parameters replaces the references to template parameters in a node, as SAM does before it reads one
     */
    SamHttpApiAuth(ObjectMapper mapper, String apiId, JsonNode auth, UnaryOperator<JsonNode> parameters) {
        this.mapper = mapper;
        this.apiId = apiId;
        this.parameters = parameters;
        this.declared = SamTransformProcessor.isTruthy(auth);
        if (declared && (!auth.isObject() || !PROPERTIES.containsAll(auth.propertyNames()))) {
            throw invalid("Invalid value for 'Auth' property");
        }
        JsonNode definitions = auth.path("Authorizers");
        if (SamTransformProcessor.isTruthy(definitions)) {
            if (!definitions.isObject()) {
                throw invalid("Property 'Auth.Authorizers' should be a map.");
            }
            definitions.properties().forEach(entry -> {
                requireAuthorizer(entry.getKey(), entry.getValue());
                authorizers.put(entry.getKey(), entry.getValue());
            });
        }
        JsonNode iam = parameters.apply(auth.path("EnableIamAuthorizer"));
        this.iamEnabled = iam.isBoolean() && iam.booleanValue();
        this.defaultAuthorizer = defaultAuthorizer(parameters.apply(auth.path("DefaultAuthorizer")));
    }

    private String defaultAuthorizer(JsonNode name) {
        if (!SamTransformProcessor.isTruthy(name) || SamTransformProcessor.isNoValue(name)) {
            return null;
        }
        if (!name.isString()) {
            throw invalid("Property 'Auth.DefaultAuthorizer' should be a string.");
        }
        if (!isDefined(JsonNodes.asText(name))) {
            throw invalid("Unable to set DefaultAuthorizer because '" + JsonNodes.asText(name)
                    + "' was not defined in 'Authorizers'.");
        }
        return JsonNodes.asText(name);
    }

    private void requireAuthorizer(String name, JsonNode authorizer) {
        if (!authorizer.isObject()) {
            throw invalid("Property 'Auth.Authorizers." + name + "' should be a map.");
        }
        boolean lambda = SamTransformProcessor.isTruthy(authorizer.path("FunctionArn"));
        JsonNode jwt = authorizer.path("JwtConfiguration");
        if (!lambda && (!jwt.isObject() || jwt.isEmpty())) {
            throw new AwsException("ValidationError",
                    "OAuth2 Authorizer must define 'JwtConfiguration'; authorizer " + name, 400);
        }
        // A setting of the other type would be lost, and with it a check the template asks for.
        for (String property : lambda ? JWT_PROPERTIES : LAMBDA_PROPERTIES) {
            if (authorizer.hasNonNull(property)) {
                throw invalid(property + " is only supported for " + (lambda ? "OAuth2" : "Lambda") + " Authorizer.");
            }
        }
        if (lambda && !SamTransformProcessor.isTruthy(authorizer.path("AuthorizerPayloadFormatVersion"))) {
            throw invalid(name + " Lambda Authorizer must define 'AuthorizerPayloadFormatVersion'.");
        }
        if (!isScopeList(authorizer.path("AuthorizationScopes"))) {
            throw invalid("AuthorizationScopes must be a list.");
        }
    }

    private static boolean isScopeList(JsonNode scopes) {
        return !SamTransformProcessor.isTruthy(scopes) || scopes.isArray();
    }

    private boolean isDefined(String name) {
        return isIam(name) || authorizers.containsKey(name);
    }

    private boolean isIam(String name) {
        return iamEnabled && AWS_IAM.equals(name);
    }

    private boolean isLambda(String name) {
        return SamTransformProcessor.isTruthy(authorizers.get(name).path("FunctionArn"));
    }

    // ── What guards a route ──────────────────────────────────────────────────

    /**
     * What guards the route of an event: the authorizer its own {@code Auth} names, or else the API's default. Any
     * other name than a defined authorizer, {@code AWS_IAM} where it is enabled, or {@code NONE} where there is a
     * default to leave out, is refused.
     */
    Guard ofEvent(String functionId, String eventId, String method, JsonNode eventAuth) {
        if (!SamTransformProcessor.isTruthy(eventAuth)) {
            return ofDefault(method);
        }
        JsonNode requested = parameters.apply(eventAuth.path("Authorizer"));
        String name;
        if (!SamTransformProcessor.isTruthy(requested)) {
            if (defaultAuthorizer == null) {
                throw invalidEvent(functionId, eventId, "'Auth' section requires either an explicit 'Authorizer' set "
                        + "or a 'DefaultAuthorizer' configured on the HttpApi.");
            }
            name = defaultAuthorizer;
        } else if (requested.isString()) {
            name = JsonNodes.asText(requested);
        } else {
            throw invalidEvent(functionId, eventId, "The method authorizer must be a string with a corresponding "
                    + "dict entry in the api authorizer.");
        }
        if (NONE.equals(name) && !isDefined(NONE)) {
            if (defaultAuthorizer == null) {
                throw invalidEvent(functionId, eventId, "'NONE' is only a valid value when a DefaultAuthorizer on "
                        + "the API is specified.");
            }
            return new Guard(null, null);
        }
        if (!isDefined(name)) {
            throw invalidEvent(functionId, eventId, "Unable to set Authorizer [" + name + "] because it wasn't "
                    + "defined in the API's Authorizers.");
        }
        JsonNode scopes = eventAuth.path("AuthorizationScopes");
        if (!isScopeList(scopes)) {
            throw invalidEvent(functionId, eventId, "'AuthorizationScopes' must be a list of strings.");
        }
        // API Gateway refuses the scopes of a route with a Lambda authorizer, which would not check them.
        if (SamTransformProcessor.isTruthy(scopes) && !isIam(name) && isLambda(name)) {
            throw invalidEvent(functionId, eventId, "AuthorizationScopes is only supported for OAuth2 Authorizer.");
        }
        return new Guard(name, SamTransformProcessor.isTruthy(scopes) && !isIam(name) ? scopes : ownScopes(name));
    }

    /** SAM leaves the default authorizer off {@code OPTIONS}, so that a browser's preflight request gets an answer. */
    private Guard ofDefault(String method) {
        return defaultAuthorizer == null || "OPTIONS".equalsIgnoreCase(method)
                ? new Guard(null, null) : new Guard(defaultAuthorizer, ownScopes(defaultAuthorizer));
    }

    private JsonNode ownScopes(String name) {
        JsonNode scopes = isIam(name) ? mapper.missingNode() : authorizers.get(name).path("AuthorizationScopes");
        return SamTransformProcessor.isTruthy(scopes) ? scopes : mapper.createArrayNode();
    }

    // ── Authorizer and route resources ───────────────────────────────────────

    Set<String> authorizerNames() {
        return authorizers.keySet();
    }

    /** Whether a route under {@code guard} names an authorizer resource; {@code AWS_IAM} is built in. */
    boolean usesAuthorizer(Guard guard) {
        return !guard.isPublic() && !isIam(guard.authorizer());
    }

    /** Sets what {@code guard} asks for on an {@code AWS::ApiGatewayV2::Route}, except for its {@code AuthorizerId}. */
    void apply(Guard guard, ObjectNode routeProperties) {
        if (!usesAuthorizer(guard)) {
            routeProperties.put("AuthorizationType", guard.isPublic() ? NONE : AWS_IAM);
        } else if (isLambda(guard.authorizer())) {
            routeProperties.put("AuthorizationType", "CUSTOM");
        } else {
            routeProperties.put("AuthorizationType", "JWT");
            if (!guard.scopes().isEmpty()) {
                routeProperties.set("AuthorizationScopes", guard.scopes().deepCopy());
            }
        }
    }

    /** The {@code AWS::ApiGatewayV2::Authorizer} of the authorizer called {@code name}. */
    ObjectNode authorizerResource(String name) {
        ObjectNode resource = mapper.createObjectNode().put("Type", "AWS::ApiGatewayV2::Authorizer");
        ObjectNode properties = resource.putObject("Properties");
        properties.putObject("ApiId").put("Ref", apiId);
        properties.put("Name", name);
        JsonNode authorizer = authorizers.get(name);
        if (isLambda(name)) {
            properties.put("AuthorizerType", "REQUEST");
            lambdaSettings(name, authorizer).forEach((setting, value) ->
                    properties.set(Character.toUpperCase(setting.charAt(0)) + setting.substring(1), value));
            invokeRole(authorizer).ifPresent(role -> properties.set("AuthorizerCredentialsArn", role));
            return resource;
        }
        properties.put("AuthorizerType", "JWT");
        properties.set("IdentitySource", jwtIdentitySource(name, authorizer));
        ObjectNode jwt = properties.putObject("JwtConfiguration");
        jwtSettings(authorizer).forEach((setting, value) ->
                jwt.set(Character.toUpperCase(setting.charAt(0)) + setting.substring(1), value));
        return resource;
    }

    /** The function of each authorizer that asks SAM to let API Gateway invoke it, by the authorizer's name. */
    Map<String, JsonNode> functionsToPermit() {
        Map<String, JsonNode> functions = new LinkedHashMap<>();
        authorizers.forEach((name, authorizer) -> {
            JsonNode permit = parameters.apply(authorizer.path("EnableFunctionDefaultPermissions"));
            if (SamTransformProcessor.isTruthy(permit)) {
                if (!permit.isBoolean()) {
                    throw invalid("Property 'Authorizers." + name + ".EnableFunctionDefaultPermissions' should be a "
                            + "boolean.");
                }
                functions.put(name, authorizer.path("FunctionArn"));
            }
        });
        return functions;
    }

    /** The settings of a Lambda authorizer under the names the resource and the OpenAPI extension share. */
    private Map<String, JsonNode> lambdaSettings(String name, JsonNode authorizer) {
        Map<String, JsonNode> settings = new LinkedHashMap<>();
        settings.put("authorizerUri", SamTransformProcessor.lambdaInvokeUri(mapper, "AuthorizerArn",
                authorizer.path("FunctionArn").deepCopy()));
        settings.put("authorizerPayloadFormatVersion",
                SamTransformProcessor.versionText(authorizer.path("AuthorizerPayloadFormatVersion")));
        if (SamTransformProcessor.isTruthy(authorizer.path("EnableSimpleResponses"))) {
            settings.put("enableSimpleResponses", authorizer.path("EnableSimpleResponses").deepCopy());
        }
        JsonNode identity = authorizer.path("Identity");
        if (SamTransformProcessor.isTruthy(identity)) {
            if (!identity.isObject()) {
                throw invalid("Property 'Auth.Authorizers." + name + ".Identity' should be a map.");
            }
            ArrayNode sources = lambdaIdentitySource(name, identity);
            if (!sources.isEmpty()) {
                settings.put("identitySource", sources);
            }
            if (identity.hasNonNull("ReauthorizeEvery")) {
                settings.put("authorizerResultTtlInSeconds", identity.path("ReauthorizeEvery").deepCopy());
            }
        }
        return settings;
    }

    private static Optional<JsonNode> invokeRole(JsonNode authorizer) {
        JsonNode role = authorizer.path("FunctionInvokeRole");
        return SamTransformProcessor.isTruthy(role) && !NONE.equals(JsonNodes.asText(role, null))
                ? Optional.of(role.deepCopy()) : Optional.empty();
    }

    private ArrayNode lambdaIdentitySource(String name, JsonNode identity) {
        ArrayNode sources = mapper.createArrayNode();
        IDENTITY_PREFIXES.forEach((property, prefix) -> {
            JsonNode values = parameters.apply(identity.path(property));
            if (!SamTransformProcessor.isTruthy(values)) {
                return;
            }
            if (!values.isArray()) {
                throw invalidIdentity(name, property);
            }
            for (JsonNode value : values) {
                if (!value.isString()) {
                    throw invalidIdentity(name, property);
                }
                sources.add(prefix + JsonNodes.asText(value));
            }
        });
        return sources;
    }

    private static Map<String, String> identityPrefixes() {
        Map<String, String> prefixes = new LinkedHashMap<>();
        prefixes.put("Headers", "$request.header.");
        prefixes.put("QueryStrings", "$request.querystring.");
        prefixes.put("StageVariables", "$stageVariables.");
        prefixes.put("Context", "$context.");
        return prefixes;
    }

    private AwsException invalidIdentity(String name, String property) {
        return invalid("Property 'Authorizers." + name + ".Identity." + property + "' should be a list of strings.");
    }

    /**
     * SAM rejects a JWT authorizer with no {@code IdentitySource}. It takes one as a list; a single string is taken
     * too, as {@code AWS::ApiGatewayV2::Authorizer} takes it.
     */
    private ArrayNode jwtIdentitySource(String name, JsonNode authorizer) {
        JsonNode source = authorizer.path("IdentitySource");
        if (source.isString()) {
            return mapper.createArrayNode().add(JsonNodes.asText(source));
        }
        if (source.isArray() && !source.isEmpty()) {
            return (ArrayNode) source.deepCopy();
        }
        throw new AwsException("ValidationError",
                "OAuth2 Authorizer must define 'IdentitySource'; authorizer " + name, 400);
    }

    /** SAM lower-cases every key of a {@code JwtConfiguration} before reading it, so any casing is taken. */
    private static Map<String, JsonNode> jwtSettings(JsonNode authorizer) {
        Map<String, JsonNode> settings = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : authorizer.path("JwtConfiguration").properties()) {
            if ("issuer".equalsIgnoreCase(entry.getKey())) {
                settings.put("issuer", entry.getValue().deepCopy());
            } else if ("audience".equalsIgnoreCase(entry.getKey())) {
                settings.put("audience", entry.getValue().deepCopy());
            }
        }
        return settings;
    }

    // ── Operations of a DefinitionBody ───────────────────────────────────────

    /**
     * Adds the authorizers to the document of a {@code DefinitionBody}, whose operations may name them.
     *
     * @param inline whether the API's definition is written in the template, or generated from its events
     */
    void addSchemes(JsonNode body, boolean inline) {
        if (!declared) {
            return;
        }
        if (!inline) {
            throw invalid("Auth works only with inline OpenApi specified in the 'DefinitionBody' property.");
        }
        if (body.isMissingNode()) {
            return;
        }
        // The template engine keeps only the result of an intrinsic function, so what is written beside one is lost.
        if (!(body instanceof ObjectNode document) || !document.path("paths").isObject()
                || !OPENAPI_3.matcher(JsonNodes.asText(document.path("openapi"), "")).matches()
                || CloudFormationTemplateEngine.callsIntrinsic(document)
                || CloudFormationTemplateEngine.callsIntrinsic(document.path("paths"))) {
            throw invalid("Unable to add Auth configuration because 'DefinitionBody' does not contain a valid "
                    + "OpenApi definition.");
        }
        ObjectNode schemes = object(object(document, "components"), "securitySchemes");
        if (iamEnabled) {
            schemes.putObject(AWS_IAM).put("type", "apiKey").put("name", "Authorization").put("in", "header")
                    .put("x-amazon-apigateway-authtype", "awsSigv4");
        }
        authorizers.forEach((name, authorizer) -> schemes.set(name, scheme(name, authorizer)));
    }

    /** The security scheme SAM's {@code ApiGatewayV2Authorizer.generate_openapi} makes of an authorizer. */
    private ObjectNode scheme(String name, JsonNode authorizer) {
        ObjectNode scheme = mapper.createObjectNode();
        ObjectNode extension = mapper.createObjectNode();
        if (isLambda(name)) {
            scheme.put("type", "apiKey").put("name", "Unused").put("in", "header");
            extension.put("type", "request");
            lambdaSettings(name, authorizer).forEach(extension::set);
            invokeRole(authorizer).ifPresent(role -> extension.set("authorizerCredentials", role));
        } else {
            scheme.put("type", "oauth2");
            extension.put("type", "jwt");
            extension.set("identitySource", jwtIdentitySource(name, authorizer));
            ObjectNode jwt = extension.putObject("jwtConfiguration");
            jwtSettings(authorizer).forEach(jwt::set);
        }
        scheme.set("x-amazon-apigateway-authorizer", extension);
        return scheme;
    }

    /**
     * Has {@code operation} ask for what an event's own {@code Auth} asks for, besides what it asks for already. An
     * empty requirement would let every caller in beside it, so it is left out.
     */
    void guard(ObjectNode operation, Guard guard) {
        if (guard.isPublic()) {
            // SAM writes a requirement called NONE. An empty list is OpenAPI's own way to say it.
            operation.set("security", mapper.createArrayNode());
            return;
        }
        JsonNode existing = operation.path("security");
        if (SamTransformProcessor.isTruthy(existing) && !existing.isArray()) {
            throw invalid("Type of security must be a list");
        }
        ArrayNode security = mapper.createArrayNode();
        existing.valueStream().filter(requirement -> !requirement.isObject() || !requirement.isEmpty())
                .forEach(security::add);
        security.addObject().set(guard.authorizer(), guard.scopes().deepCopy());
        operation.set("security", security);
    }

    /**
     * Has every operation with an integration ask for the default authorizer, except {@code OPTIONS}, those that ask
     * for something already and those in {@code opened}, whose event asks for no authorizer. SAM takes an absent, null
     * or empty {@code security} as unset.
     */
    void guardOthers(JsonNode body, Set<JsonNode> opened) {
        if (defaultAuthorizer == null || body.isMissingNode()) {
            return;
        }
        for (JsonNode path : body.path("paths")) {
            for (JsonNode pathItem : branches(path)) {
                for (Map.Entry<String, JsonNode> entry : pathItem.properties()) {
                    Guard guard = ofDefault(entry.getKey());
                    if (guard.isPublic() || !entry.getValue().isObject()) {
                        continue;
                    }
                    for (JsonNode operation : branches(entry.getValue())) {
                        if (SamTransformProcessor.isTruthy(operation.path("x-amazon-apigateway-integration"))
                                && !SamTransformProcessor.isTruthy(operation.path("security"))
                                && !opened.contains(operation)) {
                            guard((ObjectNode) operation, guard);
                        }
                    }
                }
            }
        }
    }

    /** What {@code node} may turn out to be: the node itself, or both branches of an {@code Fn::If}. */
    List<JsonNode> branches(JsonNode node) {
        List<JsonNode> branches = new ArrayList<>();
        if (node.path("Fn::If").isArray()) {
            for (int i = 1; i < node.path("Fn::If").size(); i++) {
                if (!SamTransformProcessor.isNoValue(node.path("Fn::If").get(i))) {
                    branches.add(node.path("Fn::If").get(i));
                }
            }
        } else {
            branches.add(node);
        }
        for (JsonNode branch : branches) {
            if (!branch.isObject() || CloudFormationTemplateEngine.callsIntrinsic(branch)) {
                throw invalid("Unable to add events and Auth configuration because 'DefinitionBody' does not write "
                        + "every path and operation inline.");
            }
        }
        return branches;
    }

    private ObjectNode object(ObjectNode parent, String name) {
        JsonNode existing = parent.path(name);
        if (existing.isMissingNode() || existing.isNull()) {
            return parent.putObject(name);
        }
        if (!(existing instanceof ObjectNode object) || CloudFormationTemplateEngine.callsIntrinsic(object)) {
            throw invalid("'" + name + "' of 'DefinitionBody' must be a map.");
        }
        return object;
    }

    private AwsException invalid(String reason) {
        return SamTransformProcessor.invalidResource(apiId, reason);
    }

    private static AwsException invalidEvent(String functionId, String eventId, String reason) {
        return SamTransformProcessor.invalidResource(functionId,
                "Event with id [" + eventId + "] is invalid. " + reason);
    }
}
