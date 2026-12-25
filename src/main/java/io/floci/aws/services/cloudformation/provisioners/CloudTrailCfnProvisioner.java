package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudtrail.CloudTrailSelectorJson;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.cloudtrail.model.AdvancedEventSelector;
import io.floci.aws.services.cloudtrail.model.EventSelector;
import io.floci.aws.services.cloudtrail.model.Trail;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

@ApplicationScoped
public class CloudTrailCfnProvisioner implements CfnResourceProvisioner {

    private static final String CLOUDTRAIL_TRAIL = "AWS::CloudTrail::Trail";

    private final CloudTrailService trailService;

    @Inject
    public CloudTrailCfnProvisioner(CloudTrailService trailService) {
        this.trailService = trailService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CLOUDTRAIL_TRAIL);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        JsonNode resolved = ctx.engine().resolveNode(props);
        String previousPhysicalId = resource.getPhysicalId();
        boolean isCreate = previousPhysicalId == null;

        String name = text(resolved, "TrailName");
        if (name == null || name.isBlank()) {
            name = isCreate ? ctx.generatePhysicalName(resource.getLogicalId(), 128, false) : previousPhysicalId;
        }
        String s3BucketName = text(resolved, "S3BucketName");
        String s3KeyPrefix = text(resolved, "S3KeyPrefix");
        String snsTopicName = text(resolved, "SnsTopicName");
        String kmsKeyId = text(resolved, "KMSKeyId");
        String logGroupArn = text(resolved, "CloudWatchLogsLogGroupArn");
        String logsRoleArn = text(resolved, "CloudWatchLogsRoleArn");

        Trail trail;
        if (isCreate) {
            boolean includeGlobalServiceEvents = JsonNodes.asBoolean(resolved.path("IncludeGlobalServiceEvents"), true);
            boolean isMultiRegionTrail = JsonNodes.asBoolean(resolved.path("IsMultiRegionTrail"), false);
            boolean enableLogFileValidation = JsonNodes.asBoolean(resolved.path("EnableLogFileValidation"), false);
            boolean isOrganizationTrail = JsonNodes.asBoolean(resolved.path("IsOrganizationTrail"), false);
            boolean startsLogging = JsonNodes.asBoolean(resolved.path("IsLogging"), false);
            if (startsLogging) {
                requireLogging(resource, name, true, ctx);
            }
            trail = trailService.createTrail(ctx.region(), name, s3BucketName, s3KeyPrefix, snsTopicName,
                    includeGlobalServiceEvents, isMultiRegionTrail, enableLogFileValidation, isOrganizationTrail,
                    ctx.resolveTags(props, "Tags"), kmsKeyId, logGroupArn, logsRoleArn);
            resource.setPhysicalId(trail.trailArn());
            applySelectors(resolved, ctx.region(), name, false);
            if (startsLogging) {
                trailService.startLogging(ctx.region(), name);
            }
        } else {
            Boolean includeGlobalServiceEvents = resolved.has("IncludeGlobalServiceEvents")
                    ? JsonNodes.asBoolean(resolved.path("IncludeGlobalServiceEvents"), false) : null;
            Boolean isMultiRegionTrail = resolved.has("IsMultiRegionTrail")
                    ? JsonNodes.asBoolean(resolved.path("IsMultiRegionTrail"), false) : null;
            // Log file validation defaults to false: the previous template's setting that this one drops goes
            // back to it, while one nobody declared, set on the trail outside the stack, stays.
            Boolean enableLogFileValidation = resolved.has("EnableLogFileValidation")
                    ? Boolean.valueOf(JsonNodes.asBoolean(resolved.path("EnableLogFileValidation"), false))
                    : ctx.previouslyDeclared("EnableLogFileValidation") ? Boolean.FALSE : null;
            Boolean isOrganizationTrail = resolved.has("IsOrganizationTrail")
                    ? JsonNodes.asBoolean(resolved.path("IsOrganizationTrail"), false) : null;
            // What the update does not change stays as the trail has it.
            Predicate<String> left = property -> ctx.leaves(CLOUDTRAIL_TRAIL, props, property);
            boolean logs = JsonNodes.asBoolean(resolved.path("IsLogging"), false);
            boolean switchesLogging = resolved.has("IsLogging") && !left.test("IsLogging")
                    && logs != trailService.getTrailStatus(ctx.region(), previousPhysicalId).logging();
            if (switchesLogging) {
                String trailName = previousPhysicalId.substring(previousPhysicalId.lastIndexOf('/') + 1);
                requireLogging(resource, trailName, logs, ctx);
            }
            Set<String> dropped = ctx.changes(CLOUDTRAIL_TRAIL, props).dropped();
            // UpdateTrail keeps a setting given as null and removes one given as an empty string, so a key or a
            // log group the template drops is cleared, and one nobody declared or changed stays.
            trail = trailService.updateTrail(ctx.region(), previousPhysicalId,
                    left.test("S3BucketName") ? null : s3BucketName, left.test("S3KeyPrefix") ? null : s3KeyPrefix,
                    left.test("SnsTopicName") ? null : snsTopicName,
                    left.test("IncludeGlobalServiceEvents") ? null : includeGlobalServiceEvents,
                    left.test("IsMultiRegionTrail") ? null : isMultiRegionTrail,
                    left.test("EnableLogFileValidation") ? null : enableLogFileValidation,
                    left.test("IsOrganizationTrail") ? null : isOrganizationTrail,
                    left.test("KMSKeyId") ? null : clearedWhenDropped(kmsKeyId, dropped.contains("KMSKeyId")),
                    left.test("CloudWatchLogsLogGroupArn") ? null
                            : clearedWhenDropped(logGroupArn, dropped.contains("CloudWatchLogsLogGroupArn")),
                    left.test("CloudWatchLogsRoleArn") ? null
                            : clearedWhenDropped(logsRoleArn, dropped.contains("CloudWatchLogsRoleArn")));
            if (s3KeyPrefix == null && dropped.contains("S3KeyPrefix")) {
                trail = trailService.replaceTrailS3KeyPrefix(ctx.region(), previousPhysicalId, null);
            }
            if (!left.test("Tags") && (resolved.hasNonNull("Tags") || dropped.contains("Tags"))) {
                reconcileTags(trail.trailArn(), ctx.resolveTags(props, "Tags"));
            }
            if (!left.test("EventSelectors") || !left.test("AdvancedEventSelectors")) {
                applySelectors(resolved, ctx.region(), previousPhysicalId, ctx.previouslyDeclared("EventSelectors"));
            }
            if (switchesLogging) {
                if (logs) {
                    trailService.startLogging(ctx.region(), previousPhysicalId);
                } else {
                    trailService.stopLogging(ctx.region(), previousPhysicalId);
                }
            }
        }

