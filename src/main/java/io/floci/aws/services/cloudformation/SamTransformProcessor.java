package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.apigateway.ApiGatewayIntegrationResourceType;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2OpenApiImporter;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayRestApiCfnProvisioner;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Expands {@code AWS::Serverless-2016-10-31} SAM resource types into standard CloudFormation
 * resources. Inline policy documents in a function's {@code Policies} are silently ignored: only
 * ARN references are attached as managed policies on the generated execution role. The role does
 * carry the inline policies SAM generates for {@code EventInvokeConfig} destinations.
 */
class SamTransformProcessor {

    private static final Logger LOG = Logger.getLogger(SamTransformProcessor.class);
    private static final String SAM_TRANSFORM = "AWS::Serverless-2016-10-31";

    /**
     * Matches a valid {@code s3://bucket/key} URI, optionally suffixed with a
     * {@code ?versionId=<id>} query parameter, the way real SAM packages a {@code DefinitionUri}.
     * The key is non-greedy so only a trailing {@code ?versionId=} is split off; S3 permits a
     * literal {@code ?} in a key (for example {@code s3://bucket/key?foo=1}), and such a key must
     * still match here rather than being rejected as an invalid URI.
     */
    private static final Pattern S3_DEFINITION_URI = Pattern.compile(
            "^s3://(?<bucket>[^/?]+)/(?<key>.+?)(?:\\?versionId=(?<version>.+))?$");

    /** A {@code ${Name}} reference in an {@code Fn::Sub} string, as SAM matches one. */
    private static final Pattern SUB_REFERENCE = Pattern.compile("\\$\\{([A-Za-z0-9.]+|AWS::[A-Z][A-Za-z]*)}");

    /** A parameter of a REST API's path, and of an HTTP API's, that SAM writes {@code *} for in a permission. */
    private static final Pattern REST_API_PARAMETER = Pattern.compile("\\{[a-zA-Z0-9._-]+\\+?}");
    private static final Pattern HTTP_API_PARAMETER = Pattern.compile("\\{([a-zA-Z0-9._-]+|proxy\\+)}");

    /** The key of an HTTP API's catch-all route, and the name of the stage SAM gives it by default. */
    private static final String DEFAULT_ROUTE = "$default";
    static final String ANY_METHOD = "x-amazon-apigateway-any-method";
    private static final List<String> CORS_PROPERTIES = List.of("AllowOrigins", "AllowMethods", "AllowHeaders",
            "ExposeHeaders", "MaxAge", "AllowCredentials");

    /** What SAM accepts as a logical id. */
    private static final Pattern ALPHANUMERIC = Pattern.compile("[A-Za-z0-9]+");
    /** What SAM takes for the name of an alias: letters, digits, hyphens and underscores, but no number. */
    private static final Pattern ALIAS_NAME = Pattern.compile("(?!^[0-9]+$)([a-zA-Z0-9\\-_]+)");

    private final ObjectMapper objectMapper;

