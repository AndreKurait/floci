package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationResourceType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Writes the {@code Api} events of functions into the definition of the {@code AWS::Serverless::Api} each names in its
 * {@code RestApiId}: the one SAM generates for an API without a definition, or with {@code MergeDefinitions} the one in
 * the template. Any other definition has to bring the operation itself, and gets only what
 * {@code Auth.OverrideApiAuth} asks for.
 */
final class SamRestApiEvents {

    private static final String REFERENCE = "RestApiId must be a valid reference to an 'AWS::Serverless::Api' resource "
            + "in same template.";
    private static final String STREAM = "RESPONSE_STREAM";
    private static final Pattern REQUEST_PARAMETER =
            Pattern.compile("method\\.request\\.(querystring|path|header)\\..+");
    private static final Set<String> PARAMETER_SETTINGS = Set.of("Required", "Caching");

    private final ObjectMapper mapper;
    private final UnaryOperator<JsonNode> parameters;
    private final SamConditions conditions;
    private final SamEventTargets targets;

    SamRestApiEvents(ObjectMapper mapper, UnaryOperator<JsonNode> parameters, SamConditions conditions,
                     SamEventTargets targets) {
        this.mapper = mapper;
        this.parameters = parameters;
        this.conditions = conditions;
        this.targets = targets;
    }

    /**
     * @param condition the condition of the function or state machine, or {@code null}
     * @param method    in lower case, {@code any} for every method
     */
    record Route(SamEvent event, String condition, String apiId, String path, String method) {

        String operationName() {
            return "any".equals(method) ? SamTransformProcessor.ANY_METHOD : method;
        }
    }

    /**
     * The events of type {@code Api}, each with the API of the template that it names.
     *
     * @param implicitApi the API of the events that name none
     */
    static List<Route> collect(List<SamEvent> events, JsonNode resources, String implicitApi,
                               UnaryOperator<JsonNode> parameters) {
        List<Route> routes = new ArrayList<>();
        for (SamEvent event : events) {
            if (!"Api".equals(event.type())) {
                continue;
            }
            String apiId = sharesImplicitApi(event, resources) ? implicitApi : apiId(event);
            JsonNode api = apiId == null ? event.properties().path("") : resources.path(apiId);
            if (!implicitApi.equals(apiId) && (!api.isObject()
                    || "AWS::Serverless::HttpApi".equals(JsonNodes.asText(api.path("Type"), null)))) {
                throw event.invalid(REFERENCE);
            }
            String method = event.requiredText("Method", parameters.apply(event.properties().path("Method")));
            routes.add(new Route(event, SamConditions.of(resources.path(event.ownerId())), apiId,
                    event.requiredText("Path", parameters.apply(event.properties().path("Path"))),
                    SamTransformProcessor.ANY_METHOD.equalsIgnoreCase(method) ? "any"
                            : method.toLowerCase(Locale.ROOT)));
        }
        return routes;
    }

    /** Whether an event belongs to the API that all events without a {@code RestApiId} share. */
    private static boolean sharesImplicitApi(SamEvent event, JsonNode resources) {
        return !event.properties().hasNonNull("RestApiId")
                || SamImplicitApi.REST.equals(apiId(event)) && !resources.has(SamImplicitApi.REST);
    }

    private static String apiId(SamEvent event) {
        JsonNode reference = event.properties().path("RestApiId");
        return JsonNodes.asText(reference.isString() ? reference : reference.path("Ref"), null);
    }

