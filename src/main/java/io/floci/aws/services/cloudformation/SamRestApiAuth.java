package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/** Translates the supported explicit REST API authentication controls into inline OpenAPI. */
final class SamRestApiAuth {

    private static final Set<String> METHODS = Set.of(
            "get", "put", "post", "delete", "options", "head", "patch", "trace",
            "x-amazon-apigateway-any-method");
    private static final Set<String> SUPPORTED = Set.of("AddApiKeyRequiredToCorsPreflight",
            "AddDefaultAuthorizerToCorsPreflight", "ApiKeyRequired", "Authorizers", "DefaultAuthorizer", "InvokeRole",
            "ResourcePolicy", "UsagePlan");
    private static final String AWS_IAM = "AWS_IAM";
    private static final Set<String> EVENT_PROPERTIES = Set.of("ApiKeyRequired", "AuthorizationScopes", "Authorizer",
            "InvokeRole", "OverrideApiAuth", "ResourcePolicy");
    /** What SAM writes into {@code security} for an event that leaves a default of the API out. */
    private static final String NO_AUTHORIZER = "NONE";
    private static final String NO_API_KEY = "api_key_false";
    private static final Set<String> RESOURCE_POLICY_PROPERTIES = Set.of(
            "AwsAccountWhitelist", "AwsAccountBlacklist", "CustomStatements", "IntrinsicVpcBlacklist",
            "IntrinsicVpcWhitelist", "IntrinsicVpceBlacklist", "IntrinsicVpceWhitelist", "IpRangeBlacklist",
            "IpRangeWhitelist", "SourceVpcBlacklist", "SourceVpcWhitelist");
    private static final String SOURCE_VPC = "aws:SourceVpc";
    private static final String SOURCE_VPCE = "aws:SourceVpce";
    private static final Pattern OPENAPI_3 = Pattern.compile("3(\\.\\d)(\\.\\d)?");
    private static final Pattern PATH_PARAMETER = Pattern.compile("\\{[a-zA-Z0-9._-]+\\+?}");

    private final ObjectMapper mapper;
    private final JsonNode auth;
    private final SamRestApiAuthorizers authorizers;
    private final String defaultAuthorizer;
    private final boolean authorizePreflight;
    private final boolean keyRequired;
    private final boolean keyOnPreflight;

    /**
     * @param auth the {@code Auth} of the API
     * @param parameters replaces the references to template parameters in a node, as SAM does before it reads one
     */
    SamRestApiAuth(ObjectMapper mapper, JsonNode auth, UnaryOperator<JsonNode> parameters) {
        if (!auth.isMissingNode() && !auth.isNull() && !auth.isObject()) {
            throw invalid("Auth must be an object.");
        }
        for (String property : auth.propertyNames()) {
            if (!SUPPORTED.contains(property)) {
                throw invalid("Unsupported Auth property: " + property + ".");
            }
        }
        this.mapper = mapper;
        this.auth = auth;
        JsonNode declared = auth.path("Authorizers");
        // The SAM reference lists AWS_IAM among the values of Authorizers, which then guards every operation.
        boolean onlyIam = AWS_IAM.equals(JsonNodes.asText(declared, null));
        this.authorizers = new SamRestApiAuthorizers(mapper, onlyIam ? mapper.missingNode() : declared, parameters);
        String named = defaultAuthorizer(parameters.apply(auth.path("DefaultAuthorizer")));
        this.defaultAuthorizer = named == null && onlyIam ? AWS_IAM : named;
        this.authorizePreflight = preflightFlag("AddDefaultAuthorizerToCorsPreflight", parameters);
        if (auth.has("ApiKeyRequired") && !auth.path("ApiKeyRequired").isBoolean()) {
            throw invalid("ApiKeyRequired must be a boolean.");
        }
        this.keyRequired = JsonNodes.asBoolean(auth.path("ApiKeyRequired"), false);
        this.keyOnPreflight = preflightFlag("AddApiKeyRequiredToCorsPreflight", parameters);
    }

