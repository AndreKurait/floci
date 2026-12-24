package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.accessanalyzer.AccessAnalyzerService;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions the analyzers of IAM Access Analyzer. */
@ApplicationScoped
public class AccessAnalyzerCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String ANALYZER = "AWS::AccessAnalyzer::Analyzer";
    private static final int NAME_MAX = 255;

    private final AccessAnalyzerService analyzers;

    @Inject
    public AccessAnalyzerCfnProvisioner(AccessAnalyzerService analyzers) {
        this.analyzers = analyzers;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(ANALYZER);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(ANALYZER, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        String region = ctx.region();
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        ObjectNode configuration = values.hasNonNull("AnalyzerConfiguration")
                ? configuration(structure(values, "AnalyzerConfiguration")) : null;
        if (creates) {
            String declared = text(values, "AnalyzerName");
            String name = declared != null ? declared : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false);
            ObjectNode request = MAPPER.createObjectNode().put("analyzerName", name).put("type", text(values, "Type"));
            request.set("tags", MAPPER.valueToTree(tags));
            if (configuration != null) {
                request.set("configuration", configuration);
            }
            create(ANALYZER, name, "ConflictException",
                    () -> r.setPhysicalId(analyzers.createAnalyzer(request, region).getArn()));
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                if (configuration != null) {
                    analyzers.configureAnalyzer(region, nameOf(r.getPhysicalId()), configuration);
                }
            });
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
        settle(r, tags, digest);
    }

    /** The configuration as the API has it: a rule's name without its analyzer's, tags as maps. */
    private static ObjectNode configuration(ObjectNode declared) {
        ObjectNode configuration = MAPPER.createObjectNode();
        if (declared.hasNonNull("UnusedAccessConfiguration")) {
            ObjectNode unused = converted(declared, "UnusedAccessConfiguration");
            unused.path("analysisRule").path("exclusions").forEach(AccessAnalyzerCfnProvisioner::tagsAsMaps);
            configuration.set("unusedAccess", unused);
        }
        if (declared.hasNonNull("InternalAccessConfiguration")) {
            ObjectNode internal = converted(declared, "InternalAccessConfiguration");
            rename(internal, "internalAccessAnalysisRule", "analysisRule");
            configuration.set("internalAccess", internal);
        }
        return configuration;
    }

    private static ObjectNode converted(ObjectNode declared, String name) {
        return (ObjectNode) ApiShapeConverter.convert(structure(declared, name),
                ApiShapeConverter.OMIT_NULL_PROPERTIES);
    }

    private static void tagsAsMaps(JsonNode criteria) {
        if (criteria.path("resourceTags") instanceof ArrayNode sets) {
            ArrayNode maps = ((ObjectNode) criteria).putArray("resourceTags");
            for (JsonNode set : sets) {
                ObjectNode map = maps.addObject();
                set.forEach(tag -> map.put(text(tag, "key"), tag.hasNonNull("value") ? text(tag, "value") : ""));
            }
        }
    }

    private static String nameOf(String arn) {
        return AwsArnUtils.parse(arn).resourceAfterType();
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        try {
            analyzers.deleteAnalyzer(region, nameOf(physicalId));
        } catch (AwsException refused) {
            if (!"ResourceNotFoundException".equals(refused.getErrorCode())) {
                throw refused;
            }
        }
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode held = MAPPER.createObjectNode();
        return held.set("configuration", analyzers.getAnalyzer(region, nameOf(physicalId)).getConfiguration());
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        analyzers.configureAnalyzer(region, nameOf(physicalId),
                held.hasNonNull("configuration") ? held.get("configuration") : null);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return analyzers.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        analyzers.tagAnalyzer(region, nameOf(arn), tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        analyzers.untagAnalyzer(region, nameOf(arn), keys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