    /**
     * Adds {@code routes} to the {@code Body} of {@code restApi}, which is generated when the API has no definition.
     *
     * @param stage the stage's name, which the resource policies of the events are written for
     */
    void apply(String apiId, JsonNode api, ObjectNode restApi, List<Route> routes, SamRestApiAuth auth,
               JsonNode stage) {
        boolean external = restApi.has("BodyS3Location");
        boolean generated = !external && !restApi.has("Body");
        JsonNode merge = parameters.apply(api.path("MergeDefinitions"));
        boolean merged = SamTransformProcessor.isTruthy(merge);
        if (merged && (external || !merge.isBoolean())) {
            throw SamTransformProcessor.invalidResource(apiId, external
                    ? "Cannot set 'MergeDefinitions' to True when using `DefinitionUri`."
                    : "Type of property 'MergeDefinitions' is invalid.");
        }
        if (generated && (!routes.isEmpty() || SamRestApiDocument.isNeededBy(api))) {
            restApi.set("Body", skeleton());
        }
        for (Route route : routes) {
            JsonNode eventAuth = parameters.apply(route.event().properties().path("Auth"));
            if (SamTransformProcessor.isTruthy(eventAuth) && !eventAuth.isObject()) {
                throw route.event().invalid("Property 'Auth' should be a map.");
            }
            if (generated || merged) {
                addOperation(apiId, api, document(apiId, restApi), route, eventAuth, generated, auth, stage);
            } else if (!external && SamTransformProcessor.isTruthy(eventAuth.path("OverrideApiAuth"))) {
                overrideAuth(apiId, api, document(apiId, restApi), route, eventAuth, auth, stage);
            }
        }
    }

    private ObjectNode skeleton() {
        ObjectNode document = mapper.createObjectNode().put("swagger", "2.0");
        document.putObject("info").put("version", "1.0").putObject("title").put("Ref", "AWS::StackName");
        document.putObject("paths");
        return document;
    }

    /** The template engine keeps only the result of an intrinsic function, so nothing can be written beside one. */
    private static ObjectNode document(String apiId, ObjectNode restApi) {
        if (restApi.path("Body") instanceof ObjectNode document
                && !CloudFormationTemplateEngine.callsIntrinsic(document) && document.path("paths").isObject()
                && !CloudFormationTemplateEngine.callsIntrinsic(document.path("paths"))) {
            return document;
        }
        throw SamTransformProcessor.invalidResource(apiId, "Structure of the SAM Template is invalid. The events of "
                + "functions need a 'DefinitionBody' with a map of 'paths' written in the template.");
    }

    private void addOperation(String apiId, JsonNode api, ObjectNode document, Route route, JsonNode eventAuth,
                              boolean generated, SamRestApiAuth auth, JsonNode stage) {
        ObjectNode paths = (ObjectNode) document.path("paths");
        JsonNode declared = paths.path(route.path());
        if (!declared.isMissingNode() && (!declared.isObject()
                || CloudFormationTemplateEngine.callsIntrinsic(declared))) {
            throw SamTransformProcessor.invalidResource(apiId, "Property 'DefinitionBody.paths." + route.path()
                    + "' should be a map.");
        }
        ObjectNode pathItem = declared.isObject() ? (ObjectNode) declared : paths.putObject(route.path());
        JsonNode existing = pathItem.path(route.operationName());
        if (!existing.isMissingNode() && (generated || !existing.isObject()
                || CloudFormationTemplateEngine.callsIntrinsic(existing))) {
            throw route.event().invalid("API method \"" + route.method() + "\" defined multiple times for path \""
                    + route.path() + "\".");
        }
        ObjectNode operation = existing.isObject() ? (ObjectNode) existing.deepCopy() : mapper.createObjectNode();
        if (route.event().owner() == SamEvent.Owner.STATE_MACHINE) {
            SamStateMachine.integrate(route.event(), targets.id(route.event().ownerId()), operation, parameters);
        } else {
            ObjectNode integration = integration(route, eventAuth, api.path("Auth"), auth);
            operation.set("x-amazon-apigateway-integration", integration);
            operation.putObject("responses");
            new SamRestApiDocument(mapper, apiId, document, parameters)
                    .addRequestModel(route.event(), api.path("Models"), operation);
            addParameters(route.event(), operation, integration, SamRestApiDocument.isSwagger(document));
        }
        if (SamTransformProcessor.isTruthy(eventAuth)) {
            auth.guard(route.event(), eventAuth, document, operation);
        }
        pathItem.set(route.operationName(), route.condition() == null ? operation
                : conditions.onlyIf(route.condition(), operation, existing));
        if (SamTransformProcessor.isTruthy(eventAuth.path("ResourcePolicy"))) {
            auth.applyResourcePolicy(eventAuth.path("ResourcePolicy"), document, List.of(route.path()), stage);
        }
    }