    /** Whether {@code version}, a document's {@code openapi}, is one SAM edits as OpenAPI 3, as text or a number. */
    static boolean isOpenApi3Version(JsonNode version) {
        return OPENAPI_3.matcher(JsonNodes.asText(version, "")).matches();
    }

    private String defaultAuthorizer(JsonNode name) {
        if (name.isMissingNode()) {
            return null;
        }
        if (!name.isString()) {
            throw invalid("DefaultAuthorizer must be a string.");
        }
        if (!isAuthorizer(JsonNodes.asText(name))) {
            throw invalid("Unable to set DefaultAuthorizer because '" + JsonNodes.asText(name)
                    + "' was not defined in 'Authorizers'.");
        }
        return JsonNodes.asText(name);
    }

    private boolean preflightFlag(String property, UnaryOperator<JsonNode> parameters) {
        JsonNode flag = parameters.apply(auth.path(property));
        if (flag.isMissingNode() || flag.isNull()) {
            return true;
        }
        if (!flag.isBoolean()) {
            throw invalid(property + " must be a boolean.");
        }
        return flag.booleanValue();
    }

    private boolean isAuthorizer(String name) {
        return AWS_IAM.equals(name) || authorizers.contains(name);
    }

    /** The authorizer of the operations that name none, or null. */
    String defaultAuthorizer() {
        return defaultAuthorizer;
    }

    /** The function of each authorizer that API Gateway is to be let invoke, by the authorizer's name. */
    Map<String, JsonNode> functionsToPermit() {
        return authorizers.functionsToPermit();
    }

    void apply(JsonNode body, JsonNode stage) {
        applyDefaults(body);
        if (SamTransformProcessor.isTruthy(auth.path("ResourcePolicy"))) {
            applyResourcePolicy(auth.path("ResourcePolicy"), (ObjectNode) body, body.path("paths").propertyNames(),
                    stage);
        }
        relocateOpenApiSchemes(body);
    }

    /**
     * Has {@code operation} ask for what the event's own {@code Auth} asks for, besides what it asks for already. The
     * defaults of the API are added later, except for those the event leaves out.
     */
    void guard(SamEvent event, JsonNode eventAuth, ObjectNode document, ObjectNode operation) {
        for (String property : eventAuth.propertyNames()) {
            if (!EVENT_PROPERTIES.contains(property)) {
                throw event.invalid("Unsupported Auth property: " + property + ".");
            }
        }
        JsonNode authorizer = eventAuth.path("Authorizer");
        boolean named = SamTransformProcessor.isTruthy(authorizer);
        if (!named && SamTransformProcessor.isTruthy(eventAuth.path("AuthorizationScopes"))) {
            throw event.invalid("AuthorizationScopes works only when Authorizer is set");
        }
        if (named) {
            String name = JsonNodes.asText(authorizer, null);
            if (NO_AUTHORIZER.equals(name)) {
                if (defaultAuthorizer == null) {
                    throw event.invalid("Unable to set Authorizer because 'NONE' is only a valid value when a "
                            + "DefaultAuthorizer on the API is specified.");
                }
            } else if (AWS_IAM.equals(name)) {
                addScheme(document, name, true);
            } else if (!authorizers.contains(name)) {
                throw event.invalid("Unable to set Authorizer [" + name + "] because it wasn't defined in the API's "
                        + "Authorizers.");
            }
            require(operation, name, scopes(event, eventAuth.path("AuthorizationScopes"), name));
        }
        if (eventAuth.hasNonNull("ApiKeyRequired")) {
            if (SamTransformProcessor.isTruthy(eventAuth.path("ApiKeyRequired"))) {
                addScheme(document, "api_key", false);
                require(operation, "api_key", mapper.createArrayNode());
            } else if (keyRequired) {
                require(operation, NO_API_KEY, mapper.createArrayNode());
            } else {
                throw event.invalid("Unable to set ApiKeyRequired [False] because the related API does not specify "
                        + "any ApiKeyRequired.");
            }
        }
    }