    SamTransformProcessor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    boolean hasSamTransform(JsonNode template) {
        JsonNode transform = template.path("Transform");
        if (transform.isString()) {
            return SAM_TRANSFORM.equals(JsonNodes.asText(transform));
        }
        if (transform.isArray()) {
            for (JsonNode t : transform) {
                if (SAM_TRANSFORM.equals(JsonNodes.asText(t))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Expands the template with no parameter values: a parameter reference SAM resolves falls back
     * to the parameter's {@code Default}. Every stack operation passes its values to
     * {@link #expandSamTemplate(JsonNode, Map, Set, String)} instead.
     */
    JsonNode expandSamTemplate(JsonNode template) {
        return expandSamTemplate(template, Map.of());
    }

    /**
     * Expands the template with the stack's parameter values, which SAM's translator resolves
     * parameter references against (falling back to each parameter's {@code Default}).
     */
    JsonNode expandSamTemplate(JsonNode template, Map<String, String> parameterValues) {
        return expandSamTemplate(template, parameterValues, null);
    }

    /**
     * As above, in the stack's {@code partition}, which decides the name of an AWS managed policy SAM attaches (its
     * X-Ray policy). Without a partition, a template needing one is refused.
     */
    JsonNode expandSamTemplate(JsonNode template, Map<String, String> parameterValues, String partition) {
        return expandSamTemplate(template, parameterValues, Set.of(), partition);
    }

    /** As above, for a stack that has the aliases with the logical ids {@code deployedAliasIds}. */
    JsonNode expandSamTemplate(JsonNode template, Map<String, String> parameterValues, Set<String> deployedAliasIds,
                               String partition) {
        if (!hasSamTransform(template)) {
            return template;
        }

        ObjectNode expanded = (ObjectNode) template.deepCopy();
        expanded.remove("Transform");

        // Globals is a SAM-only top-level section: capture it for merging into resources, then strip
        // it from the emitted CloudFormation template up front so it is removed on every return path
        // (including the early return below when Resources is absent or not an object).
        JsonNode globals = expanded.path("Globals");
        if (expanded.has("Globals")) {
            SamGlobals.check(globals);
            expanded.remove("Globals");
        }

        JsonNode resources = expanded.path("Resources");
        if (!resources.isObject()) {
            return expanded;
        }

        ObjectNode expandedResources = (ObjectNode) resources;
        SamConnectors connectors = new SamConnectors(objectMapper, expandedResources);
        List<String> samLogicalIds = new ArrayList<>();
        resources.propertyNames().iterator().forEachRemaining(logicalId -> {
            String type = JsonNodes.asText(resources.path(logicalId).path("Type"), "");
            if (type.startsWith("AWS::Serverless::")) {
                samLogicalIds.add(logicalId);
            }
        });

        expandServerlessLayers(expanded, expandedResources, globals, parameterValues);
        samLogicalIds.removeIf(id -> !expandedResources.has(id));

        // Read before the functions and state machines are expanded.
        List<SamEvent> events = samLogicalIds.stream()
                .flatMap(id -> SamEvent.of(id, resources.get(id)).stream()).toList();

        // Collect HttpApi routes (Function Events of Type HttpApi) before either side is expanded,
        // so expansion order between the Function and the HttpApi resource doesn't matter.
        UnaryOperator<JsonNode> parameters = node -> resolveParameterRefs(node, expanded, parameterValues);
        List<HttpApiRoute> httpApiRoutes = collectHttpApiRoutes(events, resources, parameters);
        SamConditions conditions = new SamConditions(objectMapper, expanded);
        // Never the ID of a resource of the template, which would be lost.
        String implicitRestApi = uniqueId(SamImplicitApi.REST, expandedResources);
        List<SamRestApiEvents.Route> restApiRoutes = SamRestApiEvents.collect(events, resources, implicitRestApi,
                parameters);
        SamEventTargets targets = new SamEventTargets(objectMapper);
        SamRestApiEvents restApiEvents = new SamRestApiEvents(objectMapper, parameters, conditions, targets);
        Map<String, Set<JsonNode>> sharing = new LinkedHashMap<>();
        httpApiRoutes.stream().filter(route -> SamImplicitApi.HTTP.equals(route.apiLogicalId()))
                .forEach(route -> sharing.computeIfAbsent(SamImplicitApi.HTTP, id -> new LinkedHashSet<>())
                        .add(resources.get(route.functionLogicalId())));
        restApiRoutes.stream().filter(route -> implicitRestApi.equals(route.apiId()))
                .forEach(route -> sharing.computeIfAbsent(implicitRestApi, id -> new LinkedHashSet<>())
                        .add(resources.get(route.event().ownerId())));
        sharing.keySet().removeIf(resources::has);
        sharing.forEach((id, owners) -> {
            expandedResources.set(id, SamImplicitApi.resource(objectMapper,
                    SamImplicitApi.HTTP.equals(id) ? id : SamImplicitApi.REST, owners, globals, conditions));
            samLogicalIds.add(id);
        });
        Map<String, String> generatedReferences = new LinkedHashMap<>();
        DeployedAliases deployedAliases = new DeployedAliases(deployedAliasIds, new LinkedHashMap<>());
        SamDeploymentPreferences deployments = new SamDeploymentPreferences(objectMapper, expanded);
        Map<String, List<String>> apiStageDependencies = new LinkedHashMap<>();
        SamApiDomains domains = new SamApiDomains(objectMapper, expandedResources, parameters,
                value -> samHashSuffix(value, "an API's domain"));

        SamRestApiUsagePlans usagePlans = new SamRestApiUsagePlans(objectMapper, expandedResources, parameters,
                conditions, generatedReferences);

        // Functions and state machines first, as the routes of an API lead to their aliases.
        samLogicalIds.sort(Comparator.comparing(id -> SamEvent.Owner.of(resources.path(id)) == null));
        for (String logicalId : samLogicalIds) {
            JsonNode resDef = resources.get(logicalId);
            String type = JsonNodes.asText(resDef.path("Type"));
            JsonNode properties = resDef.path("Properties");

            // SAM CLI writes SamResourceId (in Metadata) for every AWS::Serverless::* resource it
            // transforms, not only state machines, and CloudFormation carries a resource's
            // Metadata/DependsOn/Condition/DeletionPolicy/UpdateReplacePolicy through a transform
            // unchanged. Each arm's generated resource lands back at the same logicalId key, so
            // copyResourceLevelAttributes runs once per arm, right after that arm builds its node.
            switch (type) {
                case "AWS::Serverless::Function" -> {
                    JsonNode functionProperties = mergeGlobals(globals, "Function", properties);
                    Set<String> others = new HashSet<>(expandedResources.propertyNames());
                    ExpandedFunction function = expandServerlessFunction(logicalId, functionProperties,
                            resDef, expanded, expandedResources, conditions, parameterValues, deployedAliases,
                            partition);
                    String aliasId = function.aliasId();
                    deployments.add(logicalId, aliasId, resDef, functionProperties,
                            value -> resolveParameterRefs(value, expanded, parameterValues));
                    if (aliasId != null) {
                        targets.addAlias(logicalId, aliasId);
                        generatedReferences.put(logicalId + ".Alias", aliasId);
                        generatedReferences.put(logicalId + ".Version", JsonNodes.asText(expandedResources.path(aliasId)
                                .path("Properties").path("FunctionVersion").path("Fn::GetAtt").path(0)));
                    }
                    copyResourceLevelAttributes(resDef, (ObjectNode) expandedResources.path(logicalId));
                    new SamFunctionUrl(objectMapper, expandedResources, targets, logicalId, resDef)
                            .add(functionProperties.path("FunctionUrlConfig"));
                    SamFunctionEvents added = new SamFunctionEvents(objectMapper, expandedResources, targets,
                            conditions, parameters, logicalId, resDef, function.role());
                    events.stream().filter(event -> logicalId.equals(event.ownerId())).forEach(added::add);
                    if (JsonNodes.asBoolean(parameters.apply(functionProperties.path("PropagateTags")), false)) {
                        propagateTags(functionProperties.path("Tags"), others, expandedResources);
                    }
                }
                case "AWS::Serverless::WebFunction" ->
                        expandWebFunction(logicalId, resDef, mergeGlobals(globals, "WebFunction", properties),
                                expandedResources, template, parameterValues, partition);
                case "AWS::Serverless::SimpleTable" -> {
                    expandedResources.set(logicalId, SamSimpleTable.table(objectMapper, parameters, logicalId,
                            mergeGlobals(globals, "SimpleTable", properties)));
                    copyResourceLevelAttributes(resDef, (ObjectNode) expandedResources.path(logicalId));
                }
                case "AWS::Serverless::Api" -> {
                    JsonNode apiProperties = mergeGlobals(globals, "Api", properties);
                    String stageId = expandServerlessApi(logicalId, resDef,
                            logicalId + (logicalId.equals(implicitRestApi) ? "ProdStage" : "Stage"),
                            restApiEvents, restApiRoutes, apiProperties, expandedResources, parameters,
                            apiStageDependencies);
                    usagePlans.add(logicalId, stageId, resDef, apiProperties.path("Auth").path("UsagePlan"));
                    domains.expandRestApi(logicalId, stageId, resDef, apiProperties.path("Domain"))
                            .ifPresent(domainId -> generatedReferences.put(logicalId + ".DomainName", domainId));
                    generatedReferences.put(logicalId + ".Stage", stageId);
                    // The deployment expandServerlessApi generated, as its stage names it.
                    generatedReferences.put(logicalId + ".Deployment", JsonNodes.asText(
                            expandedResources.path(stageId).path("Properties").path("DeploymentId").path("Ref")));
                    copyResourceLevelAttributes(resDef, (ObjectNode) expandedResources.path(logicalId));
                }
                case "AWS::Serverless::HttpApi" -> {
                    JsonNode httpApiProperties = mergeGlobals(globals, "HttpApi", properties);
                    String stageId = expandServerlessHttpApi(logicalId, resDef, httpApiProperties, httpApiRoutes,
                            targets, expandedResources, parameters, apiStageDependencies, conditions);
                    generatedReferences.put(logicalId + ".Stage", stageId);
                    domains.expandHttpApi(logicalId, stageId, resDef, httpApiProperties.path("Domain"))
                            .ifPresent(domainId -> generatedReferences.put(logicalId + ".DomainName", domainId));
                    copyResourceLevelAttributes(resDef, (ObjectNode) expandedResources.path(logicalId));
                }
                case "AWS::Serverless::WebSocketApi" -> {
                    JsonNode apiProperties = mergeGlobals(globals, "WebSocketApi", properties);
                    String stageId = new SamWebSocketApi(objectMapper, expandedResources, parameters, logicalId,
                            resDef, apiProperties).expand();
                    generatedReferences.put(logicalId + ".Stage", stageId);
                    domains.expandWebSocketApi(logicalId, stageId, resDef, apiProperties.path("Domain"))
                            .ifPresent(domainId -> generatedReferences.put(logicalId + ".DomainName", domainId));
                    copyResourceLevelAttributes(resDef, (ObjectNode) expandedResources.path(logicalId));
                }
                case "AWS::Serverless::StateMachine" -> {
                    Set<String> others = new HashSet<>(expandedResources.propertyNames());
                    SamStateMachine machine = new SamStateMachine(objectMapper, expandedResources, parameters,
                            logicalId, resDef);
                    // copyResourceLevelAttributes runs inside expandServerlessStateMachine
                    // itself (its one caller already owning the source resDef).
                    expandServerlessStateMachine(logicalId, resDef, expandedResources, machine);
                    machine.publish(targets);
                    events.stream().filter(event -> logicalId.equals(event.ownerId()))
                            .forEach(event -> machine.add(event, targets));
                    // The only key SAM accepts in Globals.StateMachine. Merging the others in would
                    // honour a Globals.StateMachine.Role that AWS itself rejects.
                    JsonNode propagate = properties.hasNonNull("PropagateTags") ? properties.path("PropagateTags")
                            : globals.path("StateMachine").path("PropagateTags");
                    if (JsonNodes.asBoolean(parameters.apply(propagate), false)) {
                        propagateTags(properties.path("Tags"), others, expandedResources);
                    }
                }
                case "AWS::Serverless::GraphQLApi" -> {
                    new SamGraphQlApi(objectMapper, expandedResources, connectors, parameters, logicalId, resDef)
                            .expand();
                    copyResourceLevelAttributes(resDef, (ObjectNode) expandedResources.path(logicalId));
                }
                case "AWS::Serverless::Application" -> SamApplication.stack(objectMapper, logicalId, properties)
                        .ifPresentOrElse(stack -> {
                            expandedResources.set(logicalId, stack);
                            copyResourceLevelAttributes(resDef, stack);
                        }, () -> warnUnsupported(type, logicalId));
                default -> warnUnsupported(type, logicalId);
            }
        }

        for (SamRestApiEvents.Route route : restApiRoutes) {
            // The API starts a state machine with a role.
            if (route.event().owner() == SamEvent.Owner.STATE_MACHINE) {
                continue;
            }
            setCondition(conditions.both(route.condition(), SamConditions.of(expandedResources.path(route.apiId()))),
                    addInvokePermission(route.event().ownerId() + "ApiPermission" + sanitize(route.apiId()),
                            targets.ref(route.event().ownerId()),
                            SamPolicies.apiEventPermission("Api", ref(route.apiId()), permittedMethod(route.method()),
                                    permittedPath(route.path(), REST_API_PARAMETER)), expandedResources));
        }

        usagePlans.finish();
        deployments.finish();
        connectors.expand();
        apiStageDependencies.keySet().removeIf(template.path("Resources")::has);
        apiStageDependencies.forEach((samStageId, stageIds) -> {
            if (stageIds.size() == 1) {
                generatedReferences.putIfAbsent(samStageId, stageIds.getFirst());
            }
        });
        if (!apiStageDependencies.isEmpty()) {
            rewriteResourceDependencies(expandedResources, id -> resolveApiStageDependency(id, apiStageDependencies));
        }
        rewriteReferences(expanded, generatedReferences);
        if (!deployedAliases.kept().isEmpty()) {
            rewriteReferences(expanded, deployedAliases.kept());
            rewriteResourceDependencies(expandedResources, deployedAliases.kept()::get);
        }
        return expanded;
    }

    /**
     * The aliases a stack has when it is updated, by logical id. Floci wrote the alias's name with a capital letter in it
     * before it did as SAM. Such an alias keeps its id, because an update would create the same alias once more under the
     * other one. {@code kept} leads from SAM's id to that one, for what the template says of the alias.
     */
    private record DeployedAliases(Set<String> ids, Map<String, String> kept) {
        String idOf(String logicalId, String earlier) {
            if (!ids.contains(earlier) || ids.contains(logicalId)) {
                return logicalId;
            }
            kept.put(logicalId, earlier);
            return earlier;
        }
    }

    /**
     * Warn: the type stays in the template and the provisioner stubs it, so at debug this is the first of two
     * silences on one path and the stack still reports green.
     */
    private static void warnUnsupported(String type, String logicalId) {
        LOG.warnv("Unsupported SAM resource type {0} ({1}): left in the template for the CloudFormation provisioner.",
                type, logicalId);
    }

    private void expandServerlessLayers(ObjectNode template, ObjectNode resources, JsonNode globals,
                                        Map<String, String> parameterValues) {
        Map<String, String> layerIds = new LinkedHashMap<>();
        List<String> ids = new ArrayList<>();
        resources.propertyNames().iterator().forEachRemaining(ids::add);
        for (String id : ids) {
            JsonNode source = resources.path(id);
            if (!"AWS::Serverless::LayerVersion".equals(JsonNodes.asText(source.path("Type")))) {
                continue;
            }
            JsonNode properties = source.path("Properties");
            JsonNode resolvedProperties = resolveParameterRefs(properties, template, parameterValues);
            // The resolved copy is what SAM hashes, so a versioned package still changes the logical id.
            ObjectNode content = s3Location(id, "ContentUri", properties.path("ContentUri"),
                    resolvedProperties.path("ContentUri"));
            String retention = JsonNodes.asText(resolvedProperties.path("RetentionPolicy"), null);
            if (retention != null && !List.of("Retain", "Delete").contains(retention)) {
                throw invalidResource(id, "'RetentionPolicy' must be 'Retain' or 'Delete'.");
            }
            ObjectNode layer = objectMapper.createObjectNode();
            layer.put("Type", "AWS::Lambda::LayerVersion");
            copyResourceLevelAttributes(source, layer);
            if (retention != null || !layer.has("DeletionPolicy")) {
                layer.put("DeletionPolicy", retention == null ? "Retain" : retention);
            }
            ObjectNode target = layer.putObject("Properties");
            target.set("Content", content);
            target.set("LayerName", properties.hasNonNull("LayerName")
                    ? properties.get("LayerName").deepCopy() : StringNode.valueOf(id));
            for (String key : List.of("Description", "LicenseInfo", "CompatibleRuntimes", "CompatibleArchitectures")) {
                copyIfPresent(properties, key, target);
            }
            ObjectNode hashResource = (ObjectNode) source.deepCopy();
            hashResource.set("Properties", resolvedProperties);
            hashResource.remove(List.of("Metadata", "DeletionPolicy", "UpdateReplacePolicy"));
            ObjectNode hashInput = objectMapper.createObjectNode();
            hashInput.set(id, hashResource);
            String generatedId = id + samHashSuffix(hashInput, id);
            if (resources.has(generatedId)) {
                throw invalidResource(id, "Generated layer logical id conflicts with resource '" + generatedId + "'.");
            }
            resources.remove(id);
            resources.set(generatedId, layer);
            layerIds.put(id, generatedId);
        }
        if (!layerIds.isEmpty()) {
            rewriteReferences(template, layerIds);
            rewriteReferences(globals, layerIds);
            rewriteResourceDependencies(resources, layerIds::get);
        }
    }

    /**
     * The S3 members of a {@code Code} or {@code Content} for the location that {@code property} of resource {@code id}
     * gives: an S3 URI, which may end in {@code ?versionId=<id>}, or {@code Bucket}, {@code Key} and an optional
     * {@code Version}. {@code resolvedUri} is {@code uri} with its parameter references resolved.
     */
    private ObjectNode s3Location(String id, String property, JsonNode uri, JsonNode resolvedUri) {
        ObjectNode location = objectMapper.createObjectNode();
        // Deploy with the original expressions so CloudFormation resolves parameters once, at deploy: a
        // resolved value that itself holds a ${...} would resolve twice.
        if (uri.isObject() && uri.hasNonNull("Bucket") && uri.hasNonNull("Key")) {
            copyRenamed(uri, "Bucket", location, "S3Bucket");
            copyRenamed(uri, "Key", location, "S3Key");
            copyRenamed(uri, "Version", location, "S3ObjectVersion");
            return location;
        }
        // A plain location is split as written, and a reference to a parameter that holds the whole
        // location as its value.
        JsonNode plain = uri.isString() ? uri : resolvedUri;
        if (!plain.isString()) {
            throw invalidResource(id, "'" + property + "' requires Bucket and Key properties to be specified.");
        }
        Matcher match = S3_DEFINITION_URI.matcher(JsonNodes.asText(plain));
        if (!match.matches()) {
            throw invalidResource(id, "'" + property + "' must specify a packaged S3 location.");
        }
        location.put("S3Bucket", match.group("bucket"));
        location.put("S3Key", match.group("key"));
        if (match.group("version") != null) {
            location.put("S3ObjectVersion", match.group("version"));
        }
        return location;
    }

    /**
     * Replaces the names in {@code ids} where an intrinsic function refers to them. A name is the logical ID of a
     * resource, or what SAM calls one that it generates for it, such as {@code Api.Stage}.
     */
    private void rewriteReferences(JsonNode node, Map<String, String> ids) {
        if (node instanceof ObjectNode object) {
            if (object.path("Ref").isString() && ids.containsKey(JsonNodes.asText(object.path("Ref")))) {
                object.put("Ref", ids.get(JsonNodes.asText(object.path("Ref"))));
            }
            JsonNode getAtt = object.path("Fn::GetAtt");
            if (getAtt instanceof ArrayNode array) {
                rewriteGetAtt(array, ids);
            } else if (getAtt.isString()) {
                object.put("Fn::GetAtt", rewriteAttribute(JsonNodes.asText(getAtt), ids));
            }
            JsonNode sub = object.path("Fn::Sub");
            if (sub.isString()) {
                object.put("Fn::Sub", rewriteSub(JsonNodes.asText(sub), ids, objectMapper.createObjectNode()));
            } else if (sub instanceof ArrayNode array && array.size() == 2 && array.get(0).isString()) {
                array.set(0, StringNode.valueOf(rewriteSub(JsonNodes.asText(array.get(0)), ids, array.get(1))));
                // Only the map's values are intrinsic contexts; its keys are local variable names
                // that may themselves be spelled Ref, so walk the values, never the map container.
                if (array.get(1) instanceof ObjectNode variables) {
                    variables.values().iterator().forEachRemaining(value -> rewriteReferences(value, ids));
                }
            }
            // The Fn::Sub node is fully handled above, so skip it here; recursing into its variables
            // map would treat a variable literally named Ref as a Ref-intrinsic and rewrite it.
            List<String> keys = new ArrayList<>();
            object.propertyNames().iterator().forEachRemaining(keys::add);
            for (String key : keys) {
                if (!"Fn::Sub".equals(key)) {
                    rewriteReferences(object.get(key), ids);
                }
            }
        } else if (node.isArray()) {
            node.forEach(child -> rewriteReferences(child, ids));
        }
    }

    private static String resolveApiStageDependency(String id, Map<String, List<String>> stageIds) {
        List<String> targets = stageIds.get(id);
        if (targets == null) {
            return null;
        }
        if (targets.size() > 1) {
            throw new AwsException("ValidationError", "Ambiguous SAM API stage dependency '" + id + "'.", 400);
        }
        return targets.getFirst();
    }

    private static void rewriteResourceDependencies(ObjectNode resources, Function<String, String> resolve) {
        for (JsonNode resource : resources) {
            if (resource instanceof ObjectNode object) {
                rewriteDependencies(object, resolve);
            }
        }
    }

    private static void rewriteDependencies(ObjectNode resource, Function<String, String> resolve) {
        JsonNode dependsOn = resource.path("DependsOn");
        if (dependsOn.isString()) {
            String replacement = resolve.apply(dependsOn.asString());
            if (replacement != null) {
                resource.put("DependsOn", replacement);
            }
        } else if (dependsOn instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                String replacement = resolve.apply(JsonNodes.asText(array.get(i)));
                if (replacement != null) {
                    array.set(i, StringNode.valueOf(replacement));
                }
            }
        }
    }

    /** The name may be split at any dot: {@code [Api, Stage.Name]} is the same as {@code [Api.Stage, Name]}. */
    private static void rewriteGetAtt(ArrayNode getAtt, Map<String, String> ids) {
        List<String> parts = getAtt.valueStream().filter(JsonNode::isString).map(JsonNodes::asText).toList();
        String name = String.join(".", parts);
        if (parts.size() < getAtt.size()) {
            // Only the name of the attribute can be an intrinsic function.
            String id = ids.get(JsonNodes.asText(getAtt.path(0), ""));
            if (id != null) {
                getAtt.set(0, StringNode.valueOf(id));
            }
            return;
        }
        String renamed = rewriteAttribute(name, ids);
        if (!renamed.equals(name)) {
            int dot = renamed.indexOf('.');
            getAtt.removeAll();
            getAtt.add(renamed.substring(0, dot)).add(renamed.substring(dot + 1));
        }
    }

    /** A name that leaves no attribute, such as {@code Api.Stage} alone, stays as it is. */
    private static String rewriteAttribute(String name, Map<String, String> ids) {
        String renamed = rewriteName(name, ids);
        return renamed.indexOf('.') < 0 ? name : renamed;
    }

    /** Replaces the longest of the names in {@code ids} that {@code name} is or, before a dot, starts with. */
    private static String rewriteName(String name, Map<String, String> ids) {
        for (int end = name.length(); end > 0; end = name.lastIndexOf('.', end - 1)) {
            String id = ids.get(name.substring(0, end));
            if (id != null) {
                return id + name.substring(end);
            }
        }
        return name;
    }

    private static String rewriteSub(String text, Map<String, String> ids, JsonNode variables) {
        Matcher matcher = SUB_REFERENCE.matcher(text);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            String replacement = variables.has(name) ? name : rewriteName(name, ids);
            matcher.appendReplacement(result, Matcher.quoteReplacement("${" + replacement + "}"));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    /**
     * @param condition the function's condition, or {@code null}
     * @param path      {@link #DEFAULT_ROUTE} for the route of an event without a path and a method
     * @param event     the properties of the event that declares the route
     */
    private record HttpApiRoute(String functionLogicalId, String condition, String eventId, String apiLogicalId,
                                String path, String httpMethod, JsonNode event) {

        String key() {
            return DEFAULT_ROUTE.equals(path) ? path : httpMethod.toUpperCase(Locale.ROOT) + " " + path;
        }
    }

    /**
     * Collects the HttpApi-typed Function events with the {@code AWS::Serverless::HttpApi} each is bound to: the one
     * its {@code ApiId} refers to, or for an event without one the API that all of these share.
     */
    private List<HttpApiRoute> collectHttpApiRoutes(List<SamEvent> events, JsonNode resources,
                                                    UnaryOperator<JsonNode> parameters) {
        List<HttpApiRoute> routes = new ArrayList<>();
        for (SamEvent event : events) {
            if (!"HttpApi".equals(event.type())) {
                continue;
            }
            JsonNode p = event.properties();
            String apiLogicalId = httpApiOf(p.path("ApiId"), resources);
            if (apiLogicalId == null) {
                throw event.invalid("ApiId must be a valid reference to an 'AWS::Serverless::HttpApi' resource in "
                        + "same template.");
            }
            JsonNode path = parameters.apply(p.path("Path"));
            JsonNode method = parameters.apply(p.path("Method"));
            if (!isTruthy(path) && !isTruthy(method)) {
                path = StringNode.valueOf(DEFAULT_ROUTE);
                method = StringNode.valueOf(ANY_METHOD);
            }
            String routePath = event.requiredText("Path", path);
            String httpMethod = event.requiredText("Method", method);
            routes.add(new HttpApiRoute(event.ownerId(), SamConditions.of(resources.get(event.ownerId())),
                    event.id(), apiLogicalId, routePath,
                    ANY_METHOD.equalsIgnoreCase(httpMethod) ? "ANY" : httpMethod, p));
        }
        return routes;
    }

    /** The logical ID of the API an event is bound to, or {@code null} when its {@code ApiId} refers to none. */
    private static String httpApiOf(JsonNode apiId, JsonNode resources) {
        boolean shared = apiId.isMissingNode() || apiId.isNull();
        String id = shared ? SamImplicitApi.HTTP
                : JsonNodes.asText(apiId.isString() ? apiId : apiId.path("Ref"), null);
        if (id == null || shared && !resources.has(id)) {
            return id;
        }
        return "AWS::Serverless::HttpApi".equals(JsonNodes.asText(resources.path(id).path("Type"), "")) ? id : null;
    }

    private String expandServerlessHttpApi(String logicalId, JsonNode source, JsonNode properties,
                                           List<HttpApiRoute> allRoutes, SamEventTargets targets,
                                           ObjectNode resources,
                                           UnaryOperator<JsonNode> parameters,
                                           Map<String, List<String>> stageDependencies, SamConditions conditions) {
        resources.remove(logicalId);
        Set<String> others = Set.copyOf(resources.propertyNames());
        String apiCondition = SamConditions.of(source);
        List<HttpApiRoute> routes = allRoutes.stream()
                .filter(route -> logicalId.equals(route.apiLogicalId())).toList();

        ObjectNode apiDef = objectMapper.createObjectNode();
        apiDef.put("Type", "AWS::ApiGatewayV2::Api");
        ObjectNode apiProps = objectMapper.createObjectNode();
        apiProps.set("Name", httpApiName(logicalId, properties));
        apiProps.put("ProtocolType", "HTTP");
        copyIfPresent(properties, "Description", apiProps);

        // Preserve inline OpenAPI route definitions so the ApiGatewayV2 provisioner can
        // materialize the routes and integrations declared by SAM DefinitionBody. An HttpApi
        // declaring neither DefinitionBody nor DefinitionUri is also accepted: measured against
        // real AWS, us-east-1, create-change-set, it still expands to a bare
        // AWS::ApiGatewayV2::Api and its default stage, carrying no Body and no BodyS3Location.
        applyDefinitionSource(logicalId, properties, apiProps);
        applyHttpApiSettings(logicalId, properties, parameters, apiProps);
        apiDef.set("Properties", apiProps);
        resources.set(logicalId, apiDef);

        SamHttpApiAuth auth = new SamHttpApiAuth(objectMapper, logicalId, properties.path("Auth"), parameters);
        JsonNode body = apiProps.path("Body");
        auth.addSchemes(body, !apiProps.has("BodyS3Location"));
        // The document of a DefinitionBody brings its own authorizers. A route outside it, and every route of an API
        // without one, names an authorizer resource.
        Map<String, String> authorizerIds = new LinkedHashMap<>();
        if (body.isMissingNode()) {
            auth.authorizerNames().forEach(
                    authorizer -> authorizerId(logicalId, authorizer, auth, authorizerIds, resources));
        }
        auth.functionsToPermit().forEach((authorizer, functionArn) -> addInvokePermission(
                logicalId + sanitize(authorizer) + "AuthorizerPermission", functionArn.deepCopy(),
                SamPolicies.apiPermission("ApiV2Generator._get_authorizer_permission", ref(logicalId)), resources));

        String stageLogicalId = uniqueId(logicalId + "ApiDefaultStage", resources);
        ObjectNode stageDef = objectMapper.createObjectNode();
        stageDef.put("Type", "AWS::ApiGatewayV2::Stage");
        ObjectNode stageProps = objectMapper.createObjectNode();
        stageProps.set("ApiId", ref(logicalId));
        JsonNode stageName = isTruthy(properties.path("StageName"))
                ? properties.path("StageName").deepCopy() : StringNode.valueOf(DEFAULT_ROUTE);
        stageProps.set("StageName", stageName);
        stageProps.put("AutoDeploy", true);
        for (String field : List.of("AccessLogSettings", "DefaultRouteSettings", "StageVariables")) {
            copyIfPresent(properties, field, stageProps);
        }
        JsonNode routeSettings = httpApiRouteSettings(logicalId, properties.path("RouteSettings"), routes,
                conditions);
        if (isPropertyPresent(routeSettings)) {
            stageProps.set("RouteSettings", routeSettings);
        }
        copyIfPresent(apiProps, "Tags", stageProps);
        stageDef.set("Properties", stageProps);
        resources.set(stageLogicalId, stageDef);
        // Keep the deployed stage's identity while accepting the name SAM templates use for it.
        stageDependencies.computeIfAbsent(samHttpApiStageId(logicalId, parameters.apply(stageName)),
                ignored -> new ArrayList<>()).add(stageLogicalId);

        // The operations of the document that events are merged into, by whether an event opens them to every caller.
        Set<JsonNode> opened = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<JsonNode> guarded = Collections.newSetFromMap(new IdentityHashMap<>());
        for (HttpApiRoute route : routes) {
            SamHttpApiAuth.Guard guard = auth.ofEvent(route.functionLogicalId(), route.eventId(), route.httpMethod(),
                    route.event().path("Auth"));
            String condition = conditions.both(route.condition(), apiCondition);
            boolean asks = isTruthy(route.event().path("Auth"));
            List<ObjectNode> operations = httpApiOperations(body, route, auth);
            for (ObjectNode operation : operations) {
                boolean opens = asks && guard.isPublic();
                mergeHttpApiRoute(operation, route, targets, opens && !opened.contains(operation), conditions);
                (opens ? opened : guarded).add(operation);
                if (opened.contains(operation) && guarded.contains(operation)) {
                    throw invalidResource(route.functionLogicalId(), "Event with id [" + route.eventId()
                            + "] is invalid. Authorizer 'NONE' would open an operation of 'DefinitionBody' that "
                            + "another event does not open.");
                }
                if (asks) {
                    auth.guard(operation, guard);
                }
            }
            if (operations.isEmpty()) {
                ObjectNode routeProps = expandHttpApiRoute(logicalId, route, targets, condition, resources);
                auth.apply(guard, routeProps);
                if (auth.usesAuthorizer(guard)) {
                    routeProps.set("AuthorizerId",
                            ref(authorizerId(logicalId, guard.authorizer(), auth, authorizerIds, resources)));
                }
            }
            setCondition(condition, addInvokePermission(
                    route.functionLogicalId() + "HttpApiPermission" + sanitize(logicalId),
                    targets.ref(route.functionLogicalId()), httpApiPermission(logicalId, route), resources));
        }
        auth.guardOthers(body, opened);
        for (String generated : resources.propertyNames()) {
            if (!others.contains(generated) && !generated.equals(logicalId)) {
                passThrough(source, (ObjectNode) resources.path(generated));
            }
        }
        return stageLogicalId;
    }

    /** An API without a {@code Name} has the title of its definition. SAM generates one with the stack's name. */
    private JsonNode httpApiName(String logicalId, JsonNode properties) {
        if (isPropertyPresent(properties.path("Name"))) {
            return properties.path("Name").deepCopy();
        }
        JsonNode title = properties.path("DefinitionBody").path("info").path("title");
        if (isTruthy(title)) {
            return title.deepCopy();
        }
        return isTruthy(properties.path("DefinitionUri")) ? StringNode.valueOf(logicalId) : ref("AWS::StackName");
    }

    /**
     * The settings of the API besides its definition. SAM writes these into the definition in the template or the one
     * it generates, and so refuses them for one in S3.
     */
    private void applyHttpApiSettings(String logicalId, JsonNode properties, UnaryOperator<JsonNode> parameters,
                                      ObjectNode apiProps) {
        copyIfPresent(properties, "FailOnWarnings", apiProps);
        JsonNode cors = httpApiCors(logicalId, properties.path("CorsConfiguration"), parameters, apiProps);
        if (!cors.isEmpty()) {
            apiProps.set("CorsConfiguration", cors);
        }
        if (apiProps.has("BodyS3Location")) {
            for (String property : List.of("DisableExecuteApiEndpoint", "Tags")) {
                if (isTruthy(properties.path(property))) {
                    throw invalidResource(logicalId, property
                            + " works only with inline OpenApi specified in the 'DefinitionBody' property.");
                }
            }
            return;
        }
        copyIfPresent(properties, "DisableExecuteApiEndpoint", apiProps);
        JsonNode tags = properties.path("Tags");
        if (isIntrinsicObject(tags)) {
            apiProps.set("Tags", tags.deepCopy());
        } else {
            ObjectNode allTags = tags.isObject() ? (ObjectNode) tags.deepCopy() : objectMapper.createObjectNode();
            apiProps.set("Tags", allTags.put("httpapi:createdBy", "SAM"));
        }
    }

    /**
     * The CORS settings of an HTTP API, empty where it sets none: {@code true} for every origin, a string for the one
     * allowed origin, or the settings themselves. SAM writes them into the definition as
     * {@code x-amazon-apigateway-cors}, over what it declares there. A property is checked with its parameters
     * resolved, as SAM does, but kept as written, so a reference to a list parameter stays a list.
     */
    private JsonNode httpApiCors(String logicalId, JsonNode cors, UnaryOperator<JsonNode> parameters,
                                 ObjectNode apiProps) {
        if (isPropertyPresent(cors) && !cors.isBoolean() && !cors.isString() && !cors.isObject()) {
            throw invalidResource(logicalId, "Type of property 'CorsConfiguration' is invalid.");
        }
        JsonNode resolved = parameters.apply(cors);
        if (!isTruthy(resolved)) {
            return objectMapper.createObjectNode();
        }
        if (apiProps.has("BodyS3Location")) {
            throw invalidResource(logicalId,
                    "Cors works only with inline OpenApi specified in 'DefinitionBody' property.");
        }
        JsonNode body = apiProps.path("Body");
        // SAM generates a definition in place of an empty one.
        if (isTruthy(body) && !(body.path("paths").isObject()
                && SamRestApiAuth.isOpenApi3Version(body.path("openapi")))) {
            throw invalidResource(logicalId, "Unable to add Cors configuration because 'DefinitionBody' does not "
                    + "contain a valid OpenApi definition.");
        }
        ArrayNode anyOrigin = objectMapper.createArrayNode().add("*");
        JsonNode given = cors;
        if (resolved.isBoolean()) {
            given = objectMapper.createObjectNode().set("AllowOrigins", anyOrigin);
            resolved = given;
        } else if (resolved.isString() || isIntrinsicObject(resolved) && !resolved.has("Fn::If")) {
            given = objectMapper.createObjectNode()
                    .set("AllowOrigins", objectMapper.createArrayNode().add(cors.deepCopy()));
            resolved = given;
        } else if (isIntrinsicObject(resolved)) {
            return cors.deepCopy();
        }
        for (String key : resolved.propertyNames()) {
            if (!CORS_PROPERTIES.contains(key)) {
                throw invalidResource(logicalId, "Invalid key '" + key + "' for 'Cors' property.");
            }
        }
        if (isTrue(resolved.path("AllowCredentials")) && anyOrigin.equals(resolved.path("AllowOrigins"))) {
            throw invalidResource(logicalId, "Unable to add Cors configuration because 'AllowCredentials' can not be "
                    + "true when 'AllowOrigin' is \"'*'\" or not set.");
        }

        JsonNode declared = body.path(ApiGatewayV2OpenApiImporter.EXT_CORS);
        ObjectNode merged = objectMapper.createObjectNode();
        for (String property : CORS_PROPERTIES) {
            JsonNode value = resolved.path(property);
            boolean overrides = switch (property) {
                case "MaxAge" -> isPropertyPresent(value);
                case "AllowCredentials" -> isTrue(value);
                default -> isTruthy(value);
            };
            JsonNode effective = overrides ? given.path(property)
                    : declared.path(Character.toLowerCase(property.charAt(0)) + property.substring(1));
            if (isPropertyPresent(effective)) {
                merged.set(property, effective.deepCopy());
            }
        }
        return merged;
    }

    private static boolean isTrue(JsonNode value) {
        return value.isBoolean() && isTruthy(value);
    }

    /** The stage's settings of single routes, in which those of an event take precedence over the API's. */
    private JsonNode httpApiRouteSettings(String logicalId, JsonNode declared, List<HttpApiRoute> routes,
                                          SamConditions conditions) {
        JsonNode settings = declared.deepCopy();
        for (HttpApiRoute route : routes) {
            JsonNode own = route.event().path("RouteSettings");
            if (!isPropertyPresent(own)) {
                continue;
            }
            if (!isPropertyPresent(settings)) {
                settings = objectMapper.createObjectNode();
            }
            if (!own.isObject() || isIntrinsicObject(own)) {
                throw invalidResource(route.functionLogicalId(), "Event with id [" + route.eventId()
                        + "] is invalid. Property 'RouteSettings' should be a map.");
            }
            if (!settings.isObject() || isIntrinsicObject(settings)) {
                throw invalidResource(logicalId, "Property 'RouteSettings' should be a map.");
            }
            JsonNode current = settings.path(route.key());
            JsonNode base = route.condition() == null ? current : declared.path(route.key());
            ObjectNode merged = base.isObject() ? (ObjectNode) base.deepCopy() : objectMapper.createObjectNode();
            own.properties().forEach(entry -> merged.set(entry.getKey(), entry.getValue().deepCopy()));
            ((ObjectNode) settings).set(route.key(), route.condition() == null
                    ? merged : conditions.onlyIf(route.condition(), merged, current));
        }
        return settings;
    }

    /** The logical ID SAM gives the stage, from its name once parameters are resolved. */
    private static String samHttpApiStageId(String logicalId, JsonNode stageName) {
        if (!stageName.isString()) {
            return logicalId + "Stage";
        }
        String name = JsonNodes.asText(stageName);
        if (DEFAULT_ROUTE.equals(name)) {
            return logicalId + "ApiGatewayDefaultStage";
        }
        return ALPHANUMERIC.matcher(name).matches() ? logicalId + name + "Stage"
                : logicalId + "Stage" + Digests.sha1Hex(name).substring(0, 10);
    }

    /** The logical ID of the authorizer resource called {@code name}, which is added when it isn't there yet. */
    private String authorizerId(String apiLogicalId, String name, SamHttpApiAuth auth, Map<String, String> ids,
                                ObjectNode resources) {
        return ids.computeIfAbsent(name, added -> {
            String id = uniqueId(apiLogicalId + sanitize(added) + "Authorizer", resources);
            resources.set(id, auth.authorizerResource(added));
            return id;
        });
    }

    /**
     * What the document's operation for {@code route} may turn out to be, or nothing when it has none. A path that
     * depends on a condition gets the operation in each form that lacks it, as SAM adds it.
     */
    private List<ObjectNode> httpApiOperations(JsonNode definitionBody, HttpApiRoute route, SamHttpApiAuth auth) {
        JsonNode path = definitionBody.path("paths").path(route.path());
        if (!path.isObject()) {
            return List.of();
        }
        String operationName = "ANY".equalsIgnoreCase(route.httpMethod())
                ? ANY_METHOD : route.httpMethod().toLowerCase(Locale.ROOT);
        List<ObjectNode> operations = new ArrayList<>();
        for (JsonNode pathItem : auth.branches(path)) {
            JsonNode operation = fieldIgnoreCase(pathItem, operationName);
            if (operation.isObject()) {
                auth.branches(operation).forEach(form -> operations.add((ObjectNode) form));
            } else if (pathItem != path) {
                operations.add(((ObjectNode) pathItem).putObject(operationName));
            }
        }
        return operations;
    }

    /**
     * SAM merges a Function HttpApi event into an existing OpenAPI operation instead of emitting a
     * second route with the same key. Preserve the operation's documentation while adding the
     * Lambda integration only when the body does not already provide one. What the event of a conditional
     * function sets holds only where the function exists. Elsewhere the operation keeps what it had, unless the
     * event {@code opens} it: the operation is public in both cases, and its own integration was not meant to be.
     */
    private void mergeHttpApiRoute(ObjectNode operation, HttpApiRoute route, SamEventTargets targets,
                                   boolean opens, SamConditions conditions) {
        JsonNode existing = operation.path("x-amazon-apigateway-integration");
        boolean chosen = CloudFormationTemplateEngine.callsIntrinsic(existing);
        if (chosen && route.condition() == null) {
            return;
        }
        JsonNode otherwise = existing.isObject() && !opens ? existing.deepCopy() : objectMapper.missingNode();
        ObjectNode integration;
        if (existing.isObject() && !chosen) {
            integration = (ObjectNode) existing;
        } else {
            integration = objectMapper.createObjectNode();
            integration.put("type", "aws_proxy");
            integration.put("httpMethod", "POST");
            integration.put("payloadFormatVersion", "2.0");
            integration.set("uri", lambdaInvokeUri(objectMapper, "FnArn", targets.arn(route.functionLogicalId())));
        }
        copyRenamed(route.event(), "TimeoutInMillis", integration, "timeoutInMillis");
        if (isTruthy(route.event().path("PayloadFormatVersion"))) {
            integration.set("payloadFormatVersion", versionText(route.event().path("PayloadFormatVersion")));
        }
        operation.set("x-amazon-apigateway-integration", route.condition() == null ? integration
                : conditions.onlyIf(route.condition(), integration, otherwise));
    }

    /** A version such as {@code 2.0}, which YAML reads as a number unless it is quoted, as text. */
    static JsonNode versionText(JsonNode version) {
        return version.isNumber() ? StringNode.valueOf(JsonNodes.asText(version)) : version.deepCopy();
    }

    private JsonNode fieldIgnoreCase(JsonNode node, String fieldName) {
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            if (field.getKey().equalsIgnoreCase(fieldName)) {
                return field.getValue();
            }
        }
        return objectMapper.missingNode();
    }

    /** Adds the route of an event with its integration, and returns the route's properties. */
    private ObjectNode expandHttpApiRoute(String apiLogicalId, HttpApiRoute route, SamEventTargets targets,
                                          String condition, ObjectNode resources) {
        String integrationLogicalId = uniqueId(
                apiLogicalId + "Integration" + sanitize(route.functionLogicalId()), resources);
        ObjectNode integDef = objectMapper.createObjectNode();
        integDef.put("Type", "AWS::ApiGatewayV2::Integration");
        ObjectNode integProps = objectMapper.createObjectNode();
        integProps.set("ApiId", ref(apiLogicalId));
        integProps.put("IntegrationType", "AWS_PROXY");
        integProps.set("IntegrationUri",
                lambdaInvokeUri(objectMapper, "FnArn", targets.arn(route.functionLogicalId())));
        JsonNode version = route.event().path("PayloadFormatVersion");
        integProps.set("PayloadFormatVersion", isTruthy(version) ? versionText(version) : StringNode.valueOf("2.0"));
        copyIfPresent(route.event(), "TimeoutInMillis", integProps);
        integDef.set("Properties", integProps);
        setCondition(condition, integDef);
        resources.set(integrationLogicalId, integDef);

        String routeLogicalId = uniqueId(
                apiLogicalId + "Route" + sanitize(route.functionLogicalId()) + sanitize(route.path()), resources);
        ObjectNode routeDef = objectMapper.createObjectNode();
        routeDef.put("Type", "AWS::ApiGatewayV2::Route");
        ObjectNode routeProps = objectMapper.createObjectNode();
        routeProps.set("ApiId", ref(apiLogicalId));
        routeProps.put("RouteKey", route.key());
        ObjectNode join = objectMapper.createObjectNode();
        ArrayNode joinArgs = objectMapper.createArrayNode();
        joinArgs.add("/");
        ArrayNode joinValues = objectMapper.createArrayNode();
        joinValues.add("integrations");
        joinValues.add(ref(integrationLogicalId));
        joinArgs.add(joinValues);
        join.set("Fn::Join", joinArgs);
        routeProps.set("Target", join);
        routeDef.set("Properties", routeProps);
        setCondition(condition, routeDef);
        resources.set(routeLogicalId, routeDef);
        return routeProps;
    }

    /** The permission of a route of an HTTP API: the catch-all one is for every method and path. */
    private ObjectNode httpApiPermission(String apiLogicalId, HttpApiRoute route) {
        boolean catchAll = DEFAULT_ROUTE.equals(route.path());
        return SamPolicies.apiEventPermission("HttpApi", ref(apiLogicalId),
                catchAll ? "*" : permittedMethod(route.httpMethod()),
                catchAll ? "" : permittedPath(route.path(), HTTP_API_PARAMETER));
    }

    /** The method a permission names for a route's: the translator writes {@code *} for every one. */
    private static String permittedMethod(String method) {
        return "any".equalsIgnoreCase(method) || "x-amazon-apigateway-any-method".equalsIgnoreCase(method) ? "*"
                : method.toUpperCase(Locale.ROOT);
    }

    /** The path a permission names for a route's: no slash at its end, each {@code parameter} a {@code *}. */
    private static String permittedPath(String path, Pattern parameter) {
        String trimmed = path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        return parameter.matcher(trimmed).replaceAll("*");
    }

    /** Gives API Gateway {@code permitted}, a permission SAM writes for a route or authorizer, on {@code function}. */
    private ObjectNode addInvokePermission(String logicalId, JsonNode function, ObjectNode permitted,
                                           ObjectNode resources) {
        ObjectNode permission = objectMapper.createObjectNode();
        permission.put("Type", "AWS::Lambda::Permission");
        permitted.set("FunctionName", function);
        permission.set("Properties", permitted);
        resources.set(uniqueId(logicalId, resources), permission);
        return permission;
    }

    private static void setCondition(String condition, ObjectNode resource) {
        if (condition != null) {
            resource.put("Condition", condition);
        }
    }

    /** Gives a generated resource the attributes SAM hands on to it, unless it has one of its own. */
    static void passThrough(JsonNode source, ObjectNode generated) {
        for (String attribute : List.of("Condition", "DeletionPolicy", "UpdateReplacePolicy")) {
            if (source.hasNonNull(attribute) && !generated.has(attribute)) {
                generated.set(attribute, source.path(attribute).deepCopy());
            }
        }
    }

    private ObjectNode ref(String logicalId) {
        ObjectNode n = objectMapper.createObjectNode();
        n.put("Ref", logicalId);
        return n;
    }

    private ObjectNode getAtt(String logicalId, String attribute) {
        ObjectNode n = objectMapper.createObjectNode();
        ArrayNode a = objectMapper.createArrayNode();
        a.add(logicalId);
        a.add(attribute);
        n.set("Fn::GetAtt", a);
        return n;
    }

    /** Two-arg Fn::Sub producing the AWS_PROXY integration URI for a function (the form floci resolves). */
    static ObjectNode lambdaInvokeUri(ObjectMapper mapper, String variable, JsonNode functionArn) {
        ObjectNode sub = mapper.createObjectNode();
        ArrayNode arr = mapper.createArrayNode();
        arr.add(new AwsArnUtils.Arn("${AWS::Partition}", "apigateway", "${AWS::Region}", "lambda",
                ApiGatewayIntegrationResourceType.PATH.resource("2015-03-31/functions/${" + variable + "}/invocations")).toString());
        ObjectNode vars = mapper.createObjectNode();
        vars.set(variable, functionArn);
        arr.add(vars);
        sub.set("Fn::Sub", arr);
        return sub;
    }

    static String awsServiceRolePolicyArn(String name) {
        return awsManagedPolicyArn("/service-role/" + name);
    }

    /** The ARN of the AWS managed policy with this path and name, for {@code Fn::Sub} to complete. */
    static String awsManagedPolicyArn(String policy) {
        return AwsArnUtils.Arn.global("${AWS::Partition}", "iam", "aws",
                IamResourceType.POLICY.stem() + policy).toString();
    }

    private String sanitize(String s) {
        StringBuilder b = new StringBuilder();
        boolean upper = true;
        for (char c : s.toCharArray()) {
            if (Character.isLetterOrDigit(c)) {
                b.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            } else {
                upper = true;
            }
        }
        return b.length() == 0 ? "Root" : b.toString();
    }

    static String uniqueId(String base, ObjectNode resources) {
        String id = base;
        int i = 2;
        while (resources.has(id)) {
            id = base + i++;
        }
        return id;
    }

    /**
     * Merges the matching {@code Globals.<section>} block into a resource's own {@code Properties},
     * with the resource's own values taking precedence (per the SAM Globals specification). Returns
     * {@code properties} unchanged when there is no matching globals block.
     *
     * <p>Nested objects (e.g. {@code Environment.Variables}, {@code Tags}) are merged key-wise, so a
     * resource only overrides the individual keys it sets and global entries are preserved — matching
     * SAM's map-merge behavior. Lists append global entries first, except
     * {@code Function.Architectures}, which the resource replaces; scalars are overridden.
     */
    private JsonNode mergeGlobals(JsonNode globals, String section, JsonNode properties) {
        JsonNode sectionGlobals = globals.path(section);
        if (!sectionGlobals.isObject()) {
            return properties;
        }
        if (!properties.isObject()) {
            return sectionGlobals.deepCopy();
        }
        ObjectNode merged = (ObjectNode) sectionGlobals.deepCopy();
        if ("Function".equals(section) && properties.has("Architectures")) {
            merged.remove("Architectures");
        }
        return deepMerge(merged, (ObjectNode) properties);
    }

    /**
     * Recursively merges {@code override} into {@code base}: when both sides hold an object for the
     * same key, plain objects are merged key-wise; lists are appended with base entries first;
     * intrinsic function objects and scalar values are replaced by the override value.
     * {@code base} is mutated and returned.
     */
    private ObjectNode deepMerge(ObjectNode base, ObjectNode override) {
        override.properties().iterator().forEachRemaining(entry -> {
            String key = entry.getKey();
            JsonNode overrideValue = entry.getValue();
            JsonNode baseValue = base.get(key);
            if (baseValue != null && baseValue.isObject() && overrideValue.isObject()
                    && !isIntrinsicObject(baseValue) && !isIntrinsicObject(overrideValue)) {
                base.set(key, deepMerge((ObjectNode) baseValue, (ObjectNode) overrideValue));
            } else if (baseValue instanceof ArrayNode baseArray && overrideValue.isArray()) {
                baseArray.addAll((ArrayNode) overrideValue.deepCopy());
            } else {
                base.set(key, overrideValue.deepCopy());
            }
        });
        return base;
    }

    static boolean isIntrinsicObject(JsonNode value) {
        if (!value.isObject() || value.size() != 1) {
            return false;
        }
        String key = value.propertyNames().iterator().next();
        return key.equals("Ref") || key.startsWith("Fn::");
    }

    /** The methods of SAM's translator that make an execution role, by which {@link SamPolicies} has its policies. */
    private static final String FUNCTION_ROLE = "SamFunction._construct_role";
    private static final String WEB_FUNCTION_ROLE = "SamWebFunction._construct_role";

    /** The alias of a function's {@code AutoPublishAlias} and the role generated for it, each {@code null} without. */
    private record ExpandedFunction(String aliasId, ObjectNode role) {
    }

    private ExpandedFunction expandServerlessFunction(String logicalId, JsonNode properties, JsonNode source,
                                                      ObjectNode template, ObjectNode resources,
                                                      SamConditions conditions,
                                                      Map<String, String> parameterValues,
                                                      DeployedAliases deployedAliases, String partition) {
        resources.remove(logicalId);
        ObjectNode passthrough = passthroughAttributes(source);

        SamFunctionRole role = new SamFunctionRole(objectMapper, conditions,
                node -> resolveParameterRefs(node, template, parameterValues), logicalId, source, properties);
        ObjectNode lambdaResource = createLambdaFunction(logicalId, role, properties, template, parameterValues);
        resources.set(logicalId, lambdaResource);

        String aliasLogicalId = expandAutoPublishAlias(logicalId, properties,
                (ObjectNode) lambdaResource.path("Properties"), passthrough, template, parameterValues, deployedAliases,
                resources);
        List<ObjectNode> eventInvokePolicies = expandEventInvokeConfig(
                logicalId, properties, aliasLogicalId, passthrough, template, resources, parameterValues);

        ObjectNode roleResource = role.generate(FUNCTION_ROLE, partition, eventInvokePolicies).orElse(null);
        if (roleResource != null) {
            requireUnused(resources, logicalId, logicalId + "Role", "AWS::IAM::Role");
            resources.set(logicalId + "Role", roleResource);
        }
        return new ExpandedFunction(aliasLogicalId, roleResource);
    }

    /**
     * Expands {@code AutoPublishAlias} into the {@code AWS::Lambda::Version} +
     * {@code AWS::Lambda::Alias} pair real SAM generates, so an alias-qualified invoke
     * ({@code <function>:production}) resolves instead of failing with "Alias not found".
     * Without this the property is silently dropped and the deploy still reports
     * CREATE_COMPLETE, so the failure only surfaces later, at invoke time.
     *
     * <p>The alias name is a literal or a reference to a parameter (e.g. {@code !Ref StageName}),
     * and SAM refuses any other intrinsic function. The logical id is {@code <function>Alias<name>}, with
     * the name as it is written and {@code D} and {@code U} for the hyphens and underscores that a logical
     * id cannot have.
     *
     * <p>The function reference and version attribute establish function → version → alias
     * dependencies, so the alias selects the immutable version published by this stack. The
     * version's logical id carries a hash of what a new version publishes (see
     * {@link #versionLogicalId}), so an update that changes the code names a new version resource,
     * which publishes, and the alias follows it; a given {@code AutoPublishCodeSha256} fixes the id
     * instead.
     */
    private String expandAutoPublishAlias(String functionLogicalId, JsonNode properties, ObjectNode functionProperties,
                                          ObjectNode passthrough, JsonNode template,
                                          Map<String, String> parameterValues, DeployedAliases deployedAliases,
                                          ObjectNode resources) {
        validateVersionProperties(functionLogicalId, properties);
        JsonNode written = properties.path("AutoPublishAlias");
        JsonNode aliasName = resolveParameterRefs(written, template, parameterValues);
        if (aliasName.isMissingNode() || aliasName.isNull()
                || (aliasName.isString() && JsonNodes.asText(aliasName).isBlank())) {
            if (isTruthy(properties.path("ProvisionedConcurrencyConfig"))) {
                throw invalidResource(functionLogicalId,
                        "'ProvisionedConcurrencyConfig' requires 'AutoPublishAlias'.");
            }
            return null;
        }
        String name = aliasName(functionLogicalId, aliasName);
        String aliasId = uniqueId(deployedAliases.idOf(
                functionLogicalId + "Alias" + name.replace("-", "D").replace("_", "U"),
                functionLogicalId + "Alias" + (written.isString() ? sanitize(name) : "")), resources);

        appendCodeSha256ToDescription(functionLogicalId, properties, functionProperties, template, parameterValues);
        String versionId = uniqueId(
                versionLogicalId(functionLogicalId, properties, functionProperties, template, parameterValues),
                resources);
        ObjectNode versionDef = objectMapper.createObjectNode();
        versionDef.put("Type", "AWS::Lambda::Version");
        ObjectNode versionProps = objectMapper.createObjectNode();
        versionProps.set("FunctionName", ref(functionLogicalId));
        copyRenamed(properties, "VersionDescription", versionProps, "Description");
        versionDef.set("Properties", versionProps);
        versionDef.setAll(passthrough.deepCopy());
        // The version a new hash replaces leaves the template on that update; like SAM, keep it
        // published unless the template says otherwise, so the update reports it DELETE_SKIPPED.
        if (!versionDef.has("DeletionPolicy")) {
            versionDef.set("DeletionPolicy", defaultVersionDeletionPolicy(properties));
        }
        resources.set(versionId, versionDef);

        ObjectNode aliasDef = objectMapper.createObjectNode();
        aliasDef.put("Type", "AWS::Lambda::Alias");
        ObjectNode aliasProps = objectMapper.createObjectNode();
        aliasProps.set("FunctionName", ref(functionLogicalId));
        aliasProps.set("Name", aliasName.deepCopy());
        aliasProps.set("FunctionVersion", getAtt(versionId, "Version"));
        if (isTruthy(properties.path("ProvisionedConcurrencyConfig"))) {
            aliasProps.set("ProvisionedConcurrencyConfig",
                    properties.get("ProvisionedConcurrencyConfig").deepCopy());
        }
        aliasDef.set("Properties", aliasProps);
        aliasDef.setAll(passthrough.deepCopy());
        resources.set(aliasId, aliasDef);
        return aliasId;
    }

    /** The name of an {@code AutoPublishAlias} whose parameters are resolved, checked as SAM checks it. */
    private String aliasName(String functionLogicalId, JsonNode aliasName) {
        if (!aliasName.isString()) {
            throw invalidResource(functionLogicalId,
                    "'AutoPublishAlias' must be a string or a Ref to a template parameter");
        }
        String name = JsonNodes.asText(aliasName);
        if (!ALIAS_NAME.matcher(name).matches()) {
            throw invalidResource(functionLogicalId, "AutoPublishAlias name ('" + name + "') must contain only alphanumeric "
                    + "characters, hyphens, or underscores matching (?!^[0-9]+$)([a-zA-Z0-9-_]+) pattern.");
        }
        return name;
    }

    /**
     * Appends a given {@code AutoPublishCodeSha256} to the function's {@code Description}, after a
     * space, as SAM does. Lambda publishes no version of a function that has not changed since its
     * last one, so without this a new value for the same code names a new version resource that
     * publishes nothing, and the alias stays where it was. Like SAM, it resolves the description's
     * template parameters first and joins any other intrinsic function with the value through
     * {@code Fn::Join}. SAM tests the property as written, not the value it resolves to, so a
     * {@code Ref} to an empty value appends an empty value.
     */
    private void appendCodeSha256ToDescription(String functionLogicalId, JsonNode properties,
                                               ObjectNode functionProperties, JsonNode template,
                                               Map<String, String> parameterValues) {
        if (!isTruthy(properties.path("AutoPublishCodeSha256"))) {
            return;
        }
        String codeSha256 = autoPublishCodeSha256(functionLogicalId, properties, template, parameterValues);
        JsonNode description = resolveParameterRefs(properties.path("Description"), template, parameterValues);
        if (!isTruthy(description)) {
            functionProperties.put("Description", codeSha256);
        } else if (description.isString()) {
            functionProperties.put("Description", JsonNodes.asText(description) + " " + codeSha256);
        } else {
            ObjectNode joined = objectMapper.createObjectNode();
            joined.set("Fn::Join", objectMapper.createArrayNode().add(" ")
                    .add(objectMapper.createArrayNode().add(description.deepCopy()).add(codeSha256)));
            functionProperties.set("Description", joined);
        }
    }

    /**
     * SAM's {@code DeletionPolicy} for the version when the function declares none: the function's
     * {@code VersionDeletionPolicy}, else {@code Delete} for a function on a capacity provider and
     * {@code Retain} for any other.
     */
    private JsonNode defaultVersionDeletionPolicy(JsonNode properties) {
        JsonNode versionDeletionPolicy = properties.path("VersionDeletionPolicy");
        if (isPropertyPresent(versionDeletionPolicy)) {
            return versionDeletionPolicy.deepCopy();
        }
        return StringNode.valueOf(isPropertyPresent(properties.path("CapacityProviderConfig")) ? "Delete" : "Retain");
    }

    /**
     * The checks SAM makes on every function's version properties before it transforms them: the
     * type each must have, and that {@code VersionDeletionPolicy} comes with an
     * {@code AutoPublishAlias}. Like SAM, it takes any one-key object for an intrinsic function where
     * the property allows one.
     */
    private void validateVersionProperties(String functionLogicalId, JsonNode properties) {
        JsonNode codeSha256 = properties.path("AutoPublishCodeSha256");
        if (isPropertyPresent(codeSha256) && !codeSha256.isString() && !isOneKeyObject(codeSha256)) {
            throw invalidResource(functionLogicalId, "Type of property 'AutoPublishCodeSha256' is invalid.");
        }
        JsonNode allProperties = properties.path("AutoPublishAliasAllProperties");
        if (isPropertyPresent(allProperties) && !allProperties.isBoolean()) {
            throw invalidResource(functionLogicalId, "Type of property 'AutoPublishAliasAllProperties' is invalid.");
        }
        JsonNode versionDeletionPolicy = properties.path("VersionDeletionPolicy");
        if (!isPropertyPresent(versionDeletionPolicy)) {
            return;
        }
        boolean allowed = versionDeletionPolicy.isString()
                && List.of("Delete", "Retain").contains(JsonNodes.asText(versionDeletionPolicy));
        if (!allowed && !isOneKeyObject(versionDeletionPolicy)) {
            throw invalidResource(functionLogicalId,
                    "Property 'VersionDeletionPolicy' should be a one of the strings: 'Delete' or 'Retain'.");
        }
        if (!isPropertyPresent(properties.path("AutoPublishAlias"))) {
            throw invalidResource(functionLogicalId, "'VersionDeletionPolicy' requires 'AutoPublishAlias'.");
        }
    }

    private static boolean isOneKeyObject(JsonNode node) {
        return node.isObject() && node.size() == 1;
    }

    /**
     * The logical id of the version the alias points at: {@code <Function>Version} and the first ten
     * hex digits of the SHA-1 of the function's {@code Code}, with references to template parameters
     * resolved, merged with its {@code Environment}, its {@code MemorySize} and a {@code SnapStart}
     * that applies, as sorted compact JSON with characters outside printable ASCII as lowercase hex
     * escapes, apart from JSON's short escapes such as a newline's; that is the id SAM gives. Under
     * {@code AutoPublishAliasAllProperties} the hash covers all the properties this transform gives
     * the function, the code's parameter references still resolved, plus its {@code SnapStart},
     * which makes the id floci's own. A string
     * {@code AutoPublishCodeSha256} names the version itself, by its first ten characters. A change
     * to the hashed input is a new logical id, so a new version resource, which publishes when the
     * function's code or configuration changed since its last version. Unchanged, the id and the
     * version it published stay, since the version provisioner never republishes under the same id.
     */
    private String versionLogicalId(String functionLogicalId, JsonNode samProperties, JsonNode functionProperties,
                                    JsonNode template, Map<String, String> parameterValues) {
        String codeSha256 = autoPublishCodeSha256(functionLogicalId, samProperties, template, parameterValues);
        if (codeSha256 != null && !codeSha256.isEmpty()) {
            String given = codeSha256.substring(0, Math.min(10, codeSha256.length()));
            if (!ALPHANUMERIC.matcher(given).matches()) {
                throw invalidResource(functionLogicalId + "Version" + given, "Logical ids must be alphanumeric.");
            }
            return functionLogicalId + "Version" + given;
        }
        // SAM resolves the code in place, so the all-properties hash sees it resolved as well.
        JsonNode code = resolveParameterRefs(functionProperties.path("Code"), template, parameterValues);
        ObjectNode hashed = objectMapper.createObjectNode();
        JsonNode snapStart = samProperties.path("SnapStart");
        if (JsonNodes.asBoolean(samProperties.path("AutoPublishAliasAllProperties"), false)) {
            hashed.setAll((ObjectNode) functionProperties.deepCopy());
            if (code.isObject()) {
                hashed.set("Code", code);
            }
            if (isPropertyPresent(snapStart)) {
                hashed.set("SnapStart", snapStart.deepCopy());
            }
        } else {
            if (code.isObject()) {
                hashed.setAll((ObjectNode) code);
            }
            JsonNode environment = functionProperties.path("Environment");
            if (environment.isObject()) {
                hashed.setAll((ObjectNode) environment.deepCopy());
            }
            if (functionProperties.has("MemorySize")) {
                hashed.set("MemorySize", functionProperties.get("MemorySize").deepCopy());
            }
            // SAM hashes a SnapStart that applies, so the id matches the one SAM gives. A missing
            // ApplyOn means None; a null one does not.
            JsonNode applyOn = snapStart.path("ApplyOn");
            if (snapStart.isObject() && !applyOn.isMissingNode() && !"None".equals(JsonNodes.asText(applyOn, null))) {
                hashed.set("SnapStart", snapStart.deepCopy());
            }
        }
        return functionLogicalId + "Version" + samHashSuffix(hashed, functionLogicalId);
    }

    /**
     * The function's {@code AutoPublishCodeSha256} with template parameters resolved, or null when it
     * declares none. As in SAM, an intrinsic function that does not resolve to a string is refused.
     */
    private String autoPublishCodeSha256(String functionLogicalId, JsonNode samProperties, JsonNode template,
                                         Map<String, String> parameterValues) {
        JsonNode given = samProperties.path("AutoPublishCodeSha256");
        if (!isPropertyPresent(given)) {
            return null;
        }
        JsonNode resolved = resolveParameterRefs(given, template, parameterValues);
        if (!resolved.isString()) {
            throw invalidResource(functionLogicalId, "AutoPublishCodeSha256 must be a string");
        }
        return JsonNodes.asText(resolved);
    }

    /**
     * {@code node} with each reference to a template parameter replaced by the stack's value for it,
     * or else its {@code Default}, as SAM resolves the code before hashing it: a {@code Ref}, and a
     * {@code ${Name}} in the string of an {@code Fn::Sub}. Any other reference is left as written.
     */
    private JsonNode resolveParameterRefs(JsonNode node, JsonNode template, Map<String, String> parameterValues) {
        if (node.isObject() && node.size() == 1 && node.path("Ref").isString()) {
            String value = parameterValue(JsonNodes.asText(node.path("Ref")), template, parameterValues);
            return value == null ? node : StringNode.valueOf(value);
        }
        if (node.isObject() && node.size() == 1 && node.has("Fn::Sub")) {
            JsonNode sub = node.get("Fn::Sub");
            ObjectNode resolved = objectMapper.createObjectNode();
            if (sub.isString()) {
                resolved.put("Fn::Sub", substituteParameters(JsonNodes.asText(sub), template, parameterValues, Set.of()));
            } else if (sub.isArray() && !sub.isEmpty() && sub.get(0).isString()) {
                Set<String> localVariables = new LinkedHashSet<>();
                if (sub.size() > 1 && sub.get(1).isObject()) {
                    sub.get(1).propertyNames().iterator().forEachRemaining(localVariables::add);
                }
                ArrayNode arguments = (ArrayNode) resolveParameterRefs(sub, template, parameterValues);
                arguments.set(0, StringNode.valueOf(substituteParameters(JsonNodes.asText(sub.get(0)), template,
                        parameterValues, localVariables)));
                resolved.set("Fn::Sub", arguments);
            } else {
                resolved.set("Fn::Sub", resolveParameterRefs(sub, template, parameterValues));
            }
            return resolved;
        }
        if (node.isObject()) {
            ObjectNode resolved = objectMapper.createObjectNode();
            node.properties().forEach(entry ->
                    resolved.set(entry.getKey(), resolveParameterRefs(entry.getValue(), template, parameterValues)));
            return resolved;
        }
        if (node.isArray()) {
            ArrayNode resolved = objectMapper.createArrayNode();
            node.forEach(element -> resolved.add(resolveParameterRefs(element, template, parameterValues)));
            return resolved;
        }
        return node;
    }

    /**
     * {@code text} with each {@code ${Name}} naming a template parameter replaced by its value. Names that
     * the same {@code Fn::Sub} localizes in its variable map are left for the template engine to resolve.
     */
    private static String substituteParameters(String text, JsonNode template, Map<String, String> parameterValues,
                                               Set<String> localVariables) {
        Matcher matcher = SUB_REFERENCE.matcher(text);
        StringBuilder substituted = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            String value = localVariables.contains(name) ? null : parameterValue(name, template, parameterValues);
            matcher.appendReplacement(substituted, Matcher.quoteReplacement(value == null ? matcher.group() : value));
        }
        matcher.appendTail(substituted);
        return substituted.toString();
    }

    /** The stack's value for a template parameter, else its {@code Default}, or null for any other name. */
    private static String parameterValue(String name, JsonNode template, Map<String, String> parameterValues) {
        if (parameterValues.containsKey(name)) {
            return parameterValues.get(name);
        }
        JsonNode defaultValue = template.path("Parameters").path(name).path("Default");
        return defaultValue.isValueNode() ? JsonNodes.asText(defaultValue) : null;
    }

    private static final List<String> EVENT_INVOKE_DESTINATION_TYPES =
            List.of("SQS", "SNS", "EventBridge", "Lambda", "S3Bucket");
    private static final List<String> WEB_AUTO_DEPLOYMENT_MODES = List.of("LatestRevision", "Disabled");

    /** The resource attributes SAM copies from a function onto every resource it generates for it. */
    private static final List<String> PASSTHROUGH_ATTRIBUTES = List.of("Condition", "DeletionPolicy", "UpdateReplacePolicy");

    private ObjectNode passthroughAttributes(JsonNode source) {
        ObjectNode attributes = objectMapper.createObjectNode();
        for (String attribute : PASSTHROUGH_ATTRIBUTES) {
            if (isPropertyPresent(source.path(attribute))) {
                attributes.set(attribute, source.path(attribute).deepCopy());
            }
        }
        return attributes;
    }

    /** What expanding one function's EventInvokeConfig shares between its destinations. */
    private record EventInvokeContext(String functionLogicalId, String configLogicalId, ObjectNode passthrough,
                                      ObjectNode template, ObjectNode resources, List<ObjectNode> policies,
                                      Map<String, String> parameterValues) {

        String functionCondition() {
            return JsonNodes.asText(passthrough.path("Condition"), null);
        }
    }

    /**
     * Expands {@code EventInvokeConfig} as SAM's translator does: an
     * {@code AWS::Lambda::EventInvokeConfig} named {@code <Function>EventInvokeConfig}, on
     * {@code $LATEST} or, with {@code AutoPublishAlias}, on that alias. Each destination's SAM-only
     * {@code Type} is dropped from the configuration and becomes the inline role policy letting
     * the function deliver there. An SQS or SNS destination given only its {@code Type} gets the
     * queue or topic SAM creates for it. Returns those policies, for the generated execution role.
     *
     * <p>A {@code Destination} that is an {@code Fn::If} with {@code AWS::NoValue} in one branch
     * creates the queue or topic only under that branch's condition, using the condition names
     * SAM generates, so the expanded template matches {@code sam deploy}'s.
     */
    private List<ObjectNode> expandEventInvokeConfig(String functionLogicalId, JsonNode properties,
                                                     String aliasLogicalId, ObjectNode passthrough,
                                                     ObjectNode template, ObjectNode resources,
                                                     Map<String, String> parameterValues) {
        JsonNode config = properties.path("EventInvokeConfig");
        if (isPropertyPresent(config) && !config.isObject()) {
            throw invalidResource(functionLogicalId, "Property 'EventInvokeConfig' should be a map.");
        }
        if (!config.isObject() || config.isEmpty()) {
            return List.of();
        }
        EventInvokeContext context = new EventInvokeContext(functionLogicalId,
                functionLogicalId + "EventInvokeConfig", passthrough, template, resources, new ArrayList<>(),
                parameterValues);
        requireUnused(context.resources(), context.functionLogicalId(), context.configLogicalId(), "AWS::Lambda::EventInvokeConfig");
        ObjectNode destinations = objectMapper.createObjectNode();

        JsonNode destinationConfig = config.path("DestinationConfig");
        if (isTruthy(destinationConfig)) {
            if (!destinationConfig.isObject()) {
                throw invalidResource(functionLogicalId,
                        "Property 'EventInvokeConfig.DestinationConfig' should be a map.");
            }
            for (String event : List.of("OnSuccess", "OnFailure")) {
                JsonNode destination = destinationConfig.path(event);
                if (!isPropertyPresent(destination)) {
                    continue;
                }
                if (!destination.isObject()) {
                    throw invalidResource(functionLogicalId,
                            "Property 'EventInvokeConfig.DestinationConfig." + event + "' should be a map.");
                }
                ObjectNode target = objectMapper.createObjectNode();
                target.set("Destination", expandDestination(context, context.configLogicalId() + event, destination));
                destinations.set(event, target);
            }
        }

        ObjectNode configProps = objectMapper.createObjectNode();
        configProps.set("FunctionName", ref(functionLogicalId));
        if (aliasLogicalId != null) {
            configProps.set("Qualifier", properties.path("AutoPublishAlias").deepCopy());
        } else {
            configProps.put("Qualifier", "$LATEST");
        }
        configProps.set("DestinationConfig", destinations);
        copyIfPresent(config, "MaximumEventAgeInSeconds", configProps);
        copyIfPresent(config, "MaximumRetryAttempts", configProps);

        ObjectNode configDef = objectMapper.createObjectNode();
        configDef.put("Type", "AWS::Lambda::EventInvokeConfig");
        configDef.set("Properties", configProps);
        if (aliasLogicalId != null) {
            configDef.set("DependsOn", objectMapper.createArrayNode().add(aliasLogicalId));
        }
        configDef.setAll(passthrough.deepCopy());
        resources.set(context.configLogicalId(), configDef);
        return context.policies();
    }

    /** The queue or topic SAM creates for an SQS or SNS destination given only its Type. */
    private record CreatedDestination(String suffix, String resourceType, boolean arnIsRef) {

        static CreatedDestination forType(String type) {
            return switch (type) {
                case "SQS" -> new CreatedDestination("Queue", "AWS::SQS::Queue", false);
                case "SNS" -> new CreatedDestination("Topic", "AWS::SNS::Topic", true);
                default -> null;
            };
        }
    }

    /**
     * One destination's ARN for the configuration, creating the queue or topic SAM creates when
     * none is given, and adding the policy that lets the function deliver to it.
     */
    private JsonNode expandDestination(EventInvokeContext context, String destinationLogicalId, JsonNode destination) {
        String type = destinationType(destination.path("Type"), context.template(), context.parameterValues());
        if (type == null) {
            throw invalidResource(context.functionLogicalId(), "'Type: " + pythonRepr(destination.path("Type"))
                    + "' must be one of " + pythonRepr(EVENT_INVOKE_DESTINATION_TYPES));
        }
        JsonNode given = destination.path("Destination");
        boolean hasDestination = isPropertyPresent(given);

        String propertyCondition = null;
        JsonNode otherBranch = null;
        if (hasDestination && given.isObject() && given.size() == 1 && given.path("Fn::If").isArray()
                && given.path("Fn::If").size() == 3 && given.path("Fn::If").get(0).isString()) {
            JsonNode branches = given.path("Fn::If");
            boolean trueIsNoValue = isNoValue(branches.get(1));
            boolean falseIsNoValue = isNoValue(branches.get(2));
            if (trueIsNoValue && !falseIsNoValue) {
                propertyCondition = JsonNodes.asText(branches.get(0));
                otherBranch = branches.get(2);
            } else if (falseIsNoValue && !trueIsNoValue) {
                propertyCondition = generatedConditionName("NOT" + JsonNodes.asText(branches.get(0)), context.configLogicalId());
                ObjectNode not = objectMapper.createObjectNode();
                not.set("Fn::Not", objectMapper.createArrayNode().add(conditionRef(JsonNodes.asText(branches.get(0)))));
                conditions(context.template()).set(propertyCondition, not);
                otherBranch = branches.get(1);
            }
        }

        JsonNode resolved = given.deepCopy();
        if (!hasDestination || propertyCondition != null) {
            CreatedDestination created = CreatedDestination.forType(type);
            if (created == null) {
                throw invalidResource(context.functionLogicalId(), "Destination is required if Type is not "
                        + pythonRepr(List.of("SQS", "SNS")));
            }
            String createdLogicalId = destinationLogicalId + created.suffix();
            requireUnused(context.resources(), context.functionLogicalId(), createdLogicalId, created.resourceType());
            ObjectNode createdDef = objectMapper.createObjectNode();
            createdDef.put("Type", created.resourceType());
            createdDef.set("Properties", objectMapper.createObjectNode());
            createdDef.setAll(context.passthrough().deepCopy());
            String createdCondition = andConditions(context, propertyCondition);
            if (createdCondition != null) {
                createdDef.put("Condition", createdCondition);
            }
            context.resources().set(createdLogicalId, createdDef);
            JsonNode createdArn = created.arnIsRef() ? ref(createdLogicalId) : getAtt(createdLogicalId, "Arn");
            if (propertyCondition != null) {
                ObjectNode conditional = objectMapper.createObjectNode();
                conditional.set("Fn::If", objectMapper.createArrayNode()
                        .add(propertyCondition).add(createdArn).add(otherBranch.deepCopy()));
                resolved = conditional;
            } else {
                resolved = createdArn;
            }
        }
        context.policies().add(new SamRolePolicies(objectMapper).delivery(type, destinationLogicalId, resolved));
        return resolved;
    }

    /**
     * The destination type, one of {@link #EVENT_INVOKE_DESTINATION_TYPES} exactly as SAM spells
     * them, or null. SAM resolves a {@code Ref} to a template parameter before checking it: to the
     * value the stack was given, or else to the parameter's {@code Default}.
     */
    private static String destinationType(JsonNode type, JsonNode template, Map<String, String> parameterValues) {
        String value = type.isString() ? JsonNodes.asText(type) : null;
        if (type.isObject() && type.size() == 1 && type.path("Ref").isString()) {
            value = parameterValue(JsonNodes.asText(type.path("Ref")), template, parameterValues);
        }
        return value != null && EVENT_INVOKE_DESTINATION_TYPES.contains(value) ? value : null;
    }

    /** SAM refuses to replace a resource the template already declares with one it generates. */
    static void requireUnused(ObjectNode resources, String functionId, String logicalId, String resourceType) {
        if (resources.has(logicalId)) {
            throw new AwsException("ValidationError", "Transforming resource with id [" + functionId
                    + "] attempts to create a new resource with id [" + logicalId + "] and type \"" + resourceType
                    + "\". A resource with that id already exists within this template. Please use a different id"
                    + " for that resource.", 400);
        }
    }

    /**
     * The condition a created destination carries: the function's, the destination's, or a new
     * one requiring both, named and built as SAM's translator builds it. SAM nests each operand
     * as {@code {"Condition": {"Condition": name}}}, which CloudFormation rejects ("every Condition
     * object must have a single String value."); the shape is kept so floci rejects the stack as
     * AWS does.
     */
    private String andConditions(EventInvokeContext context, String propertyCondition) {
        String functionCondition = context.functionCondition();
        if (functionCondition == null) {
            return propertyCondition;
        }
        if (propertyCondition == null) {
            return functionCondition;
        }
        String name = generatedConditionName(functionCondition + "AND" + propertyCondition, context.functionLogicalId());
        ObjectNode and = objectMapper.createObjectNode();
        and.set("Fn::And", objectMapper.createArrayNode()
                .add(objectMapper.createObjectNode().set("Condition", conditionRef(functionCondition)))
                .add(objectMapper.createObjectNode().set("Condition", conditionRef(propertyCondition))));
        conditions(context.template()).set(name, and);
        return name;
    }

    /**
     * The first ten hex digits of the SHA-1 of SAM's canonical form of {@code hashInput}: properties
     * sorted, non-ASCII escaped, and DEL escaped as well, because ESCAPE_NON_ASCII leaves DEL as it is
     * while SAM's hash input escapes it. A generated logical id is its subject plus this suffix, so a
     * layer version and a function version hash their input exactly alike.
     */
    private String samHashSuffix(JsonNode hashInput, String subject) {
        String serialized;
        try {
            serialized = objectMapper.writer()
                    .with(JsonNodeFeature.WRITE_PROPERTIES_SORTED)
                    .with(JsonWriteFeature.ESCAPE_NON_ASCII)
                    .without(JsonWriteFeature.WRITE_HEX_UPPER_CASE)
                    .writeValueAsString(hashInput)
                    .replace("\u007f", "\\u007f");
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot serialize the hash input of " + subject, e);
        }
        return Digests.sha1Hex(serialized).substring(0, 10);
    }

    /**
     * SAM's generated condition name: the name plus the first ten hex digits of the SHA-1 of
     * {@code hashInput}, cut to CloudFormation's 255-character limit. SHA-1 is SAM's choice and is
     * kept so the names match; nothing here relies on it being collision-resistant.
     */
    static String generatedConditionName(String name, String hashInput) {
        String conditionName = name + Digests.sha1Hex(hashInput).substring(0, 10);
        return conditionName.length() > 255 ? conditionName.substring(0, 255) : conditionName;
    }

    private ObjectNode conditionRef(String conditionName) {
        return objectMapper.createObjectNode().put("Condition", conditionName);
    }

    static ObjectNode conditions(ObjectNode template) {
        JsonNode existing = template.path("Conditions");
        return existing.isObject() ? (ObjectNode) existing : template.putObject("Conditions");
    }

    static boolean isNoValue(JsonNode node) {
        return node.isObject() && node.size() == 1 && "AWS::NoValue".equals(JsonNodes.asText(node.path("Ref")));
    }

    /** Python truthiness, which SAM applies to an optional property before reading it. */
    static boolean isTruthy(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return false;
        }
        if (node.isContainer()) {
            return !node.isEmpty();
        }
        if (node.isString()) {
            return !JsonNodes.asText(node).isEmpty();
        }
        if (node.isBoolean()) {
            return JsonNodes.asBoolean(node, false);
        }
        return node.isNumber() ? JsonNodes.asDouble(node, 0.0) != 0 : true;
    }

    /**
     * How Python's {@code format} prints a value, which is how SAM's messages show one: a top-level
     * string bare, strings inside a dict or list quoted with {@code '}, a missing value as
     * {@code None}.
     */
    private static String pythonRepr(JsonNode value) {
        return value.isString() ? JsonNodes.asText(value) : pythonNested(value);
    }

    static String pythonRepr(List<String> values) {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            out.append(i == 0 ? "" : ", ").append('\'').append(values.get(i)).append('\'');
        }
        return out.append(']').toString();
    }

    private static String pythonNested(JsonNode value) {
        if (value.isMissingNode() || value.isNull()) {
            return "None";
        }
        if (value.isString()) {
            return "'" + JsonNodes.asText(value) + "'";
        }
        if (value.isBoolean()) {
            return JsonNodes.asBoolean(value, false) ? "True" : "False";
        }
        if (value.isArray()) {
            List<String> items = new ArrayList<>();
            value.forEach(item -> items.add(pythonNested(item)));
            return "[" + String.join(", ", items) + "]";
        }
        if (value.isObject()) {
            List<String> entries = new ArrayList<>();
            value.properties().forEach(entry -> entries.add("'" + entry.getKey() + "': " + pythonNested(entry.getValue())));
            return "{" + String.join(", ", entries) + "}";
        }
        return JsonNodes.asText(value);
    }

    static AwsException invalidResource(String logicalId, String reason) {
        return new AwsException("ValidationError", "Resource with id [" + logicalId + "] is invalid. " + reason, 400);
    }

    private void expandWebFunction(String id, JsonNode source, JsonNode properties, ObjectNode resources,
                                   JsonNode template, Map<String, String> parameterValues, String partition) {
        JsonNode resolved = resolveParameterRefs(properties, template, parameterValues);
        validateWebRouting(id, properties, resolved);
        String revisionId = id + "Revision";
        String endpointId = id + "Endpoint";
        String roleId = id + "Role";
        requireUnused(resources, id, revisionId, "AWS::Lambda::WebFunctionRevision");
        requireUnused(resources, id, endpointId, "AWS::Lambda::WebFunctionEndpoint");
        JsonNode roleArn = properties.get("ExecutionRoleArn");
        if (roleArn == null || roleArn.isNull()) {
            requireUnused(resources, id, roleId, "AWS::IAM::Role");
            ObjectNode own = objectMapper.createObjectNode();
            copyIfPresent(properties, "Tags", own);
            resources.set(roleId, new SamFunctionRole(objectMapper, null, UnaryOperator.identity(), id, source, own)
                    .generate(WEB_FUNCTION_ROLE, partition, List.of()).orElseThrow());
            roleArn = getAtt(roleId, "Arn");
        }

        ObjectNode function = resources.putObject(id).put("Type", "AWS::Lambda::WebFunction");
        copyResourceLevelAttributes(source, function);
        ObjectNode functionProps = function.putObject("Properties");
        functionProps.set("FunctionName", properties.hasNonNull("FunctionName")
                ? properties.get("FunctionName") : webFunctionName(id));
        copyIfPresent(properties, "Tags", functionProps);

        ObjectNode revision = passthroughAttributes(source).put("Type", "AWS::Lambda::WebFunctionRevision");
        if (!revision.has("UpdateReplacePolicy")) {
            revision.put("UpdateReplacePolicy", "Retain");
        }
        revision.putArray("DependsOn").add(id);
        resources.set(revisionId, revision);
        ObjectNode revisionProps = revision.putObject("Properties");
        revisionProps.set("FunctionName", ref(id));
        copyRenamed(properties, "RevisionDescription", revisionProps, "Description");
        copyIfPresent(properties, "KmsKeyArn", revisionProps);
        configureWebRevision(id, properties, revisionProps, roleArn);

        ObjectNode endpoint = passthroughAttributes(source).put("Type", "AWS::Lambda::WebFunctionEndpoint");
        endpoint.putArray("DependsOn").add(id).add(revisionId);
        resources.set(endpointId, endpoint);
        ObjectNode endpointProps = endpoint.putObject("Properties");
        endpointProps.set("FunctionName", ref(id));
        endpointProps.put("EndpointName", "prod");
        endpointProps.put("EndpointType", "HomeRegion");
        for (String key : List.of("EndpointName", "EndpointType", "AuthType", "ScalingConfig", "ThrottleConfig")) {
            copyIfPresent(properties, key, endpointProps);
        }
        copyRenamed(properties, "EndpointDescription", endpointProps, "Description");
        copyRenamed(properties, "ReplicaRegions", endpointProps, "Regions");
        ArrayNode weights = endpointProps.putArray("RevisionWeights");
        if (isTruthy(properties.path("RevisionWeights"))) {
            properties.path("RevisionWeights").properties().forEach(entry ->
                    weights.addObject().put("RevisionId", entry.getKey()).set("Weight", entry.getValue()));
        } else {
            weights.addObject().put("Weight", 100).set("RevisionId", getAtt(revisionId, "RevisionId"));
        }
    }

    /** AutoDeploymentMode never reaches CloudFormation, so the transform is the only place that can refuse a bad value. */
    private static void validateWebRouting(String id, JsonNode properties, JsonNode resolved) {
        JsonNode givenMode = resolved.path("AutoDeploymentMode");
        String mode = isTruthy(givenMode) ? pythonRepr(givenMode) : "LatestRevision";
        String allowedModes = pythonRepr(WEB_AUTO_DEPLOYMENT_MODES);
        if (isIntrinsicObject(givenMode)) {
            throw invalidResource(id, "'AutoDeploymentMode' must resolve to one of " + allowedModes + " at transform time; "
                    + "unresolved intrinsic functions are not supported because it is not passed through to CloudFormation.");
        }
        if (!WEB_AUTO_DEPLOYMENT_MODES.contains(mode)) {
            throw invalidResource(id, "'AutoDeploymentMode' must be one of " + allowedModes + ", got '" + mode + "'.");
        }
        JsonNode weights = properties.path("RevisionWeights");
        String endpointType = JsonNodes.asText(resolved.path("EndpointType"), "HomeRegion");
        boolean regional = "MultiRegion".equals(endpointType) || "PerRegion".equals(endpointType);
        boolean latestRevision = "LatestRevision".equals(mode);
        if (latestRevision && isTruthy(weights)) {
            throw invalidResource(id, "'RevisionWeights' cannot be specified when 'AutoDeploymentMode' is 'LatestRevision'.");
        }
        if (latestRevision && regional) {
            throw invalidResource(id, "'AutoDeploymentMode' must be 'Disabled' when 'EndpointType' is '" + endpointType + "'.");
        }
        if (!latestRevision && !regional && !isTruthy(weights)) {
            throw invalidResource(id, "'RevisionWeights' must be specified when 'AutoDeploymentMode' is 'Disabled'. Set "
                    + "'AutoDeploymentMode' to 'LatestRevision' to route all traffic to the latest revision.");
        }
        if (isIntrinsicObject(weights)) {
            throw invalidResource(id, "'RevisionWeights' does not support top-level intrinsic functions; provide a map of "
                    + "revision IDs to weights (e.g., {\"rev-id\": 100}). Intrinsic functions may be used for individual "
                    + "weight values.");
        }
    }

    private void configureWebRevision(String id, JsonNode properties, ObjectNode revisionProps, JsonNode roleArn) {
        ObjectNode build = revisionProps.putObject("BuildConfig");
        JsonNode uri = properties.path("CodeUri");
        if (properties.hasNonNull("InlineCode")) {
            throw invalidResource(id, isPropertyPresent(uri) ? "Only one of 'InlineCode' or 'CodeUri' can be set."
                    : "'InlineCode' is not yet supported for 'AWS::Serverless::WebFunction'. Please use 'CodeUri' instead.");
        }
        ObjectNode code = samUriToS3Location(uri);
        if (code == null) {
            if (!isPropertyPresent(uri)) {
                throw invalidResource(id, "Either 'InlineCode' or 'CodeUri' must be set.");
            }
            throw invalidResource(id, uri.isString()
                    ? "'CodeUri' is not a valid S3 Uri of the form 's3://bucket/key' with optional versionId query parameter."
                    : "'CodeUri' requires Bucket and Key properties to be specified.");
        }
        if (code.has("Version")) {
            code.set("VersionId", code.remove("Version"));
        }
        build.putObject("CodeConfig").set("S3Object", code);
        copyIfPresent(properties, "Runtime", build.putObject("RuntimeConfig"));
        ObjectNode service = revisionProps.putObject("ServiceConfig");
        service.set("ExecutionRoleArn", roleArn);
        service.put("TimeoutSeconds", 30);
        copyRenamed(properties, "Timeout", service, "TimeoutSeconds");
        copyIfPresent(properties, "MaxConcurrencyPerEnvironment", service);
        copyIfPresent(properties, "EgressNetworkConnectorArn", service);
        if (properties.hasNonNull("LoggingConfig")) {
            copyIfPresent(properties, "LoggingConfig", service.putObject("TelemetryConfig"));
        }
        if (isIntrinsicObject(properties.path("EnvironmentVariables"))) {
            if (isTruthy(properties.path("EntryPoint"))) {
                throw invalidResource(id, "'EntryPoint' cannot be used when 'EnvironmentVariables' is an intrinsic function.");
            }
            copyIfPresent(properties, "EnvironmentVariables", service);
        } else if (properties.hasNonNull("EnvironmentVariables") || properties.hasNonNull("EntryPoint")) {
            ObjectNode env = service.putObject("EnvironmentVariables");
            properties.path("EnvironmentVariables").properties().forEach(entry -> {
                JsonNode value = entry.getValue();
                env.set(entry.getKey(), value.isNumber() || value.isBoolean() ? StringNode.valueOf(JsonNodes.asText(value)) : value);
            });
            // aws-sam-translator 1.118.0 writes the Node.js variable for every runtime.
            copyRenamed(properties, "EntryPoint", env, "AWS_LAMBDA_NODEJS_ENTRYPOINT");
        }
    }

    private JsonNode webFunctionName(String id) {
        // SAM reserves nine characters for the separator and the first segment of the stack UUID.
        JsonNode stackUuid = objectMapper.valueToTree(Map.of("Fn::Select", List.of(2,
                Map.of("Fn::Split", List.of("/", ref("AWS::StackId"))))));
        JsonNode suffix = objectMapper.valueToTree(Map.of("Fn::Select", List.of(0,
                Map.of("Fn::Split", List.of("-", stackUuid)))));
        String prefix = id.substring(0, Math.min(55, id.length()));
        return objectMapper.valueToTree(Map.of("Fn::Join", List.of("-", List.of(prefix, suffix))));
    }

    private ObjectNode createLambdaFunction(String logicalId, SamFunctionRole role, JsonNode properties,
                                            JsonNode template, Map<String, String> parameterValues) {
        ObjectNode lambdaDef = objectMapper.createObjectNode();
        lambdaDef.put("Type", "AWS::Lambda::Function");

        ObjectNode lambdaProps = objectMapper.createObjectNode();

        copyIfPresent(properties, "FunctionName", lambdaProps);
        copyIfPresent(properties, "PackageType", lambdaProps);
        copyIfPresent(properties, "Handler", lambdaProps);
        copyIfPresent(properties, "Runtime", lambdaProps);
        copyIfPresent(properties, "Description", lambdaProps);
        copyIfPresent(properties, "ImageConfig", lambdaProps);

        ObjectNode code = buildLambdaCode(logicalId, properties, template, parameterValues);
        if (!"Image".equals(JsonNodes.asText(properties.path("PackageType"), ""))) {
            copyIfPresent(properties, "SourceKMSKeyArn", code);
        }
        lambdaProps.set("Code", code);

        lambdaProps.set("Role", role.arn());

        copyIfPresent(properties, "Timeout", lambdaProps);
        copyIfPresent(properties, "MemorySize", lambdaProps);
        copyIfPresent(properties, "Environment", lambdaProps);
        copyIfPresent(properties, "Layers", lambdaProps);
        lambdaProps.set("Tags", functionTags(objectMapper, logicalId, properties.path("Tags")));
        copyIfPresent(properties, "Architectures", lambdaProps);
        copyIfPresent(properties, "ReservedConcurrentExecutions", lambdaProps);
        copyIfPresent(properties, "EphemeralStorage", lambdaProps);
        copyIfPresent(properties, "VpcConfig", lambdaProps);
        copyIfPresent(properties, "FileSystemConfigs", lambdaProps);
        copyIfPresent(properties, "LoggingConfig", lambdaProps);
        copyIfPresent(properties, "DurableConfig", lambdaProps);
        for (String property : List.of("KmsKeyArn", "CodeSigningConfigArn", "SnapStart", "RuntimeManagementConfig",
                "RecursiveLoop", "RuntimeConfig", "TenancyConfig", "AcceleratorConfig", "FunctionScalingConfig",
                "PublishToLatestPublished")) {
            copyRenamed(properties, property, lambdaProps, property);
        }
        JsonNode capacity = properties.path("CapacityProviderConfig");
        if (isTruthy(capacity)) {
            ObjectNode instances = lambdaProps.putObject("CapacityProviderConfig")
                    .putObject("LambdaManagedInstancesCapacityProviderConfig");
            copyRenamed(capacity, "Arn", instances, "CapacityProviderArn");
            copyIfPresent(capacity, "PerExecutionEnvironmentMaxConcurrency", instances);
            copyIfPresent(capacity, "ExecutionEnvironmentMemoryGiBPerVCpu", instances);
        }
        role.deadLetterArn().ifPresent(target ->
                lambdaProps.putObject("DeadLetterConfig").set("TargetArn", target.deepCopy()));
        if (SamFunctionRole.traces(properties, node -> resolveParameterRefs(node, template, parameterValues))) {
            lambdaProps.putObject("TracingConfig").set("Mode", properties.get("Tracing").deepCopy());
        }

        lambdaDef.set("Properties", lambdaProps);
        return lambdaDef;
    }

    private ObjectNode buildLambdaCode(String logicalId, JsonNode properties, JsonNode template,
                                       Map<String, String> parameterValues) {
        ObjectNode code = objectMapper.createObjectNode();

        JsonNode inlineCode = properties.path("InlineCode");
        if (!inlineCode.isMissingNode()) {
            code.set("ZipFile", inlineCode.deepCopy());
            return code;
        }

        JsonNode codeUri = properties.path("CodeUri");
        JsonNode resolvedUri = resolveParameterRefs(codeUri, template, parameterValues);
        if (resolvedUri.isString() && !JsonNodes.asText(resolvedUri).startsWith("s3://")) {
            code.put("ZipFile", "// SAM local code: " + JsonNodes.asText(resolvedUri));
            return code;
        }
        if (codeUri.isString() || codeUri.isObject()) {
            return s3Location(logicalId, "CodeUri", codeUri, resolvedUri);
        }

        JsonNode imageUri = properties.path("ImageUri");
        if (!imageUri.isMissingNode()) {
            code.set("ImageUri", imageUri.deepCopy());
            return code;
        }

        code.put("ZipFile", "// No code specified");
        return code;
    }

    private String expandServerlessApi(String logicalId, JsonNode source, String stageLogicalId,
                                       SamRestApiEvents events, List<SamRestApiEvents.Route> routes,
                                       JsonNode properties, ObjectNode resources,
                                       UnaryOperator<JsonNode> parameters,
                                       Map<String, List<String>> stageDependencies) {
        resources.remove(logicalId);

        ObjectNode apiDef = objectMapper.createObjectNode();
        apiDef.put("Type", "AWS::ApiGateway::RestApi");
        ObjectNode apiProps = objectMapper.createObjectNode();

        JsonNode name = properties.path("Name");
        if (!name.isMissingNode()) {
            apiProps.set("Name", name.deepCopy());
        } else {
            apiProps.put("Name", logicalId);
        }
        copyIfPresent(properties, "Description", apiProps);

        // Preserve the inline OpenAPI document so the REST API provisioner can materialize the
        // resources and methods declared by SAM DefinitionBody. An Api declaring neither
        // DefinitionBody nor DefinitionUri is also accepted: measured against real AWS,
        // us-east-1, create-change-set, it synthesizes a Body of {"swagger": "2.0", "info": {
        // "version": "1.0", "title": {"Ref": "AWS::StackName"}}, "paths": {}}, while floci emits
        // no Body and no BodyS3Location for such an API without events and Auth. No method is
        // reachable either way, even though the stored Body differs.
        applyDefinitionSource(logicalId, properties, apiProps);
        JsonNode stageName = properties.path("StageName");
        JsonNode policyStage = stageName.isMissingNode() ? StringNode.valueOf("Prod") : stageName;
        SamRestApiAuth auth = new SamRestApiAuth(objectMapper, properties.path("Auth"), parameters);
        events.apply(logicalId, properties, apiProps,
                routes.stream().filter(route -> logicalId.equals(route.apiId())).toList(), auth, policyStage);
        SamRestApiDocument document = new SamRestApiDocument(objectMapper, logicalId, apiProps.path("Body"),
                parameters);
        // Before Auth, which guards the OPTIONS operations as well unless it is told not to.
        document.addCors(properties.path("Cors"));
        auth.apply(apiProps.path("Body"), policyStage);
        document.addGatewayResponses(properties.path("GatewayResponses"));
        document.addModels(properties.path("Models"));
        auth.functionsToPermit().forEach((authorizer, functionArn) -> passThrough(source, addInvokePermission(
                logicalId + sanitize(authorizer) + "AuthorizerPermission", functionArn,
                SamPolicies.apiPermission("ApiGenerator._get_permission", ref(logicalId)), resources)));
        applyRestApiSettings(logicalId, properties, apiProps);

        apiDef.set("Properties", apiProps);
        resources.set(logicalId, apiDef);

        String deploymentLogicalId = logicalId + "Deployment";
        ObjectNode deployDef = objectMapper.createObjectNode();
        deployDef.put("Type", "AWS::ApiGateway::Deployment");
        ObjectNode deployProps = objectMapper.createObjectNode();
        ObjectNode restApiRef = objectMapper.createObjectNode();
        restApiRef.put("Ref", logicalId);
        deployProps.set("RestApiId", restApiRef);
        deployDef.set("Properties", deployProps);
        ArrayNode deployDeps = objectMapper.createArrayNode();
        deployDeps.add(logicalId);
        deployDef.set("DependsOn", deployDeps);
        passThrough(source, deployDef);
        resources.set(deploymentLogicalId, deployDef);

        ObjectNode stageDef = objectMapper.createObjectNode();
        stageDef.put("Type", ApiGatewayRestApiCfnProvisioner.STAGE);
        ObjectNode stageProps = objectMapper.createObjectNode();
        stageProps.set("RestApiId", restApiRef.deepCopy());
        ObjectNode deployRef = objectMapper.createObjectNode();
        deployRef.put("Ref", deploymentLogicalId);
        stageProps.set("DeploymentId", deployRef);

        if (!stageName.isMissingNode()) {
            stageProps.set("StageName", stageName.deepCopy());
        } else {
            stageProps.put("StageName", "Prod");
        }
        String namedStage = stageName.isMissingNode() ? "Prod" : stageName.isString() ? stageName.asString() : null;
        if (namedStage != null && ALPHANUMERIC.matcher(namedStage).matches()) {
            // Keep the deployed stage's identity while accepting the name SAM templates use in DependsOn.
            String samStageId = logicalId + namedStage + "Stage";
            stageDependencies.computeIfAbsent(samStageId, ignored -> new ArrayList<>()).add(stageLogicalId);
        }

        // The stage settings an Api declares belong to the stage SAM makes of it, as SAM puts them there.
        for (String field : List.of("AccessLogSetting", "CacheClusterEnabled", "CacheClusterSize", "CanarySetting",
                "MethodSettings", "TracingEnabled", "Variables")) {
            copyIfPresent(properties, field, stageProps);
        }
        if (properties.hasNonNull("Tags")) {
            stageProps.set("Tags", tagList(objectMapper, properties.path("Tags")));
        }
        stageDef.set("Properties", stageProps);
        ArrayNode stageDeps = objectMapper.createArrayNode();
        stageDeps.add(deploymentLogicalId);
        stageDef.set("DependsOn", stageDeps);
        passThrough(source, stageDef);
        resources.set(stageLogicalId, stageDef);
        return stageLogicalId;
    }

    /** SAM takes a media type with {@code ~1} for its slash, also inside an intrinsic function. */
    private JsonNode mediaTypes(JsonNode declared) {
        if (declared.isString()) {
            return StringNode.valueOf(JsonNodes.asText(declared).replace("~1", "/"));
        }
        if (declared.isArray()) {
            ArrayNode types = objectMapper.createArrayNode();
            declared.forEach(type -> types.add(mediaTypes(type)));
            return types;
        }
        if (declared.isObject()) {
            ObjectNode types = objectMapper.createObjectNode();
            declared.properties().forEach(entry -> types.set(entry.getKey(), mediaTypes(entry.getValue())));
            return types;
        }
        return declared.deepCopy();
    }

    /** The settings of the API besides its definition, as {@code AWS::ApiGateway::RestApi} takes them. */
    private void applyRestApiSettings(String logicalId, JsonNode properties, ObjectNode apiProps) {
        if (isTruthy(properties.path("BinaryMediaTypes"))) {
            apiProps.set("BinaryMediaTypes", mediaTypes(properties.path("BinaryMediaTypes")));
        }
        for (String field : List.of("ApiKeySourceType", "DisableExecuteApiEndpoint",
                "EndpointAccessMode", "FailOnWarnings", "MinimumCompressionSize", "Mode", "Policy", "SecurityPolicy")) {
            copyIfPresent(properties, field, apiProps);
        }
        if (apiProps.has("DisableExecuteApiEndpoint") && apiProps.has("BodyS3Location")) {
            throw invalidResource(logicalId, "DisableExecuteApiEndpoint works only within 'DefinitionBody' property.");
        }
        JsonNode endpoint = properties.path("EndpointConfiguration");
        if (isTruthy(endpoint)) {
            apiProps.set("EndpointConfiguration", restApiEndpoint(logicalId, endpoint));
        }
        JsonNode propagate = properties.path("PropagateTags");
        if (isTruthy(properties.path("Tags")) && propagate.isBoolean() && propagate.booleanValue()) {
            apiProps.set("Tags", tagList(objectMapper, properties.path("Tags")));
        }
    }

    /** SAM takes the endpoint type alone, or with settings that it names a little differently. */
    private ObjectNode restApiEndpoint(String logicalId, JsonNode endpoint) {
        ObjectNode configuration = objectMapper.createObjectNode();
        if (!endpoint.isObject() || isIntrinsicObject(endpoint)) {
            configuration.putArray("Types").add(endpoint.deepCopy());
            return configuration;
        }
        if (endpoint.has("VPCEndpointIds") && endpoint.has("VpcEndpointIds")) {
            throw invalidResource(logicalId, "'VPCEndpointIds' and 'VpcEndpointIds' cannot be used together in "
                    + "EndpointConfiguration.");
        }
        if (isTruthy(endpoint.path("Type"))) {
            configuration.putArray("Types").add(endpoint.path("Type").deepCopy());
        }
        copyRenamed(endpoint, "VPCEndpointIds", configuration, "VpcEndpointIds");
        copyIfPresent(endpoint, "VpcEndpointIds", configuration);
        copyIfPresent(endpoint, "IpAddressType", configuration);
        return configuration;
    }

    /**
     * Expands {@code AWS::Serverless::StateMachine} into {@code AWS::StepFunctions::StateMachine}.
     * Every mapped value is copied as a node, never read with {@code asText()}: {@code RoleArn}
     * and {@code StateMachineName} are commonly intrinsics ({@code Fn::GetAtt}, {@code Fn::Sub})
     * in the templates SAM itself produces, and {@code JsonNode.asText()} on an object node
     * silently returns {@code ""}, dropping the intrinsic instead of failing loudly.
     *
     * <p>Every sibling key of {@code Type} and {@code Properties} on the SAM resource node (for
     * example {@code Metadata}, {@code DependsOn}, {@code Condition}, {@code DeletionPolicy},
     * {@code UpdateReplacePolicy}) is carried onto the emitted native resource, the way
     * CloudFormation itself carries a transformed resource's own attributes through.
     */
    private void expandServerlessStateMachine(String logicalId, JsonNode samResource, ObjectNode resources,
                                              SamStateMachine machine) {
        resources.remove(logicalId);
        JsonNode properties = samResource.path("Properties");

        JsonNode definition = properties.path("Definition");
        JsonNode definitionUri = properties.path("DefinitionUri");
        boolean hasDefinition = isPropertyPresent(definition);
        boolean hasDefinitionUri = isPropertyPresent(definitionUri);
        rejectBothDefinitionSources(logicalId, "Definition", "DefinitionUri", hasDefinition && hasDefinitionUri);
        if (!hasDefinition && !hasDefinitionUri) {
            throw new AwsException("ValidationError",
                    "Resource with id [" + logicalId + "] is invalid. Either 'Definition' or "
                            + "'DefinitionUri' property must be specified.", 400);
        }

        ObjectNode stateMachineDef = objectMapper.createObjectNode();
        stateMachineDef.put("Type", "AWS::StepFunctions::StateMachine");
        copyResourceLevelAttributes(samResource, stateMachineDef);
        ObjectNode smProps = objectMapper.createObjectNode();

        copyRenamed(properties, "Name", smProps, "StateMachineName");
        copyRenamed(properties, "Type", smProps, "StateMachineType");
        copyRenamed(properties, "Logging", smProps, "LoggingConfiguration");
        copyRenamed(properties, "Tracing", smProps, "TracingConfiguration");
        copyIfPresent(properties, "DefinitionSubstitutions", smProps);
        if (hasDefinition) {
            smProps.set("Definition", definition.deepCopy());
        } else {
            resolveDefinitionUriOrThrow(definitionUri, "DefinitionS3Location", logicalId, smProps);
        }

        ArrayNode tags = samTagsToCfnTags(properties.path("Tags"));
        smProps.set("Tags", tags);
        smProps.set("RoleArn", machine.role(tags));

        stateMachineDef.set("Properties", smProps);
        resources.set(logicalId, stateMachineDef);
    }

    /**
     * Copies every sibling key of {@code Type} and {@code Properties} from {@code source} onto
     * {@code target}, the way CloudFormation carries a resource's {@code Metadata},
     * {@code DependsOn}, {@code Condition}, {@code DeletionPolicy} and
     * {@code UpdateReplacePolicy} through a transform unchanged.
     */
    private void copyResourceLevelAttributes(JsonNode source, ObjectNode target) {
        Iterator<Map.Entry<String, JsonNode>> fields = source.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            String key = field.getKey();
            if ("Type".equals(key) || "Properties".equals(key)) {
                continue;
            }
            target.set(key, field.getValue().deepCopy());
        }
    }

