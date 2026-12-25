package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.fis.FisService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Provisions the experiment templates of AWS FIS and the accounts they target. A target account's physical ID is
 * {@code <template>|<account>}.
 */
@ApplicationScoped
public class FisCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TEMPLATE = "AWS::FIS::ExperimentTemplate";
    private static final String TARGET_ACCOUNT = "AWS::FIS::TargetAccountConfiguration";
    private static final String SEPARATOR = "|";
    private static final String OPTIONS = "experimentOptions";
    private static final String UPDATE_TEMPLATE = "fis:UpdateExperimentTemplate";
    /** The maps of a target and of an action, whose keys the template chooses. */
    private static final ApiShapeConverter.Rules API_NAMES = new ApiShapeConverter.Rules(
            Map.of("ExperimentReportS3Configuration", "s3Configuration"),
            Set.of("Parameters", "ResourceTags", "Targets"), Set.of(), true);

    private final FisService fis;

    @Inject
    public FisCfnProvisioner(FisService fis) {
        this.fis = fis;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TEMPLATE, TARGET_ACCOUNT);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        String type = r.getResourceType();
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(type, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case TEMPLATE -> template(r, values, tags, creates, ctx);
            case TARGET_ACCOUNT -> targetAccount(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void template(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = request(take(values, "Description", "RoleArn", "StopConditions", "LogConfiguration",
                "ExperimentOptions", "ExperimentReportConfiguration"));
        request.set("targets", named(structure(values, "Targets")));
        request.set("actions", named(structure(values, "Actions")));
        if (creates) {
            request.put("clientToken", UUID.randomUUID().toString());
            tags.forEach(request.putObject("tags")::put);
            // As the request itself, which names each action that an experiment may take.
            ctx.requireCall(r, "fis:CreateExperimentTemplate", request);
            JsonNode created = fis.createExperimentTemplate(region, request).path("experimentTemplate");
            r.setPhysicalId(JsonNodes.asText(created.path("id")));
        } else {
            if (request.path(OPTIONS) instanceof ObjectNode options) {
                // The same as before, or the template would be another one; the API takes no value for it.
                options.remove("accountTargeting");
            }
            String id = r.getPhysicalId();
            ctx.requireUpdateCall(r, UPDATE_TEMPLATE, request.deepCopy().put("id", id));
            ctx.undoneBy(r, UPDATE_TEMPLATE, stored(id, region));
            change(r, arn(id, region), tags, ctx, () -> fis.updateExperimentTemplate(region, id, request));
        }
        r.getAttributes().put("Id", r.getPhysicalId());
    }

    private void targetAccount(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String template = text(values, "ExperimentTemplateId");
        String account = text(values, "AccountId");
        ObjectNode request = request(take(values, "RoleArn", "Description"));
        if (creates) {
            fis.createTargetAccountConfiguration(region, template, account, request);
            r.setPhysicalId(template + SEPARATOR + account);
        } else {
            change(r, null, Map.of(), ctx,
                    () -> fis.updateTargetAccountConfiguration(region, template, account, request));
        }
    }

    private static ObjectNode request(ObjectNode values) {
        return (ObjectNode) ApiShapeConverter.convert(values, API_NAMES);
    }

    /** The structures of a map whose keys are the template's own. */
    private static ObjectNode named(ObjectNode structures) {
        ObjectNode named = MAPPER.createObjectNode();
        structures.properties().iterator().forEachRemaining(entry ->
                named.set(entry.getKey(), ApiShapeConverter.convert(entry.getValue(), API_NAMES)));
        return named;
    }

    private JsonNode stored(String id, String region) {
        return fis.getExperimentTemplate(region, id).path("experimentTemplate");
    }

    private String arn(String id, String region) {
        return JsonNodes.asText(stored(id, region).path("arn"));
    }

    private static String templateOf(String physicalId) {
        return physicalId.substring(0, physicalId.indexOf(SEPARATOR));
    }

    private static String accountOf(String physicalId) {
        return physicalId.substring(physicalId.indexOf(SEPARATOR) + 1);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return TEMPLATE.equals(resourceType) ? stored(physicalId, region)
                : fis.getTargetAccountConfiguration(region, templateOf(physicalId), accountOf(physicalId))
                        .path("targetAccountConfiguration");
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (TEMPLATE.equals(resourceType)) {
            fis.restoreExperimentTemplate(region, physicalId, held);
        } else {
            fis.restoreTargetAccountConfiguration(region, templateOf(physicalId), accountOf(physicalId), held);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return fis.listTags(region, arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        fis.tagResource(region, arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        fis.untagResource(region, arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (TEMPLATE.equals(resourceType)) {
                fis.deleteExperimentTemplate(region, physicalId);
            } else {
                fis.deleteTargetAccountConfiguration(region, templateOf(physicalId), accountOf(physicalId));
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