    /** The scopes of an event replace those of the authorizer, also when it lists none. */
    private ArrayNode scopes(SamEvent event, JsonNode declared, String authorizer) {
        if (!authorizers.contains(authorizer) || declared.isMissingNode() || declared.isNull()) {
            return authorizers.scopes(authorizer);
        }
        if (!(declared instanceof ArrayNode scopes)) {
            throw event.invalid("AuthorizationScopes must be a list.");
        }
        return scopes.deepCopy();
    }

    private void require(ObjectNode operation, String scheme, ArrayNode scopes) {
        JsonNode existing = operation.path("security");
        if (!existing.isMissingNode() && !existing.isArray()) {
            throw invalid("Operation security must be an array.");
        }
        ArrayNode security = existing.isArray() ? (ArrayNode) existing : operation.putArray("security");
        for (JsonNode requirement : security) {
            if (requirement instanceof ObjectNode required && required.has(scheme)) {
                required.set(scheme, scopes);
                return;
            }
        }
        security.addObject().set(scheme, scopes);
    }

    /** What the operation called {@code name} may turn out to be, or nothing when the path has none. */
    List<ObjectNode> operations(JsonNode pathItem, String name) {
        List<ObjectNode> operations = new ArrayList<>();
        for (JsonNode path : branches(pathItem)) {
            for (JsonNode operation : path.has(name) ? branches(path.path(name)) : List.<JsonNode>of()) {
                if (!(operation instanceof ObjectNode object)) {
                    throw invalid("Auth requires inline operation objects.");
                }
                operations.add(object);
            }
        }
        return operations;
    }

    /** Whether the operation called {@code name} is written as an {@code Fn::If}. */
    boolean isConditional(JsonNode pathItem, String name) {
        return branches(pathItem).stream().anyMatch(path -> path.path(name).has("Fn::If"));
    }

    /** Adds the statements of {@code settings} for the operations {@code paths} have to the document's policy. */
    void applyResourcePolicy(JsonNode settings, ObjectNode document, Collection<String> paths, JsonNode stage) {
        if (!settings.isObject()) {
            throw invalid("ResourcePolicy must be an object.");
        }
        settings.propertyNames().iterator().forEachRemaining(name -> {
            if (!RESOURCE_POLICY_PROPERTIES.contains(name)) {
                throw invalid("Unsupported ResourcePolicy property: " + name + ".");
            }
        });
        JsonNode existing = document.path("x-amazon-apigateway-policy");
        if (CloudFormationTemplateEngine.callsIntrinsic(document)
                || CloudFormationTemplateEngine.callsIntrinsic(existing)) {
            throw invalid("ResourcePolicy requires an inline DefinitionBody and inline policy object.");
        }
        ObjectNode policy = mapper.createObjectNode();
        if (SamTransformProcessor.isTruthy(existing)) {
            if (!(existing instanceof ObjectNode object)) {
                throw invalid("x-amazon-apigateway-policy must be an object.");
            }
            policy = object.deepCopy();
        }
        for (String path : paths) {
            ArrayNode resources = policyResources(path, document.path("paths").path(path), stage);
            addAccountPolicy(policy, settings.path("AwsAccountWhitelist"), "Allow", resources);
            addAccountPolicy(policy, settings.path("AwsAccountBlacklist"), "Deny", resources);
            addIpPolicy(policy, settings.path("IpRangeWhitelist"), "NotIpAddress", resources);
            addIpPolicy(policy, settings.path("IpRangeBlacklist"), "IpAddress", resources);
            addVpcPolicy(policy, settings, "Blacklist", "StringEquals", resources);
            addVpcPolicy(policy, settings, "Whitelist", "StringNotEquals", resources);
            document.set("x-amazon-apigateway-policy", policy);
        }
        JsonNode custom = settings.path("CustomStatements");
        if (SamTransformProcessor.isTruthy(custom)) {
            if (!custom.isObject() && !custom.isArray()) {
                throw invalid("ResourcePolicy CustomStatements must be an object or array.");
            }
            appendPolicyStatements(policy, custom, true);
            document.set("x-amazon-apigateway-policy", policy);
        }
    }

