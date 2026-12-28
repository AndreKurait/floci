package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * CloudFormation provisioning for {@code AWS::Lambda::EventSourceMapping}. Another event source or starting position
 * makes another mapping. The {@code engine} row in {@code replacement-policy.tsv} has the old one deleted once the
 * stack update commits, or kept when it fails.
 */
@ApplicationScoped
public class LambdaEventSourceMappingCfnProvisioner extends UntaggedCfnLifecycle {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    // Options that update in place: omitting one from an UpdateStack template clears it.
    private static final List<String> CLEARABLE_OPTIONS = List.of(
            "MaximumBatchingWindowInSeconds", "MaximumRetryAttempts", "MaximumRecordAgeInSeconds",
            "BisectBatchOnFunctionError", "FilterCriteria", "DestinationConfig", "ScalingConfig", "MetricsConfig",
            "SourceAccessConfigurations");

    // Structures an update leaves as they are for a null, and removes or sets back to their defaults for an empty one.
    private static final List<String> EMPTIED_STRUCTURES =
            List.of("ProvisionedPollerConfig", "LoggingConfig", "DocumentDBEventSourceConfig");

    private static final List<String> KAFKA_CONFIGS =
            List.of("AmazonManagedKafkaEventSourceConfig", "SelfManagedKafkaEventSourceConfig");

    private final LambdaService lambdaService;
    private final CfnOperationCaller operationCaller;

    @Inject
    public LambdaEventSourceMappingCfnProvisioner(LambdaService lambdaService, CfnOperationCaller operationCaller) {
        this.lambdaService = lambdaService;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::Lambda::EventSourceMapping");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (!"AWS::Lambda::EventSourceMapping".equals(r.getResourceType())) {
            throw new IllegalStateException(
                    "LambdaEventSourceMappingCfnProvisioner cannot handle " + r.getResourceType());
        }
        begin(r, ctx);

        Map<String, Object> req = new HashMap<>();
        String functionName = ctx.resolveOptional(props, "FunctionName");
        if (functionName == null || functionName.isBlank()) {
            throw new AwsException("ValidationError",
                    "Property FunctionName is required for AWS::Lambda::EventSourceMapping", 400);
        }
        req.put("FunctionName", functionName);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");

        String eventSourceArn = ctx.resolveOptional(props, "EventSourceArn");
        if (eventSourceArn != null) {
            req.put("EventSourceArn", eventSourceArn);
        }

        String enabledStr = ctx.resolveOptional(props, "Enabled");
        if (enabledStr != null) {
            req.put("Enabled", Boolean.parseBoolean(enabledStr));
        }

        for (String name : List.of("BatchSize", "MaximumBatchingWindowInSeconds",
                "MaximumRetryAttempts", "MaximumRecordAgeInSeconds", "ParallelizationFactor",
                "TumblingWindowInSeconds")) {
            putInteger(req, props, ctx, name);
        }

        String bisect = ctx.resolveOptional(props, "BisectBatchOnFunctionError");
        if (bisect != null && !bisect.isEmpty()) {
            if (!"true".equalsIgnoreCase(bisect) && !"false".equalsIgnoreCase(bisect)) {
                throw new AwsException("ValidationError", "BisectBatchOnFunctionError must be a boolean", 400);
            }
            req.put("BisectBatchOnFunctionError", Boolean.parseBoolean(bisect));
        }

        for (String name : List.of("FilterCriteria", "DestinationConfig", "ScalingConfig", "MetricsConfig",
                "ProvisionedPollerConfig", "LoggingConfig", "AmazonManagedKafkaEventSourceConfig",
                "SelfManagedKafkaEventSourceConfig", "DocumentDBEventSourceConfig")) {
            if (props != null && props.has(name)) {
                JsonNode resolved = ctx.engine().resolveNode(props.get(name));
                if (resolved == null || resolved.isNull() || (resolved.isString() && resolved.stringValue(null).isEmpty())) {
                    continue;
                }
                if (!resolved.isObject()) {
                    throw new AwsException("ValidationError", name + " must be an object", 400);
                }
                req.put(name, MAPPER.convertValue(withoutNoValue(resolved), Map.class));
            }
        }
        coerceInteger(req, "ScalingConfig", "MaximumConcurrency");
        coerceInteger(req, "ProvisionedPollerConfig", "MinimumPollers");
        coerceInteger(req, "ProvisionedPollerConfig", "MaximumPollers");

        String kmsKeyArn = ctx.resolveOptional(props, "KmsKeyArn");
        if (kmsKeyArn != null && !kmsKeyArn.isEmpty()) {
            req.put("KMSKeyArn", kmsKeyArn);
        }

        String startingPosition = ctx.resolveOptional(props, "StartingPosition");
        if (startingPosition != null) {
            req.put("StartingPosition", startingPosition);
        }