    /**
     * Converts SAM's string-to-string {@code Tags} map into the {@code {Key, Value}} list
     * {@code AWS::StepFunctions::StateMachine} reads (see {@code parseCfnTags} in
     * {@code StepFunctionsCfnProvisioner}, which returns an empty set for anything that is
     * not an array; a verbatim map copy would silently tag nothing). Emitted unconditionally,
     * even for an absent or empty {@code Tags} map: measured against real AWS, us-east-1, a
     * change set's Processed template for a state machine with no source {@code Tags} declared
     * still carried exactly {@code [{"Key": "stateMachine:createdBy", "Value": "SAM"}]}, so real
     * SAM adds this tag regardless of what the template declares.
     *
     * <p>A tag value keeps its own JSON type (number, intrinsic) in this expanded template. The
     * native provisioner's {@code parseCfnTags} still reads every value with {@code asText("")}
     * once it applies the tags to the state machine, so the type is preserved only up to the
     * expanded template, not into the deployed resource.
     */
    private ArrayNode samTagsToCfnTags(JsonNode tagsMap) {
        ArrayNode tags = objectMapper.createArrayNode();
        ObjectNode samTag = objectMapper.createObjectNode();
        samTag.put("Key", "stateMachine:createdBy");
        samTag.put("Value", "SAM");
        tags.add(samTag);
        tags.addAll(tagList(objectMapper, tagsMap));
        return tags;
    }