    private ArrayNode policyResources(String path, JsonNode pathItem, JsonNode stage) {
        ArrayNode resources = mapper.createArrayNode();
        String resourcePath = PATH_PARAMETER.matcher(path).replaceAll("*");
        for (JsonNode branch : conditionalContents(pathItem)) {
            Iterator<String> methods = branch.propertyNames().iterator();
            while (methods.hasNext()) {
                String method = methods.next();
                method = "any".equalsIgnoreCase(method) || "x-amazon-apigateway-any-method".equalsIgnoreCase(method)
                        ? "*" : method.toUpperCase(Locale.ROOT);
                ObjectNode resource = mapper.createObjectNode();
                resource.putArray("Fn::Sub").add("execute-api:/${__Stage__}/" + method + resourcePath)
                        .add(mapper.createObjectNode().set("__Stage__", stage.deepCopy()));
                resources.add(resource);
            }
        }
        return resources;
    }

    private void addAccountPolicy(ObjectNode policy, JsonNode accounts, String effect, ArrayNode resources) {
        if (!SamTransformProcessor.isTruthy(accounts)) {
            return;
        }
        if (!accounts.isArray() && !accounts.isObject()) {
            throw invalid("ResourcePolicy account lists must be arrays or intrinsic objects.");
        }
        ObjectNode statement = mapper.createObjectNode().put("Effect", effect).put("Action", "execute-api:Invoke");
        statement.set("Resource", resources.deepCopy());
        // An intrinsic function may give a list, which would name nobody inside another list.
        statement.set("Principal", mapper.createObjectNode().set("AWS", accounts.deepCopy()));
        appendPolicyStatements(policy, statement, false);
    }

    private void addIpPolicy(ObjectNode policy, JsonNode ranges, String operator, ArrayNode resources) {
        if (SamTransformProcessor.isTruthy(ranges)) {
            addConditionalDenial(policy, operator, mapper.createObjectNode().set("aws:SourceIp", ranges.deepCopy()),
                    resources);
        }
    }

    /** The lists whose names end in {@code kind}: VPCs and endpoints by their IDs, or as intrinsic functions. */
    private void addVpcPolicy(ObjectNode policy, JsonNode settings, String kind, String operator,
                              ArrayNode resources) {
        ObjectNode sources = mapper.createObjectNode();
        for (JsonNode source : list(settings, "SourceVpc" + kind)) {
            String id = JsonNodes.asText(source, "");
            if (!id.startsWith("vpc-") && !id.startsWith("vpce-")) {
                throw invalid("ResourcePolicy SourceVpc" + kind + " must be a list of strings that start with vpc- or "
                        + "vpce-. Use IntrinsicVpc" + kind + " or IntrinsicVpce" + kind
                        + " for values that use intrinsic functions.");
            }
            sources.withArray(id.startsWith("vpc-") ? SOURCE_VPC : SOURCE_VPCE).add(id);
        }
        list(settings, "IntrinsicVpc" + kind).forEach(vpc -> sources.withArray(SOURCE_VPC).add(vpc.deepCopy()));
        list(settings, "IntrinsicVpce" + kind)
                .forEach(endpoint -> sources.withArray(SOURCE_VPCE).add(endpoint.deepCopy()));
        if (!sources.isEmpty()) {
            addConditionalDenial(policy, operator, sources, resources);
        }
    }

    private JsonNode list(JsonNode settings, String property) {
        JsonNode list = settings.path(property);
        if (list.isMissingNode() || list.isNull()) {
            return mapper.createArrayNode();
        }
        if (!list.isArray()) {
            throw invalid("ResourcePolicy " + property + " must be a list.");
        }
        return list;
    }