        resource.setPhysicalId(trail.trailArn());
        resource.getAttributes().put("Arn", trail.trailArn());
        if (trail.snsTopicArn() != null) {
            resource.getAttributes().put("SnsTopicArn", trail.snsTopicArn());
        } else {
            resource.getAttributes().remove("SnsTopicArn");
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null) {
            return;
        }
        boolean exists = !trailService.describeTrails(region, List.of(physicalId)).isEmpty();
        if (exists) {
            trailService.deleteTrail(region, physicalId);
        }
    }

    /** Starting and stopping a trail are requests with an action each, which no other change of the trail covers. */
    private static void requireLogging(StackResource resource, String trailName, boolean logs, ProvisionContext ctx) {
        ctx.requireCall(resource, logs ? "cloudtrail:StartLogging" : "cloudtrail:StopLogging",
                JsonNodeFactory.instance.objectNode().put("Name", trailName));
    }

    private static String clearedWhenDropped(String declared, boolean dropped) {
        return declared != null ? declared : dropped ? "" : null;
    }

    /** Leaves the trail with the tags the template declares, as CloudFormation does on an update. */
    private void reconcileTags(String trailArn, Map<String, String> desired) {
        List<String> stale = ProvisionContext.staleTagKeys(trailService.listTags(trailArn), desired);
        if (!stale.isEmpty()) {
            trailService.removeTags(trailArn, stale);
        }
        if (!desired.isEmpty()) {
            trailService.addTags(trailArn, desired);
        }
    }

    /**
     * Applies the selectors the template declares. When it declares none and {@code basicSelectorsDropped}
     * says the previous template declared EventSelectors, the trail goes back to the selectors of a trail
     * created without any: all read and write management events and no data events. Selectors nobody
     * declared, put on the trail outside the stack, stay.
     */
    private void applySelectors(JsonNode resolved, String region, String trailNameOrArn,
                                boolean basicSelectorsDropped) {
        boolean hasBasic = resolved.has("EventSelectors") && resolved.path("EventSelectors").isArray()
                && !resolved.path("EventSelectors").isEmpty();
        boolean hasAdvanced = resolved.has("AdvancedEventSelectors") && resolved.path("AdvancedEventSelectors").isArray()
                && !resolved.path("AdvancedEventSelectors").isEmpty();
        if (hasBasic && hasAdvanced) {
            throw new AwsException("InvalidEventSelectorsException",
                    "EventSelectors and AdvancedEventSelectors are mutually exclusive on a single trail.", 400);
        }
        if (hasAdvanced) {
            List<AdvancedEventSelector> advanced =
                    CloudTrailSelectorJson.parseAdvancedEventSelectors(resolved.path("AdvancedEventSelectors"));
            trailService.putAdvancedEventSelectors(region, trailNameOrArn, advanced);
        } else if (hasBasic) {
            List<EventSelector> selectors = CloudTrailSelectorJson.parseEventSelectors(resolved.path("EventSelectors"));
            trailService.putEventSelectors(region, trailNameOrArn, selectors);
        } else if (basicSelectorsDropped) {
            trailService.resetEventSelectors(region, trailNameOrArn);
        }
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }
}