    /** The tags of a function and its generated role, or of an application: SAM's own and the template's. */
    static JsonNode functionTags(ObjectMapper mapper, String functionId, JsonNode declared) {
        if (isIntrinsicObject(declared)) {
            return declared.deepCopy();
        }
        String reserved = "lambda:createdBy";
        if (declared.has(reserved)) {
            throw invalidResource(functionId, reserved + " is a reserved Tag key name and cannot be set on your "
                    + "resource. Please change the tag key in the input.");
        }
        ArrayNode tags = mapper.createArrayNode();
        tags.addObject().put("Key", reserved).put("Value", "SAM");
        return tags.addAll(tagList(mapper, declared));
    }

    /** Gives the roles, queues and topics that a function or state machine generated its tags where they have none. */
    private void propagateTags(JsonNode tags, Set<String> others, ObjectNode resources) {
        resources.properties().forEach(resource -> {
            String type = JsonNodes.asText(resource.getValue().path("Type"), "");
            if (!others.contains(resource.getKey()) && isTruthy(tags)
                    && Set.of("AWS::IAM::Role", "AWS::SQS::Queue", "AWS::SNS::Topic").contains(type)) {
                ((ObjectNode) resource.getValue()).withObjectProperty("Properties")
                        .putIfAbsent("Tags", isIntrinsicObject(tags) ? tags.deepCopy() : tagList(objectMapper, tags));
            }
        });
    }