    /** Allows everyone, except for a call that meets the condition. */
    private void addConditionalDenial(ObjectNode policy, String operator, JsonNode keys, ArrayNode resources) {
        ArrayNode statements = mapper.createArrayNode();
        for (String effect : List.of("Allow", "Deny")) {
            ObjectNode statement = statements.addObject().put("Effect", effect).put("Action", "execute-api:Invoke");
            statement.set("Resource", resources.deepCopy());
            statement.put("Principal", "*");
        }
        ((ObjectNode) statements.get(1)).putObject("Condition").set(operator, keys);
        appendPolicyStatements(policy, statements, true);
    }

    private void appendPolicyStatements(ObjectNode policy, JsonNode additions, boolean unique) {
        policy.put("Version", "2012-10-17");
        JsonNode previous = policy.path("Statement");
        if (previous.isMissingNode() || previous.isNull()) {
            policy.set("Statement", additions.deepCopy());
            return;
        }
        ArrayNode statements = previous.isArray() ? (ArrayNode) previous.deepCopy() : mapper.createArrayNode().add(previous);
        Iterable<JsonNode> incoming = additions.isArray() ? additions : List.of(additions);
        for (JsonNode statement : incoming) {
            if (!unique || !hasStatement(statements, statement)) {
                statements.add(statement.deepCopy());
            }
        }
        policy.set("Statement", statements);
    }

    private boolean hasStatement(ArrayNode statements, JsonNode candidate) {
        for (JsonNode statement : statements) {
            if (statement.equals(candidate)) {
                return true;
            }
        }
        return false;
    }

    private void relocateOpenApiSchemes(JsonNode body) {
        if (!(body instanceof ObjectNode document) || document.hasNonNull("swagger")) {
            return;
        }
        JsonNode version = document.path("openapi");
        JsonNode definitions = document.path("securityDefinitions");
        if (version.isString() && isOpenApi3Version(version)
                && SamTransformProcessor.isTruthy(definitions)) {
            if (!SamTransformProcessor.isTruthy(document.path("components"))) {
                document.set("components", mapper.createObjectNode());
            }
            requireNoLostGuard(document, definitions);
            object(document, "components").set("securitySchemes", definitions);
            document.remove("securityDefinitions");
        }
    }

    /**
     * SAM's {@code securityDefinitions} replace the document's own schemes. An import passes over a requirement
     * without a scheme, so an operation that a replaced authorizer guards would need an API key at most.
     */
    private void requireNoLostGuard(ObjectNode document, JsonNode definitions) {
        JsonNode components = document.path("components");
        JsonNode replaced = components.path("securitySchemes");
        if (CloudFormationTemplateEngine.callsIntrinsic(components)
                || CloudFormationTemplateEngine.callsIntrinsic(replaced)) {
            throw invalid("components.securitySchemes must be written inline, not as an intrinsic function.");
        }
        Set<String> lost = new HashSet<>(replaced.propertyNames());
        lost.removeAll(definitions.propertyNames());
        if (lost.isEmpty()) {
            return;
        }
        forEachOperation(document, (method, operation) -> {
            JsonNode security = operation.has("security") ? operation.path("security") : document.path("security");
            if (operation.has("Fn::If") || holdsIntrinsic(security)) {
                throw invalid("The schemes of Auth replace those in components.securitySchemes, and an intrinsic "
                        + "function hides which of them guard a " + method + " operation.");
            }
            boolean authorizer = false;
            boolean key = false;
            boolean losesAuthorizer = false;
            boolean losesKey = false;
            for (JsonNode requirement : security) {
                for (String name : requirement.propertyNames()) {
                    authorizer |= isAuthorizer(definitions.path(name));
                    key |= isKey(definitions.path(name));
                    losesAuthorizer |= lost.contains(name) && isAuthorizer(replaced.path(name));
                    losesKey |= lost.contains(name) && isKey(replaced.path(name));
                }
            }
            if (losesAuthorizer && !authorizer || losesKey && !key && !authorizer) {
                throw invalid("The schemes of Auth replace those in components.securitySchemes, and no authorizer is "
                        + "left to guard a " + method + " operation. Define it in Auth.Authorizers.");
            }
        });
    }

