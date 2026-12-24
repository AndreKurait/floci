package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.configservice.AwsConfigService;
import io.floci.aws.services.configservice.ConfigServiceJsonHandler;
import io.floci.aws.services.configservice.model.AggregationAuthorization;
import io.floci.aws.services.configservice.model.ConfigurationRecorder;
import io.floci.aws.services.configservice.model.DeliveryChannel;
import io.floci.aws.services.configservice.model.StoredQuery;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions what AWS Config records and collects; its rules are {@link ConfigCfnProvisioner}'s. */
@ApplicationScoped
public class ConfigServiceCfnProvisioner extends ApiCfnLifecycle {

    private static final String RECORDER = "AWS::Config::ConfigurationRecorder";
    private static final String CHANNEL = "AWS::Config::DeliveryChannel";
    private static final String AUTHORIZATION = "AWS::Config::AggregationAuthorization";
    private static final String AGGREGATOR = "AWS::Config::ConfigurationAggregator";
    private static final String CONFORMANCE_PACK = "AWS::Config::ConformancePack";
    private static final String REMEDIATION = "AWS::Config::RemediationConfiguration";
    private static final String STORED_QUERY = "AWS::Config::StoredQuery";
    private static final int NAME_MAX = 256;

    private final AwsConfigService config;
    private final ConfigServiceJsonHandler handler;

