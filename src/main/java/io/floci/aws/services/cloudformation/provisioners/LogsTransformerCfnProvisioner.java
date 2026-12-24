package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.model.LogTransformer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions the transformer of a log group, which has one at most. */
@ApplicationScoped
public class LogsTransformerCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::Logs::Transformer";

    private final CloudWatchLogsService logs;
    private final CfnResourceAccess access;

    @Inject
    public LogsTransformerCfnProvisioner(CloudWatchLogsService logs, CfnResourceAccess access) {
        this.logs = logs;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(TYPE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        String group = text(values, "LogGroupIdentifier");
        JsonNode processors = ApiShapeConverter.convert(values.path("TransformerConfig"),
                ApiShapeConverter.OMIT_NULL_PROPERTIES);
        if (creates) {
            require("logs:PutTransformer", group, ctx.region());
            if (logs.getTransformer(group, ctx.region()) != null) {
                throw CfnExceptions.alreadyExists(TYPE, group);
            }
            logs.putTransformer(group, processors, ctx.region());
            r.setPhysicalId(group);
        } else {
            change(r, null, Map.of(), ctx, () -> put(group, processors, ctx.region()));
        }
        settle(r, Map.of(), digest);
    }

    private void put(String group, JsonNode processors, String region) {
        require("logs:PutTransformer", group, region);
        logs.putTransformer(group, processors, region);
    }

    private void require(String operation, String group, String region) {
        access.require(operation, MAPPER.createObjectNode()
                .put("logGroupIdentifier", logs.resolveTransformerTarget(group, region).name()), region);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        LogTransformer transformer = logs.getTransformer(physicalId, region);
        return transformer == null ? MAPPER.createArrayNode() : configuration(transformer);
    }

    /** The {@code transformerConfig} of a request that makes {@code transformer}. */
    private static ArrayNode configuration(LogTransformer transformer) {
        ArrayNode processors = MAPPER.createArrayNode();
        ObjectNode parse = processors.addObject().putObject("parseJSON");
        if (transformer.source() != null) {
            parse.put("source", transformer.source());
        }
        if (transformer.destination() != null) {
            parse.put("destination", transformer.destination());
        }
        return processors;
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (held.equals(MAPPER.valueToTree(held(resourceType, physicalId, region)))) {
            return;
        }
        if (held.isEmpty()) {
            delete(resourceType, physicalId, region);
        } else {
            put(physicalId, held, region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (logs.getTransformer(physicalId, region) != null) {
                require("logs:DeleteTransformer", physicalId, region);
                logs.deleteTransformer(physicalId, region);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return Map.of();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