    private static boolean holdsIntrinsic(JsonNode security) {
        return security.isObject() || security.valueStream().anyMatch(CloudFormationTemplateEngine::callsIntrinsic);
    }

    /** What an import makes an authorizer, or IAM authorization, of; also a scheme that is not known before that. */
    private static boolean isAuthorizer(JsonNode scheme) {
        return scheme.has("x-amazon-apigateway-authtype") || scheme.has("x-amazon-apigateway-authorizer")
                || CloudFormationTemplateEngine.callsIntrinsic(scheme);
    }

    private static boolean isKey(JsonNode scheme) {
        return !isAuthorizer(scheme) && "x-api-key".equalsIgnoreCase(JsonNodes.asText(scheme.path("name")));
    }

    private void applyDefaults(JsonNode body) {
        if (auth.isEmpty()) {
            return;
        }
        if (!(body instanceof ObjectNode document) || !body.path("paths").isObject()) {
            throw invalid("Auth requires an inline DefinitionBody with a paths object.");
        }
        if (defaultAuthorizer == null && !keyRequired && authorizers.names().isEmpty()) {
            // Like SAM, an Auth that selects no default, such as ApiKeyRequired: false alone,
            // leaves operation security as written after checking what SAM checks for any Auth.
            requireSamDocument(document);
            return;
        }
        // The template engine keeps only an intrinsic function's result, and the importer reads a
        // document naming both versions as OpenAPI 3: either way the defaults would be lost.
        if (CloudFormationTemplateEngine.callsIntrinsic(document)) {
            throw invalid("Auth requires a DefinitionBody written inline, not as an intrinsic function.");
        }
        if (document.has("swagger") && document.has("openapi")) {
            throw invalid("Auth requires a DefinitionBody that declares swagger or openapi, not both.");
        }
        boolean swagger = "2.0".equals(JsonNodes.asText(body.path("swagger")));
        if (!swagger && !JsonNodes.asText(body.path("openapi")).startsWith("3.0.")) {
            throw invalid("Auth currently supports Swagger 2.0 and OpenAPI 3.0 only.");
        }
        ObjectNode definitions = swagger ? object(document, "securityDefinitions")
                : object(object(document, "components"), "securitySchemes");
        authorizers.names().forEach(name -> addAuthorizer(document, name));
        if (AWS_IAM.equals(defaultAuthorizer)) {
            addScheme(document, AWS_IAM, true);
        }
        if (keyRequired) {
            addScheme(document, "api_key", false);
        }
        forEachOperation(document, (method, operation) -> {
            // SAM reads one level of Fn::If around an operation and skips a branch without
            // an integration, so a nested Fn::If there is left as written, without defaults.
            if (!operation.has("Fn::If")) {
                applyDefaults(operation, "options".equals(method), definitions);
            }
        });
    }

    /** Visits the operations of the document, or each branch of an {@code Fn::If}, which may be another one. */
    private void forEachOperation(ObjectNode document, BiConsumer<String, ObjectNode> visitor) {
        Iterator<Map.Entry<String, JsonNode>> paths = document.path("paths").properties().iterator();
        while (paths.hasNext()) {
            for (JsonNode path : branches(paths.next().getValue())) {
                if (!path.isObject() || path.has("$ref")) {
                    throw invalid("Auth requires inline path objects.");
                }
                Iterator<Map.Entry<String, JsonNode>> methods = path.properties().iterator();
                while (methods.hasNext()) {
                    Map.Entry<String, JsonNode> method = methods.next();
                    if (!METHODS.contains(method.getKey())) {
                        continue;
                    }
                    for (JsonNode branch : conditionalContents(method.getValue())) {
                        if (!(branch instanceof ObjectNode operation)) {
                            throw invalid("Auth requires inline operation objects.");
                        }
                        visitor.accept(method.getKey(), operation);
                    }
                }
            }
        }
    }

