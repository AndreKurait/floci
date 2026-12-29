package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudtrail.CloudTrailEntry;
import io.floci.aws.services.cloudtrail.CloudTrailSelectorJson;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.cloudtrail.model.AdvancedEventSelector;
import io.floci.aws.services.cloudtrail.model.EventSelector;
import io.floci.aws.services.cloudtrail.model.Trail;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

@ApplicationScoped
public class CloudTrailCfnProvisioner implements CfnResourceProvisioner {

    private static final String CLOUDTRAIL_TRAIL = "AWS::CloudTrail::Trail";
    /** The region of a trail and the trail as an update found it, a {@link CloudTrailEntry}. */
    private static final String SNAPSHOT = "__FlociTrailUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CloudTrailService trailService;

    @Inject
    public CloudTrailCfnProvisioner(CloudTrailService trailService) {
        this.trailService = trailService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CLOUDTRAIL_TRAIL);
    }

    /** AWS names a trail by its name in {@code Ref} and in its own responses, while the ARN identifies it here. */
    @Override
    public String referenceValue(String physicalId) {
        return AwsArnUtils.afterLastSlash(physicalId);
    }

    @Override
    public String publicPhysicalId(String physicalId) {
        return physicalId == null ? null : referenceValue(physicalId);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(resource);
        resource.getAttributes().remove(SNAPSHOT);
        JsonNode resolved = ctx.engine().resolveNode(props);
        String previousPhysicalId = resource.getPhysicalId();
        String name = text(resolved, "TrailName");
        boolean named = name != null && !name.isBlank();
        // An update that the engine sees no change of the name in may still find the trail under another one.
        boolean replaces = ctx.isUpdate() && previousPhysicalId != null
                && (ctx.changes(CLOUDTRAIL_TRAIL, props).requiresReplacement()
                        || named && !name.equals(referenceValue(previousPhysicalId)));
        if (replaces && named && name.equals(referenceValue(previousPhysicalId))) {
            throw CfnExceptions.customNamedReplacement(name);
        }
        boolean creates = previousPhysicalId == null || replaces;
        if (!named) {
            name = creates ? ctx.generatePhysicalName(resource.getLogicalId(), 128, false) : previousPhysicalId;
        }
        String s3BucketName = text(resolved, "S3BucketName");
        String s3KeyPrefix = text(resolved, "S3KeyPrefix");
        String snsTopicName = text(resolved, "SnsTopicName");
        String kmsKeyId = text(resolved, "KMSKeyId");
        String logGroupArn = text(resolved, "CloudWatchLogsLogGroupArn");
        String logsRoleArn = text(resolved, "CloudWatchLogsRoleArn");

        Trail trail;
        if (creates) {
            boolean includeGlobalServiceEvents = JsonNodes.asBoolean(resolved.path("IncludeGlobalServiceEvents"), true);
            boolean isMultiRegionTrail = JsonNodes.asBoolean(resolved.path("IsMultiRegionTrail"), false);
            boolean enableLogFileValidation = JsonNodes.asBoolean(resolved.path("EnableLogFileValidation"), false);
            boolean isOrganizationTrail = JsonNodes.asBoolean(resolved.path("IsOrganizationTrail"), false);
            boolean startsLogging = JsonNodes.asBoolean(resolved.path("IsLogging"), false);
            ctx.requireCreate(resource, props, replaces);
            if (startsLogging && replaces) {
                ctx.requireUpdateCall(resource, loggingAction(true), loggingRequest(name));
            } else if (startsLogging) {
                ctx.requireCall(resource, loggingAction(true), loggingRequest(name));
            }
            trail = trailService.createTrail(ctx.region(), name, s3BucketName, s3KeyPrefix, snsTopicName,
                    includeGlobalServiceEvents, isMultiRegionTrail, enableLogFileValidation, isOrganizationTrail,
                    ctx.resolveTags(props, "Tags"), kmsKeyId, logGroupArn, logsRoleArn);
            String trailArn = trail.trailArn();
            String trailName = name;
            resource.setPhysicalId(trailArn);
            Runnable steps = () -> {
                applySelectors(resolved, ctx.region(), trailName, false);
                applyInsightsAndAggregation(resolved, props, ctx, trailName, true);
                if (startsLogging) {
                    trailService.startLogging(ctx.region(), trailName);
                }
            };
            if (replaces) {
                CfnRollback.guarded(resource, ctx, true, () -> delete(CLOUDTRAIL_TRAIL, trailArn, ctx.region()),
                        () -> { }, steps);
            } else {
                steps.run();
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
                String trailName = referenceValue(previousPhysicalId);
                ctx.requireUpdateCall(resource, loggingAction(logs), loggingRequest(trailName));
                ctx.undoneBy(resource, loggingAction(!logs), loggingRequest(trailName));
            }
            ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region())
                    .put("switchesLogging", switchesLogging);
            snapshot.set("trail", MAPPER.valueToTree(trailService.storedTrail(ctx.region(), previousPhysicalId)));
            CfnRollback.noteTagsAlone(snapshot, resource, ctx);
            resource.getAttributes().put(SNAPSHOT, snapshot.toString());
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
            MovedTags.move(resource, props, ctx, trail.trailArn(), this::tagCalls);
            if (!left.test("EventSelectors") || !left.test("AdvancedEventSelectors")) {
                applySelectors(resolved, ctx.region(), previousPhysicalId, ctx.previouslyDeclared("EventSelectors"));
            }
            applyInsightsAndAggregation(resolved, props, ctx, previousPhysicalId, false);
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

    /**
     * An update makes several requests, so one that failed may have changed the trail already: the engine keeps that
     * attempt for {@link #rollbackUpdate}.
     */
    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(SNAPSHOT);
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT, before -> before.set("trail", MAPPER.valueToTree(
                trailService.storedTrail(CfnRollback.snapshotText(before, "region"), resource.getPhysicalId()))));
    }

    /**
     * Puts the trail back as the update found it. One that recorded nothing changed nothing. Whether the trail logs is
     * put back only where the update changed it: no right to start or stop the trail was asked for otherwise.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot != null) {
            if (!CfnRollback.takeTagsAlone(snapshot)) {
                trailService.restoreTrail(CfnRollback.snapshotText(snapshot, "region"), resource.getPhysicalId(),
                        MAPPER.treeToValue(snapshot.path("trail"), CloudTrailEntry.class),
                        JsonNodes.asBoolean(snapshot.path("switchesLogging"), false));
            }
            MovedTags.restore(resource, this::tagCalls);
            resource.getAttributes().remove(SNAPSHOT);
        }
        return true;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.clear(resource);
    }

    /** Starting and stopping a trail are requests with an action each, which no other change of the trail covers. */
    private static String loggingAction(boolean logs) {
        return logs ? "cloudtrail:StartLogging" : "cloudtrail:StopLogging";
    }

    private static ObjectNode loggingRequest(String trailName) {
        return JsonNodeFactory.instance.objectNode().put("Name", trailName);
    }

    private static String clearedWhenDropped(String declared, boolean dropped) {
        return declared != null ? declared : dropped ? "" : null;
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> trailService.listTags(arn), keys -> trailService.removeTags(arn, keys),
                tags -> trailService.addTags(arn, tags));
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

    /**
     * A trail logs no Insights events and aggregates none unless it is told to, so it stops when the template drops
     * the property. What was put on the trail outside the stack stays while the template doesn't change it.
     */
    private void applyInsightsAndAggregation(JsonNode resolved, JsonNode props, ProvisionContext ctx,
                                             String trailNameOrArn, boolean creates) {
        String region = ctx.region();
        if (writes("InsightSelectors", resolved, props, ctx, creates)) {
            trailService.putInsightSelectors(region, trailNameOrArn,
                    CloudTrailSelectorJson.parseInsightSelectors(resolved.path("InsightSelectors")));
        }
        if (writes("AggregationConfigurations", resolved, props, ctx, creates)) {
            trailService.putAggregationConfigurations(region, trailNameOrArn,
                    CloudTrailSelectorJson.parseAggregationConfigurations(resolved.path("AggregationConfigurations")));
        }
    }

    private static boolean writes(String property, JsonNode resolved, JsonNode props, ProvisionContext ctx,
                                  boolean creates) {
        if (creates) {
            return resolved.hasNonNull(property);
        }
        return (resolved.hasNonNull(property) || ctx.previouslyDeclared(property))
                && !ctx.leaves(CLOUDTRAIL_TRAIL, props, property);
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }
}