        String startingPositionTimestamp = ctx.resolveOptional(props, "StartingPositionTimestamp");
        if (startingPositionTimestamp != null) {
            try {
                double timestamp = Double.parseDouble(startingPositionTimestamp);
                if (!Double.isFinite(timestamp)) {
                    throw new NumberFormatException("Non-finite timestamp");
                }
                req.put("StartingPositionTimestamp", timestamp);
            } catch (NumberFormatException e) {
                throw new AwsException("ValidationError",
                        "Value of property StartingPositionTimestamp must be a number.", 400);
            }
        }

        List<String> functionResponseTypes = ctx.resolveStringList(props, "FunctionResponseTypes");
        if (!functionResponseTypes.isEmpty()) {
            req.put("FunctionResponseTypes", functionResponseTypes);
        }

        if (props != null && props.has("SelfManagedEventSource")) {
            JsonNode resolvedSource = ctx.engine().resolveNode(props.get("SelfManagedEventSource"));
            if (resolvedSource != null && !resolvedSource.isNull()) {
                req.put("SelfManagedEventSource", selfManagedEventSource(resolvedSource));
            }
        }

        for (String name : List.of("Topics", "Queues")) {
            List<String> names = ctx.resolveStringList(props, name);
            if (!names.isEmpty()) {
                req.put(name, names);
            }
        }

        if (props != null && props.has("SourceAccessConfigurations") && !props.get("SourceAccessConfigurations").isNull()) {
            JsonNode resolvedAccess = ctx.engine().resolveNode(props.get("SourceAccessConfigurations"));
            if (resolvedAccess != null && !resolvedAccess.isNull()) {
                req.put("SourceAccessConfigurations", MAPPER.convertValue(resolvedAccess, List.class));
            }
        }