    /** SAM's map of tags as the list of keys and values that CloudFormation's own types take. */
    static ArrayNode tagList(ObjectMapper mapper, JsonNode tagsMap) {
        ArrayNode tags = mapper.createArrayNode();
        tagsMap.properties().forEach(entry ->
                tags.addObject().put("Key", entry.getKey()).set("Value", entry.getValue().deepCopy()));
        return tags;
    }

    /** Copies {@code source.<field>} to {@code target.<targetField>} when present and non-null. */
    private void copyRenamed(JsonNode source, String field, ObjectNode target, String targetField) {
        JsonNode value = source.path(field);
        if (isPropertyPresent(value)) {
            target.set(targetField, value.deepCopy());
        }
    }

    /** True when {@code value} is neither an absent property nor an explicit JSON null. */
    private boolean isPropertyPresent(JsonNode value) {
        return !value.isMissingNode() && !value.isNull();
    }

    /**
     * Resolves a resource's {@code Body} or {@code BodyS3Location} from its {@code DefinitionBody}
     * or {@code DefinitionUri} properties and sets it on {@code apiProps}, rejecting a resource
     * that declares both. Shared by {@link #expandServerlessApi} ({@code AWS::ApiGateway::RestApi}'s
     * {@code Body}/{@code BodyS3Location}) and {@link #expandServerlessHttpApi}
     * ({@code AWS::ApiGatewayV2::Api}'s {@code Body}/{@code BodyS3Location}): both resource types
     * accept the identical {@code DefinitionBody}/{@code DefinitionUri} shape and the identical
     * mutual-exclusion rule.
     */
    private void applyDefinitionSource(String logicalId, JsonNode properties, ObjectNode apiProps) {
        JsonNode definitionBody = properties.path("DefinitionBody");
        JsonNode definitionUri = properties.path("DefinitionUri");
        boolean hasDefinitionBody = isPropertyPresent(definitionBody);
        boolean hasDefinitionUri = isPropertyPresent(definitionUri);
        rejectBothDefinitionSources(logicalId, "DefinitionUri", "DefinitionBody", hasDefinitionUri && hasDefinitionBody);

        if (hasDefinitionBody) {
            apiProps.set("Body", definitionBody.deepCopy());
        } else if (hasDefinitionUri) {
            resolveDefinitionUriOrThrow(definitionUri, "BodyS3Location", logicalId, apiProps);
        }
    }