    @Inject
    public ConfigServiceCfnProvisioner(AwsConfigService config, ConfigServiceJsonHandler handler) {
        this.config = config;
        this.handler = handler;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(RECORDER, CHANNEL, AUTHORIZATION, AGGREGATOR, CONFORMANCE_PACK, REMEDIATION,
                STORED_QUERY);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case RECORDER -> recorder(r, values, creates, ctx);
            case CHANNEL -> channel(r, values, creates, ctx);
            case AUTHORIZATION -> authorization(r, values, tags, creates, ctx);
            case AGGREGATOR -> aggregator(r, values, tags, creates, ctx);
            case CONFORMANCE_PACK -> conformancePack(r, values, tags, creates, ctx);
            case REMEDIATION -> remediation(r, values, creates, ctx);
            case STORED_QUERY -> storedQuery(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void recorder(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode settings = lowerCamel(take(values, "Name", "RoleARN", "RecordingGroup", "RecordingMode"));
        if (creates) {
            String name = values.hasNonNull("Name") ? text(values, "Name") : "default";
            boolean starts = !Boolean.FALSE.equals(flag(values, "StartedOnCreate"));
            if (starts) {
                ctx.requireUpdateCall(r, "config:StartConfigurationRecorder",
                        MAPPER.createObjectNode().put("ConfigurationRecorderName", name));
            }
            createOnly(RECORDER, name, settings.put("name", name), region);
            r.setPhysicalId(name);
            if (starts) {
                config.startConfigurationRecorderWithChannel(region, name);
            }
        } else {
            change(r, null, Map.of(), ctx, () -> put(RECORDER, merged(r, settings, region), region));
        }
        r.getAttributes().put("ResourceARN", heldRecorder(r.getPhysicalId(), region).arn());
    }

    private void channel(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode settings = lowerCamel(take(values, "Name", "S3BucketName", "S3KeyPrefix", "S3KmsKeyArn",
                "SnsTopicARN", "ConfigSnapshotDeliveryProperties"));
        if (creates) {
            String name = name(text(values, "Name"), r, ctx);
            createOnly(CHANNEL, name, settings.put("name", name), region);
            r.setPhysicalId(name);
        } else {
            change(r, null, Map.of(), ctx, () -> put(CHANNEL, merged(r, settings, region), region));
        }
    }

    /** Makes the recorder or the delivery channel, of which a Region has one: another stack's is not written over. */
    private synchronized void createOnly(String type, String name, ObjectNode settings, String region) {
        List<String> held = RECORDER.equals(type)
                ? config.describeConfigurationRecorders(region, null, null).stream()
                        .map(ConfigurationRecorder::name).toList()
                : config.describeDeliveryChannels(region, null).stream().map(DeliveryChannel::name).toList();
        if (held.contains(name)) {
            throw CfnExceptions.alreadyExists(type, name);
        }
        if (!held.isEmpty()) {
            throw RECORDER.equals(type)
                    ? new AwsException("MaxNumberOfConfigurationRecordersExceededException",
                            "You have reached the limit of the number of configuration recorders you can create.", 400)
                    : new AwsException("MaxNumberOfDeliveryChannelsExceededException",
                            "You have reached the limit of the number of delivery channels you can create.", 400);
        }
        put(type, settings, region);
    }

    /** The settings the recorder or the delivery channel has, with {@code settings} in place of its own. */
    private ObjectNode merged(StackResource r, ObjectNode settings, String region) {
        ObjectNode merged = (ObjectNode) MAPPER.valueToTree(held(r.getResourceType(), r.getPhysicalId(), region));
        settings.remove("name");
        merged.setAll(settings);
        return merged;
    }

    /** The recorder's and the delivery channel's requests have the settings in a structure of the type's name. */
    private void put(String type, ObjectNode settings, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        request.set(entity(type), settings);
        call("Put" + entity(type), request, region);
    }

    private static ObjectNode lowerCamel(ObjectNode settings) {
        return (ObjectNode) ApiShapeConverter.convert(settings, ApiShapeConverter.OMIT_NULL_PROPERTIES);
    }

    private void authorization(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                               ProvisionContext ctx) {
        if (creates) {
            String target = text(values, "AuthorizedAccountId") + "/" + text(values, "AuthorizedAwsRegion");
            JsonNode created = createNamed(AUTHORIZATION, target,
                    take(values, "AuthorizedAccountId", "AuthorizedAwsRegion"), tags, ctx.region());
            r.setPhysicalId(text(created.path("AggregationAuthorization"), "AggregationAuthorizationArn"));
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> { });
        }
        r.getAttributes().put("AggregationAuthorizationArn", r.getPhysicalId());
    }

    private void aggregator(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                            ProvisionContext ctx) {
        String name = creates ? name(text(values, "ConfigurationAggregatorName"), r, ctx) : r.getPhysicalId();
        ObjectNode request = take(values, "AccountAggregationSources", "OrganizationAggregationSource")
                .put("ConfigurationAggregatorName", name);
        putNamed(r, name, request, tags, creates, ctx);
        r.getAttributes().put("ConfigurationAggregatorArn", arn(AGGREGATOR, name, ctx.region()));
    }

    private void conformancePack(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                                 ProvisionContext ctx) {
        String name = creates ? text(values, "ConformancePackName") : r.getPhysicalId();
        ObjectNode request = take(values, "TemplateBody", "TemplateS3Uri", "DeliveryS3Bucket", "DeliveryS3KeyPrefix",
                "ConformancePackInputParameters").put("ConformancePackName", name);
        putNamed(r, name, request, tags, creates, ctx);
        r.getAttributes().put("ConformancePackArn", arn(CONFORMANCE_PACK, name, ctx.region()));
        r.getAttributes().put("Type", "CUSTOM");
    }

    private void remediation(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        ObjectNode settings = take(values, "ConfigRuleName", "TargetType", "TargetId", "TargetVersion", "Parameters",
                "ResourceType", "Automatic", "ExecutionControls", "MaximumAutomaticAttempts", "RetryAttemptSeconds");
        putNamed(r, text(values, "ConfigRuleName"), inList(settings), Map.of(), creates, ctx);
    }

    private static ObjectNode inList(JsonNode remediation) {
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("RemediationConfigurations").add(remediation);
        return request;
    }

    private void storedQuery(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                             ProvisionContext ctx) {
        String name = text(values, "QueryName");
        ObjectNode query = MAPPER.createObjectNode().put("QueryName", name)
                .put("Expression", text(values, "QueryExpression"));
        if (values.hasNonNull("QueryDescription")) {
            query.put("Description", text(values, "QueryDescription"));
        }
        ObjectNode request = MAPPER.createObjectNode();
        request.set("StoredQuery", query);
        putNamed(r, name, request, tags, creates, ctx);
        StoredQuery held = config.getStoredQuery(ctx.region(), name);
        r.getAttributes().put("QueryArn", held.queryArn());
        r.getAttributes().put("QueryId", held.queryId());
    }

    /** Creates or changes a resource with {@code request}, which replaces all it had but its tags. */
    private void putNamed(StackResource r, String name, ObjectNode request, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        String type = r.getResourceType();
        String region = ctx.region();
        if (creates) {
            createNamed(type, name, request, tags, region);
            r.setPhysicalId(name);
        } else {
            String arn = REMEDIATION.equals(type) ? null : arn(type, name, region);
            change(r, arn, tags, ctx, () -> call(put(type), request, region));
        }
    }

    /** A Put changes a resource that is there already, so a create asks first. */
    private synchronized JsonNode createNamed(String type, String name, ObjectNode request, Map<String, String> tags,
                                              String region) {
        try {
            held(type, name, region);
        } catch (AwsException refused) {
            if (!gone(refused)) {
                throw refused;
            }
            return (JsonNode) call(put(type), withTags(request, tags), region);
        }
        throw CfnExceptions.alreadyExists(type, name);
    }

    private static String put(String type) {
        return "Put" + entity(type) + (REMEDIATION.equals(type) ? "s" : "");
    }

    private String arn(String type, String name, String region) {
        return text(MAPPER.valueToTree(held(type, name, region)),
                (STORED_QUERY.equals(type) ? "Query" : entity(type)) + "Arn");
    }

    private ConfigurationRecorder heldRecorder(String name, String region) {
        return config.describeConfigurationRecorders(region, List.of(name), null).getFirst();
    }

    private static String name(String declared, StackResource r, ProvisionContext ctx) {
        return declared != null ? declared : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case RECORDER -> heldRecorder(physicalId, region);
            case CHANNEL -> config.describeDeliveryChannels(region, List.of(physicalId)).getFirst();
            case AUTHORIZATION -> heldAuthorization(physicalId, region);
            case AGGREGATOR -> config.describeConfigurationAggregators(region, List.of(physicalId), null, null)
                    .items().getFirst();
            case CONFORMANCE_PACK -> config.describeConformancePacks(region, List.of(physicalId)).getFirst();
            case STORED_QUERY -> config.getStoredQuery(region, physicalId);
            default -> config.describeRemediationConfigurations(region, List.of(physicalId)).stream().findFirst()
                    .orElseThrow(() -> new AwsException("NoSuchRemediationConfigurationException",
                            "The rule " + physicalId + " has no remediation configuration.", 400));
        };
    }