    private void overrideAuth(String apiId, JsonNode api, ObjectNode document, Route route, JsonNode eventAuth,
                              SamRestApiAuth auth, JsonNode stage) {
        if (!SamTransformProcessor.isTruthy(eventAuth.path("Authorizer"))
                && !SamTransformProcessor.isTruthy(eventAuth.path("ApiKeyRequired"))
                && !SamTransformProcessor.isTruthy(eventAuth.path("ResourcePolicy"))) {
            throw route.event().invalid("Must define one of: Authorizer, ApiKeyRequired or ResourcePolicy when using "
                    + "the OverrideApiAuth property.");
        }
        List<ObjectNode> operations = auth.operations(document.path("paths").path(route.path()),
                route.operationName());
        if (operations.isEmpty()) {
            throw SamTransformProcessor.invalidResource(apiId, "'DefinitionBody' has no operation "
                    + route.method() + " " + route.path() + " to override the Auth of.");
        }
        boolean opens = "NONE".equals(JsonNodes.asText(eventAuth.path("Authorizer"), null))
                || eventAuth.hasNonNull("AuthorizationScopes")
                || eventAuth.hasNonNull("ApiKeyRequired")
                && !SamTransformProcessor.isTruthy(eventAuth.path("ApiKeyRequired"));
        if (opens && route.condition() != null
                && auth.isConditional(document.path("paths").path(route.path()), route.operationName())) {
            throw route.event().invalid("A function with a Condition cannot leave out a default or change the scopes "
                    + "of an operation that is written as Fn::If.");
        }
        for (ObjectNode operation : operations) {
            ObjectNode original = operation.deepCopy();
            auth.guard(route.event(), eventAuth, document, operation);
            if (opens && route.condition() != null) {
                // Without the function, nothing asked for less than the operation has.
                JsonNode choice = conditions.onlyIf(route.condition(), operation.deepCopy(), original);
                operation.removeAll();
                operation.set("Fn::If", choice.path("Fn::If"));
            }
        }
        if (SamTransformProcessor.isTruthy(eventAuth.path("ResourcePolicy"))) {
            auth.applyResourcePolicy(eventAuth.path("ResourcePolicy"), document, List.of(route.path()), stage);
        }
    }

    private ObjectNode integration(Route route, JsonNode eventAuth, JsonNode apiAuth, SamRestApiAuth auth) {
        JsonNode event = route.event().properties();
        String transferMode = JsonNodes.asText(parameters.apply(event.path("ResponseTransferMode")), "");
        ObjectNode integration = mapper.createObjectNode().put("type", "aws_proxy").put("httpMethod", "POST");
        integration.set("uri", functionUri(route.event().ownerId(), STREAM.equals(transferMode)));
        if (STREAM.equals(transferMode)) {
            integration.put("responseTransferMode", "STREAM");
        }
        JsonNode credentials = credentials(eventAuth, apiAuth, auth.defaultAuthorizer());
        if (!credentials.isMissingNode()) {
            integration.set("credentials", credentials);
        }
        if (SamTransformProcessor.isTruthy(event.path("TimeoutInMillis"))) {
            integration.set("timeoutInMillis", event.path("TimeoutInMillis").deepCopy());
        }
        return integration;
    }