    private void applyDefaults(ObjectNode operation, boolean preflight, ObjectNode definitions) {
        // SAM starts from the operation's own security, never the document's root security.
        ArrayNode security = security(operation.path("security"), definitions);
        boolean open = removeMarker(security, NO_AUTHORIZER, definitions);
        boolean keyless = removeMarker(security, NO_API_KEY, definitions);
        if (defaultAuthorizer != null && !open && (authorizePreflight || !preflight) && !hasAuthorizer(security)) {
            security.addObject().set(defaultAuthorizer, authorizers.scopes(defaultAuthorizer));
        }
        if (keyRequired && !keyless && (keyOnPreflight || !preflight) && !hasScheme(security, "api_key")) {
            security.addObject().putArray("api_key");
        }
        // An empty list would take the operation out of the document's root security.
        if (!security.isEmpty() || operation.has("security")) {
            operation.set("security", security);
        }
    }

    private boolean hasAuthorizer(ArrayNode security) {
        return hasScheme(security, AWS_IAM)
                || authorizers.names().stream().anyMatch(name -> hasScheme(security, name));
    }

    /**
     * The checks SAM makes for any non-empty Auth before it applies a default: SwaggerEditor.is_valid
     * wants a truthy swagger or an openapi of 3.x, and the SwaggerEditor constructor wants every
     * paths entry, and each branch of an {@code Fn::If} around one, to be an object.
     */
    private void requireSamDocument(ObjectNode document) {
        if (!SamTransformProcessor.isTruthy(document.path("swagger"))
                && !isOpenApi3Version(document.path("openapi"))) {
            throw invalid("Auth requires a Swagger or OpenAPI 3 DefinitionBody.");
        }
        Iterator<JsonNode> paths = document.path("paths").values().iterator();
        while (paths.hasNext()) {
            for (JsonNode path : conditionalContents(paths.next())) {
                if (!path.isObject()) {
                    throw invalid("Auth requires inline path objects.");
                }
            }
        }
    }

    /**
     * The values a path item may take when a default is added to its operations: as
     * {@link #conditionalContents}, refusing a nested {@code Fn::If}, as SAM does once it reads the
     * methods of the inner one. The template engine keeps only the chosen branch, so a default must
     * be written inside each branch, not beside the {@code Fn::If}.
     */
    private List<JsonNode> branches(JsonNode node) {
        List<JsonNode> branches = conditionalContents(node);
        for (JsonNode branch : branches) {
            if (branch.has("Fn::If")) {
                throw invalid("Auth does not support a nested Fn::If in paths.");
            }
        }
        return branches;
    }

    /**
     * SAM's get_conditional_contents: both branches of an {@code Fn::If} other than
     * {@code AWS::NoValue}, or the node itself.
     */
    static List<JsonNode> conditionalContents(JsonNode node) {
        if (!node.has("Fn::If")) {
            return List.of(node);
        }
        JsonNode arguments = node.get("Fn::If");
        if (!arguments.isArray()) {
            throw invalid("Fn::If must be a list.");
        }
        List<JsonNode> branches = new ArrayList<>();
        for (int i = 1; i < arguments.size(); i++) {
            JsonNode branch = arguments.get(i);
            if (!isNoValue(branch)) {
                branches.add(branch);
            }
        }
        return branches;
    }

    private static boolean isNoValue(JsonNode node) {
        return node.isObject() && node.size() == 1 && "AWS::NoValue".equals(JsonNodes.asText(node.path("Ref")));
    }

    private ArrayNode security(JsonNode value, ObjectNode definitions) {
        if (value.isMissingNode()) {
            return mapper.createArrayNode();
        }
        if (!value.isArray()) {
            throw invalid("Operation security must be an array.");
        }
        for (JsonNode requirement : value) {
            if (!requirement.isObject()) {
                throw invalid("Security requirements must be objects.");
            }
            requirement.properties().iterator().forEachRemaining(entry -> {
                JsonNode scopes = entry.getValue();
                JsonNode scheme = definitions.path(entry.getKey());
                if (!scopes.isArray() || !scheme.isObject() && !isMarker(entry.getKey())) {
                    throw invalid("Security requirements must reference defined schemes with an array of scopes.");
                }
                for (JsonNode scope : scopes) {
                    if (!scope.isString()) {
                        throw invalid("Security requirement scopes must be strings.");
                    }
                }
            });
        }
        return (ArrayNode) value.deepCopy();
    }