    private AggregationAuthorization heldAuthorization(String physicalId, String region) {
        String[] target = target(physicalId);
        return config.aggregationAuthorization(region, target[0], target[1]).orElseThrow(() -> new AwsException(
                "NoSuchAggregationAuthorization", "There is no aggregation authorization " + physicalId, 400));
    }

    /** The authorized account and Region of an ARN, which {@code Ref} returns, or of Cloud Control's identifier. */
    private static String[] target(String physicalId) {
        return AwsArnUtils.resourceIfArnFor(physicalId, "config", "aggregation-authorization").orElse(physicalId)
                .split("[/|]", 2);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case RECORDER, CHANNEL -> put(resourceType, (ObjectNode) held, region);
            case AGGREGATOR -> call("PutConfigurationAggregator", take(held, "ConfigurationAggregatorName",
                    "AccountAggregationSources", "OrganizationAggregationSource", "AggregatorFilters"), region);
            case CONFORMANCE_PACK -> call("PutConformancePack", take(held, "ConformancePackName", "TemplateBody",
                    "TemplateS3Uri", "DeliveryS3Bucket", "DeliveryS3KeyPrefix", "ConformancePackInputParameters"),
                    region);
            case REMEDIATION -> call(put(resourceType), inList(held), region);
            case STORED_QUERY -> {
                // A put leaves the description it is not given, so one the update added is emptied.
                ObjectNode query = MAPPER.createObjectNode().put("Description", "");
                query.setAll((ObjectNode) held);
                ObjectNode request = MAPPER.createObjectNode();
                request.set("StoredQuery", query);
                call(put(resourceType), request, region);
            }
            default -> { }
        }
    }

    @Override
    Object send(String action, JsonNode request, String region) throws Exception {
        return handler.handle(action, request, region).getEntity();
    }

    @Override
    String malformedCode() {
        return "ValidationException";
    }

    @Override
    boolean taken(AwsException refused) {
        return false;
    }

    @Override
    boolean gone(AwsException refused) {
        return refused.getErrorCode().startsWith("NoSuch")
                || "ResourceNotFoundException".equals(refused.getErrorCode());
    }

    @Override
    ObjectNode deletion(String resourceType, String physicalId) {
        ObjectNode request = MAPPER.createObjectNode();
        if (AUTHORIZATION.equals(resourceType)) {
            String[] target = target(physicalId);
            return request.put("AuthorizedAccountId", target[0]).put("AuthorizedAwsRegion", target[1]);
        }
        return request.put(switch (resourceType) {
            case REMEDIATION -> "ConfigRuleName";
            case STORED_QUERY -> "QueryName";
            default -> entity(resourceType) + "Name";
        }, physicalId);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return config.heldTags(region, arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        call("TagResource", withTags(MAPPER.createObjectNode().put("ResourceArn", arn), tags), region);
    }

    private static ObjectNode withTags(ObjectNode request, Map<String, String> tags) {
        if (!tags.isEmpty()) {
            ArrayNode list = request.putArray("Tags");
            tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        }
        return request;
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
        keys.forEach(request.putArray("TagKeys")::add);
        call("UntagResource", request, region);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