    /**
     * Rejects a resource that declares both of a pair of mutually exclusive definition-source
     * properties, with AWS's own two-property wording. Shared by {@link #expandServerlessStateMachine}
     * (for {@code Definition}/{@code DefinitionUri}) and {@link #applyDefinitionSource} (for
     * {@code DefinitionUri}/{@code DefinitionBody}, itself shared by the
     * {@code AWS::Serverless::Api} and {@code AWS::Serverless::HttpApi} arms): measured against
     * real AWS, us-east-1, {@code create-change-set}, both resource types are rejected before a
     * single resource is provisioned, and each names its two properties in its own order,
     * {@code firstPropertyName} before {@code secondPropertyName}.
     */
    private void rejectBothDefinitionSources(String logicalId, String firstPropertyName,
                                             String secondPropertyName, boolean bothDeclared) {
        if (bothDeclared) {
            throw new AwsException("ValidationError",
                    "Resource with id [" + logicalId + "] is invalid. Specify either '" + firstPropertyName
                            + "' or '" + secondPropertyName + "' property and not both.", 400);
        }
    }

    /**
     * Splits a SAM {@code *Uri} property into the literal {@code {Bucket, Key}} (or
     * {@code {Bucket, Key, Version}}) shape the native ApiGatewayV2 {@code BodyS3Location} and
     * Step Functions {@code DefinitionS3Location} properties both accept. Accepts a textual
     * {@code s3://bucket/key} URI, optionally suffixed with {@code ?versionId=<id>}, or an object
     * form carrying non-null {@code Bucket} and {@code Key} values. Shared by
     * {@link #applyDefinitionSource} (for {@code DefinitionUri} to {@code BodyS3Location}, itself
     * shared by the {@code AWS::Serverless::Api} and {@code AWS::Serverless::HttpApi} arms) and
     * {@link #expandServerlessStateMachine} (for {@code DefinitionUri} to
     * {@code DefinitionS3Location}); {@link #resolveDefinitionUriOrThrow} is every caller's single
     * entry point, so this predicate for "an S3 location is a literal Bucket and a literal Key"
     * lives here once.
     *
     * <p>Returns {@code null} whenever the value cannot be resolved to a literal Bucket and Key:
     * an absent or null property; a textual value that is not a valid {@code s3://bucket/key}
     * URI (a local path or an {@code s3://} value with no key); an object missing {@code Bucket}
     * or {@code Key}, or carrying either as an explicit JSON null (YAML's {@code Key:} with no
     * value parses this way); or a value of any other JSON type (array, number, boolean). An
     * object whose {@code Bucket}/{@code Key} is itself an unresolved intrinsic (for example
     * {@code Ref} or {@code Fn::Sub}) is not distinguished from one carrying a literal value
     * here: {@link #resolveDefinitionUriOrThrow} only calls this method for the top-level
     * {@code DefinitionUri} node, and an intrinsic at that level (rather than nested inside
     * {@code Bucket}/{@code Key}) is the shape measured against real AWS and rejected.
     */
    private ObjectNode samUriToS3Location(JsonNode definitionUri) {
        if (definitionUri.isString()) {
            Matcher matcher = S3_DEFINITION_URI.matcher(JsonNodes.asText(definitionUri));
            if (!matcher.matches()) {
                return null;
            }
            ObjectNode location = objectMapper.createObjectNode();
            location.put("Bucket", matcher.group("bucket"));
            location.put("Key", matcher.group("key"));
            String version = matcher.group("version");
            if (version != null) {
                location.put("Version", version);
            }
            return location;
        }
        if (definitionUri.isObject()) {
            ObjectNode location = objectMapper.createObjectNode();
            copyIfPresent(definitionUri, "Bucket", location);
            copyIfPresent(definitionUri, "Key", location);
            copyIfPresent(definitionUri, "Version", location);
            return location.has("Bucket") && location.has("Key") ? location : null;
        }
        return null;
    }