        String uuid = ctx.isUpdate() ? ctx.priorPhysicalId() : null;
        EventSourceMapping existing = uuid == null ? null : findExisting(uuid);
        if (uuid != null && (existing == null || readsDeclaredSource(existing, req))) {
            nameDropped(req, ctx);
            r.setPhysicalId(uuid);
            change(r, ctx, () -> {
                EventSourceMapping updated = existing != null && ctx.changesTagsAlone(r) ? existing
                        : lambdaService.updateEventSourceMapping(uuid, req, operationCaller.caller(ctx.region()));
                String esmArn = LambdaArnUtils.eventSourceMappingArn(updated.getRegion(), updated.getAccountId(), uuid);
                if (!ctx.leavesTags(r)) {
                    reconcileTags(esmArn, tags);
                }
                r.getAttributes().put("Id", uuid);
                r.getAttributes().put("EventSourceMappingArn", esmArn);
            });
        } else {
            if (!tags.isEmpty()) {
                req.put("Tags", tags);
            }
            ctx.requireCreate(r, props, existing != null);
            EventSourceMapping esm = lambdaService.createEventSourceMapping(ctx.region(), req,
                    operationCaller.caller(ctx.region()));
            String esmArn = LambdaArnUtils.eventSourceMappingArn(esm.getRegion(), esm.getAccountId(), esm.getUuid());
            r.setPhysicalId(esm.getUuid());
            r.getAttributes().put("Id", esm.getUuid());
            r.getAttributes().put("EventSourceMappingArn", esmArn);
        }
    }

    /**
     * Completes the request of an update of the mapping that stays: what the template no longer gives has to be named,
     * for UpdateEventSourceMapping leaves what a request does not name as it is.
     */
    private static void nameDropped(Map<String, Object> req, ProvisionContext ctx) {
        for (String name : CLEARABLE_OPTIONS) {
            req.putIfAbsent(name, null);
        }
        if (ctx.previouslyDeclared("KmsKeyArn")) {
            // An empty one takes the filter criteria off their key.
            req.putIfAbsent("KMSKeyArn", "");
        }
        if (ctx.previouslyDeclared("ParallelizationFactor")) {
            // Lambda leaves the factor as it is for a null, so a dropped one is set back to its default.
            req.putIfAbsent("ParallelizationFactor", 1);
        }
        if (ctx.previouslyDeclared("TumblingWindowInSeconds")) {
            // Likewise; 0 is no tumbling window.
            req.putIfAbsent("TumblingWindowInSeconds", 0);
        }
        for (String name : EMPTIED_STRUCTURES) {
            if (ctx.previouslyDeclared(name)) {
                req.putIfAbsent(name, Map.of());
            }
        }
        for (String name : KAFKA_CONFIGS) {
            if (ctx.previouslyDeclared(name)) {
                emptyDroppedSchemaRegistry(req, name);
            }
        }
        if (ctx.previouslyDeclared("BatchSize")) {
            // A null batch size keeps the current one, so a dropped one is set back to the default of the
            // source type: 10 for SQS and 100 for the others (CreateEventSourceMapping, BatchSize).
            req.putIfAbsent("BatchSize", LambdaService.defaultEventSourceBatchSize((String) req.get("EventSourceArn")));
        }
        if (ctx.previouslyDeclared("Enabled")) {
            // A dropped Enabled leaves the mapping as it was; its default is true (CreateEventSourceMapping).
            req.putIfAbsent("Enabled", true);
        }
    }

    /**
     * Whether the stored mapping reads the source the template describes, from the position it gives. These are the
     * create-only properties, so another one needs another mapping.
     */
    private static boolean readsDeclaredSource(EventSourceMapping existing, Map<String, Object> req) {
        Long position = req.get("StartingPositionTimestamp") instanceof Number seconds
                ? Math.round(seconds.doubleValue() * 1000.0) : null;
        return isSame(existing.getEventSourceArn(), (String) req.get("EventSourceArn"))
                && isSame(existing.getStartingPosition(), (String) req.get("StartingPosition"))
                && Objects.equals(existing.getStartingPositionTimestamp(), position)
                && Objects.equals(existing.getSelfManagedEventSource(), req.get("SelfManagedEventSource"));
    }

    private static boolean isSame(String existing, String requested) {
        return Objects.equals(existing == null || existing.isBlank() ? null : existing,
                requested == null || requested.isBlank() ? null : requested);
    }

    /**
     * Drives the mapping's tags to {@code desired}, as CloudFormation does on update: a key the template
     * drops is untagged, and a template with no {@code Tags} leaves the mapping untagged.
     */
    private void reconcileTags(String esmArn, Map<String, String> desired) {
        List<String> stale = ProvisionContext.staleTagKeys(lambdaService.listTags(esmArn), desired);
        if (!stale.isEmpty()) {
            lambdaService.untagResource(esmArn, stale);
        }
        if (!desired.isEmpty()) {
            lambdaService.tagResource(esmArn, desired);
        }
    }

    /**
     * Asks for the schema registry the template no longer gives to be removed. An update leaves a registry it does not
     * name as it is, and cannot change the consumer group or consumption mode, which stay when they are dropped.
     */
    private static void emptyDroppedSchemaRegistry(Map<String, Object> req, String name) {
        Map<Object, Object> config = new HashMap<>();
        if (req.get(name) instanceof Map<?, ?> given) {
            config.putAll(given);
        }
        config.putIfAbsent("SchemaRegistryConfig", Map.of());
        req.put(name, config);
    }

    /** The brokers under the name the API gives them, which a template may use in place of its own. */
    private static Map<String, Object> selfManagedEventSource(JsonNode resolved) {
        @SuppressWarnings("unchecked")
        Map<String, Object> source = MAPPER.convertValue(resolved, Map.class);
        if (source.get("Endpoints") instanceof Map<?, ?> endpoints && endpoints.get("KafkaBootstrapServers") != null) {
            source.put("Endpoints", Map.of("KAFKA_BOOTSTRAP_SERVERS", endpoints.get("KafkaBootstrapServers")));
        }
        return source;
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return lambdaService.getEventSourceMapping(physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        lambdaService.restoreEventSourceMapping(MAPPER.convertValue(held, EventSourceMapping.class),
                operationCaller.caller(region));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    private static void putInteger(Map<String, Object> req, JsonNode props, ProvisionContext ctx, String name) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isEmpty()) {
            return;
        }
        try {
            req.put(name, Integer.parseInt(value));
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError",
                    "Value of property " + name + " must be an integer.", 400);
        }
    }

    /** Turns the text a template may give an integer of a structure as into the number the API takes. */
    private static void coerceInteger(Map<String, Object> req, String name, String member) {
        if (!(req.get(name) instanceof Map<?, ?> structure) || !(structure.get(member) instanceof String value)) {
            return;
        }
        Map<Object, Object> coerced = new HashMap<>(structure);
        try {
            coerced.put(member, Integer.parseInt(value));
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError",
                    "Value of property " + name + "." + member + " must be an integer.", 400);
        }
        req.put(name, coerced);
    }

    /**
     * Drops the empty text a nested {@code AWS::NoValue} resolves to, as CloudFormation removes such
     * members. Returns null for an empty text node.
     */
    private static JsonNode withoutNoValue(JsonNode node) {
        if (node.isString() && node.stringValue(null).isEmpty()) {
            return null;
        }
        if (node.isObject()) {
            ObjectNode out = MAPPER.createObjectNode();
            node.properties().iterator().forEachRemaining(e -> {
                JsonNode value = withoutNoValue(e.getValue());
                if (value != null) {
                    out.set(e.getKey(), value);
                }
            });
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = MAPPER.createArrayNode();
            for (JsonNode item : node) {
                JsonNode value = withoutNoValue(item);
                if (value != null) {
                    out.add(value);
                }
            }
            return out;
        }
        return node;
    }

    private EventSourceMapping findExisting(String uuid) {
        try {
            return lambdaService.getEventSourceMapping(uuid);
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (!"AWS::Lambda::EventSourceMapping".equals(resourceType) || physicalId == null) {
            return;
        }
        CfnDeletes.safeDelete("event source mapping", physicalId,
                () -> lambdaService.deleteEventSourceMapping(physicalId), "ResourceNotFoundException");
    }
}