    private JsonNode functionUri(String functionId, boolean stream) {
        ObjectNode uri = mapper.createObjectNode();
        ArrayNode substitution = uri.putArray("Fn::Sub");
        substitution.add(new AwsArnUtils.Arn("${AWS::Partition}", "apigateway", "${AWS::Region}", "lambda",
                ApiGatewayIntegrationResourceType.PATH.resource(stream
                        ? "2021-11-15/functions/${FnArn}/response-streaming-invocations"
                        : "2015-03-31/functions/${FnArn}/invocations")).toString());
        substitution.addObject().set("FnArn", targets.arn(functionId));
        return uri;
    }

    /**
     * With {@code AWS_IAM}, the function is called with the credentials of the caller, or of the {@code InvokeRole} of
     * the event or the API. {@code NONE} leaves it to the function's own policy.
     */
    private JsonNode credentials(JsonNode eventAuth, JsonNode apiAuth, String defaultAuthorizer) {
        boolean iam = "AWS_IAM".equals(JsonNodes.asText(eventAuth.path("Authorizer"), null))
                || !SamTransformProcessor.isTruthy(eventAuth)
                && "AWS_IAM".equals(defaultAuthorizer);
        if (!iam) {
            return mapper.missingNode();
        }
        JsonNode role = eventAuth.has("InvokeRole") ? eventAuth.path("InvokeRole") : apiAuth.path("InvokeRole");
        if (role.isMissingNode() || "CALLER_CREDENTIALS".equals(JsonNodes.asText(role, null))) {
            ObjectNode caller = mapper.createObjectNode();
            return caller.put("Fn::Sub", AwsArnUtils.Arn.global("${AWS::Partition}", "iam", "*",
                    IamResourceType.USER.resource("*")).toString());
        }
        return !SamTransformProcessor.isTruthy(role) || "NONE".equals(JsonNodes.asText(role, null))
                ? mapper.missingNode() : role.deepCopy();
    }

    private void addParameters(SamEvent event, ObjectNode operation, ObjectNode integration,
                               boolean swagger) {
        JsonNode declared = event.properties().path("RequestParameters");
        if (!SamTransformProcessor.isTruthy(declared)) {
            return;
        }
        if (!declared.isArray()) {
            throw event.invalid("Property 'RequestParameters' should be a list.");
        }
        ArrayNode operationParameters = operation.path("parameters").isArray()
                ? (ArrayNode) operation.path("parameters") : operation.putArray("parameters");
        for (JsonNode parameter : declared) {
            Map.Entry<String, JsonNode> entry = parameter.isObject() && !parameter.isEmpty()
                    ? parameter.properties().iterator().next()
                    : Map.entry(JsonNodes.asText(parameter, ""), mapper.createObjectNode());
            JsonNode settings = entry.getValue();
            if (!REQUEST_PARAMETER.matcher(entry.getKey()).matches()) {
                throw event.invalid("Invalid value for 'RequestParameters' property. Keys must be in the format "
                        + "'method.request.[querystring|path|header].{value}', e.g "
                        + "'method.request.header.Authorization'.");
            }
            if (!settings.isObject() || !PARAMETER_SETTINGS.containsAll(settings.propertyNames())) {
                throw event.invalid("Invalid value for 'RequestParameters' property. Values must be an object, e.g "
                        + "{ Required: true, Caching: false }");
            }
            String[] name = entry.getKey().split("\\.", 4);
            ObjectNode written = operationParameters.addObject()
                    .put("in", "querystring".equals(name[2]) ? "query" : name[2]).put("name", name[3]);
            (swagger ? written : written.putObject("schema")).put("type", "string");
            written.put("required", false);
            if (settings.has("Required")) {
                written.set("required", settings.path("Required").deepCopy());
            }
            if (SamTransformProcessor.isTruthy(settings.path("Caching"))) {
                (integration.path("cacheKeyParameters").isArray() ? (ArrayNode) integration.path("cacheKeyParameters")
                        : integration.putArray("cacheKeyParameters")).add(entry.getKey());
            }
        }
    }
}