    /**
     * Resolves {@code definitionUri} to a literal Bucket/Key location and sets it on
     * {@code target.<propertyName>}, or throws when it cannot be resolved. Shared by
     * {@code AWS::Serverless::StateMachine} and {@link #applyDefinitionSource} (itself shared by
     * the {@code AWS::Serverless::Api} and {@code AWS::Serverless::HttpApi} arms): real AWS
     * (measured against us-east-1 via {@code create-change-set}) rejects every unresolvable
     * {@code DefinitionUri} shape with the same wording on both resource types, before
     * CloudFormation ever sees the resource, so both fail the SAM transform itself rather than
     * reaching provisioning with no usable definition.
     *
     * <p>Both callers check {@code definitionUri} for presence before calling this method:
     * {@link #expandServerlessStateMachine} only reaches this call once it has rejected the
     * "neither Definition nor DefinitionUri" and "both" shapes, and {@link #applyDefinitionSource}
     * only reaches it once it knows {@code DefinitionBody} is absent and {@code DefinitionUri} is
     * present. {@code definitionUri} here is therefore always present and non-null.
     */
    private void resolveDefinitionUriOrThrow(JsonNode definitionUri, String propertyName, String logicalId,
                                             ObjectNode target) {
        ObjectNode s3Location = samUriToS3Location(definitionUri);
        if (s3Location != null) {
            target.set(propertyName, s3Location);
            return;
        }
        String reason;
        if (definitionUri.isString()) {
            reason = "'DefinitionUri' is not a valid S3 Uri of the form 's3://bucket/key' "
                    + "with optional versionId query parameter.";
        } else if (definitionUri.isObject()) {
            reason = "'DefinitionUri' requires Bucket and Key properties to be specified.";
        } else {
            reason = "Type of property 'DefinitionUri' is invalid.";
        }
        throw invalidResource(logicalId, reason);
    }

    /** Copies {@code source.<field>} to {@code target.<field>} when present and non-null. */
    private void copyIfPresent(JsonNode source, String field, ObjectNode target) {
        copyRenamed(source, field, target, field);
    }
}