    private static boolean isMarker(String name) {
        return NO_AUTHORIZER.equals(name) || NO_API_KEY.equals(name);
    }

    /** Takes {@code marker} out of {@code security}, unless a scheme has that name; says whether it was there. */
    private static boolean removeMarker(ArrayNode security, String marker, ObjectNode definitions) {
        boolean marked = false;
        for (int i = security.size() - 1; i >= 0; i--) {
            if (security.get(i).has(marker) && !definitions.has(marker)) {
                security.remove(i);
                marked = true;
            }
        }
        return marked;
    }

    private boolean hasScheme(ArrayNode security, String name) {
        for (JsonNode requirement : security) {
            if (requirement.has(name)) {
                return true;
            }
        }
        return false;
    }

    /** SAM adds a scheme to {@code securityDefinitions}, which replace the schemes of an OpenAPI 3 document. */
    private void addScheme(ObjectNode document, String name, boolean iam) {
        if (!document.hasNonNull("swagger")) {
            defineScheme(object(object(document, "components"), "securitySchemes"), name, iam);
        }
        defineScheme(object(document, "securityDefinitions"), name, iam);
    }

    /** An authorizer of the API replaces a scheme of that name in the document. */
    private void addAuthorizer(ObjectNode document, String name) {
        if (!document.hasNonNull("swagger")) {
            object(object(document, "components"), "securitySchemes").set(name, authorizers.scheme(name));
        }
        object(document, "securityDefinitions").set(name, authorizers.scheme(name));
    }

    private void defineScheme(ObjectNode definitions, String name, boolean iam) {
        if (definitions.has(name)) {
            if (!isScheme(definitions.get(name), iam)) {
                throw invalid("Auth conflicts with an existing security scheme.");
            }
            return;
        }
        ObjectNode scheme = mapper.createObjectNode();
        scheme.put("type", "apiKey");
        scheme.put("name", iam ? "Authorization" : "x-api-key");
        scheme.put("in", "header");
        if (iam) {
            scheme.put("x-amazon-apigateway-authtype", "awsSigv4");
        }
        definitions.set(name, scheme);
    }

    private boolean isScheme(JsonNode scheme, boolean iam) {
        return !CloudFormationTemplateEngine.callsIntrinsic(scheme)
                && "apiKey".equals(JsonNodes.asText(scheme.path("type")))
                && "header".equals(JsonNodes.asText(scheme.path("in")))
                && (iam ? "Authorization" : "x-api-key").equalsIgnoreCase(JsonNodes.asText(scheme.path("name")))
                && !scheme.has("x-amazon-apigateway-authorizer")
                && (iam ? "awsSigv4".equalsIgnoreCase(JsonNodes.asText(scheme.path("x-amazon-apigateway-authtype")))
                        : !scheme.has("x-amazon-apigateway-authtype"));
    }

    private ObjectNode object(ObjectNode parent, String name) {
        if (!parent.has(name)) {
            parent.set(name, mapper.createObjectNode());
        }
        if (!(parent.get(name) instanceof ObjectNode result)) {
            throw invalid(name + " must be an object.");
        }
        // The template engine keeps only an intrinsic function's result, so a generated scheme
        // written beside one would be dropped and the operations would name a scheme the importer
        // ignores.
        if (CloudFormationTemplateEngine.callsIntrinsic(result)) {
            throw invalid(name + " must be written inline, not as an intrinsic function.");
        }
        return result;
    }

    private static AwsException invalid(String reason) {
        return new AwsException("ValidationError", "SAM AWS::Serverless::Api " + reason, 400);
    }
}
