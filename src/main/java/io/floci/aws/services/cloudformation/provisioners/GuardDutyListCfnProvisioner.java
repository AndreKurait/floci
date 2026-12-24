package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.guardduty.GuardDutyListService;
import io.floci.aws.services.guardduty.GuardDutyListService.Kind;
import io.floci.aws.services.guardduty.GuardDutyService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions a detector's finding filters and its lists of trusted and threatening addresses and entities. Their
 * physical ID, a filter's name or a list's ID, does not name the detector, which an account has one of in a Region.
 * Every request is asked for when it is made, as the tables' rows for tags do not tell whose they are.
 */
@ApplicationScoped
public class GuardDutyListCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String FILTER = "AWS::GuardDuty::Filter";
    private static final String IP_SET = "AWS::GuardDuty::IPSet";
    private static final String THREAT_INTEL_SET = "AWS::GuardDuty::ThreatIntelSet";
    private static final String TRUSTED_ENTITY_SET = "AWS::GuardDuty::TrustedEntitySet";
    private static final String THREAT_ENTITY_SET = "AWS::GuardDuty::ThreatEntitySet";
    private static final Map<String, Kind> KINDS = Map.of(FILTER, Kind.FILTER, IP_SET, Kind.IP_SET, THREAT_INTEL_SET,
            Kind.THREAT_INTEL_SET, TRUSTED_ENTITY_SET, Kind.TRUSTED_ENTITY_SET, THREAT_ENTITY_SET,
            Kind.THREAT_ENTITY_SET);

    private final GuardDutyListService lists;
    private final GuardDutyService guardDuty;
    private final CfnResourceAccess access;
    private final RegionResolver regionResolver;

    @Inject
    public GuardDutyListCfnProvisioner(GuardDutyListService lists, GuardDutyService guardDuty,
                                       CfnResourceAccess access, RegionResolver regionResolver) {
        this.lists = lists;
        this.guardDuty = guardDuty;
        this.access = access;
        this.regionResolver = regionResolver;
    }

    @Override
    public Set<String> resourceTypes() {
        return KINDS.keySet();
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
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
            case FILTER -> filter(r, values, tags, creates, ctx);
            case IP_SET, THREAT_INTEL_SET -> list(r, values, tags, creates, ctx);
            case TRUSTED_ENTITY_SET, THREAT_ENTITY_SET -> entities(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void filter(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                        ProvisionContext ctx) {
        ObjectNode request = (ObjectNode) ApiShapeConverter.convert(take(values, "Name", "Description", "Action",
                "Rank", "FindingCriteria"), ApiShapeConverter.OMIT_NULL_PROPERTIES);
        write(r, text(values, "DetectorId"), request, tags, creates, ctx);
    }

    private ObjectNode list(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                            ProvisionContext ctx) {
        ObjectNode request = (ObjectNode) ApiShapeConverter.convert(take(values, "Name", "Format", "Location",
                "Activate", "ExpectedBucketOwner"), ApiShapeConverter.OMIT_NULL_PROPERTIES);
        if (creates && !request.has("name")) {
            request.put("name", ctx.generatePhysicalName(r.getLogicalId(), 300, false));
        }
        if (creates && !request.has("activate")) {
            request.put("activate", false);
        }
        ObjectNode item = write(r, text(values, "DetectorId"), request, tags, creates, ctx);
        r.getAttributes().put("Id", r.getPhysicalId());
        return item;
    }

    private void entities(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        ObjectNode item = list(r, values, tags, creates, ctx);
        r.getAttributes().put("Status", text(item, "status"));
        r.getAttributes().put("CreatedAt", time(item, "createdAt"));
        r.getAttributes().put("UpdatedAt", time(item, "updatedAt"));
        r.getAttributes().put("ErrorDetails", "");
    }

    private static String time(ObjectNode item, String member) {
        return Instant.ofEpochSecond(Long.parseLong(text(item, member))).toString();
    }

    /** Creates or changes the resource and returns it as it then is. */
    private ObjectNode write(StackResource r, String declaredDetector, ObjectNode request, Map<String, String> tags,
                             boolean creates, ProvisionContext ctx) {
        Kind kind = KINDS.get(r.getResourceType());
        String region = ctx.region();
        if (creates) {
            String detector = declaredDetector != null ? declaredDetector : detectorOf(region);
            ObjectNode asked = MAPPER.createObjectNode().put("DetectorId", detector);
            asked.set("name", request.get("name"));
            if (!tags.isEmpty()) {
                tags.forEach(request.putObject("tags")::put);
                asked.set("tags", request.get("tags"));
            }
            access.require(operation("Create", r.getResourceType()), asked, region);
            ObjectNode made = lists.create(kind, region, ctx.accountId(), detector, request);
            r.setPhysicalId(text(made, "id"));
            return made;
        }
        String detector = detectorOf(region);
        String id = r.getPhysicalId();
        ObjectNode before = lists.get(kind, region, detector, id);
        boolean active = "ACTIVE".equals(text(before, "status"));
        if (Boolean.valueOf(active).equals(flag(request, "activate"))) {
            request.remove("activate");
        }
        before.properties().forEach(held -> {
            if (held.getValue().equals(request.get(held.getKey()))) {
                request.remove(held.getKey());
            }
        });
        if (!request.isEmpty()) {
            access.require(operation("Update", r.getResourceType()), named(kind, detector, id), region);
        }
        change(r, text(before, "arn"), tags, ctx, () -> {
            if (!request.isEmpty()) {
                lists.update(kind, region, detector, id, request);
            }
        });
        return lists.get(kind, region, detector, id);
    }

    private static String operation(String verb, String resourceType) {
        return "guardduty:" + verb + resourceType.substring(resourceType.lastIndexOf(':') + 1);
    }

    /** What a request about one filter or list names it by. */
    private static ObjectNode named(Kind kind, String detector, String id) {
        String member = kind.idMember();
        return MAPPER.createObjectNode().put("DetectorId", detector)
                .put(Character.toUpperCase(member.charAt(0)) + member.substring(1), id);
    }

    private String detectorOf(String region) {
        return guardDuty.listDetectorIds(region, regionResolver.getAccountId(), null, null).items().stream()
                .findFirst().orElseThrow(() -> new AwsException("BadRequestException",
                        "The account has no detector in " + region + ".", 400));
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return lists.get(KINDS.get(resourceType), region, detectorOf(region), physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        Kind kind = KINDS.get(resourceType);
        String detector = detectorOf(region);
        if (!text(held, "version").equals(text(lists.get(kind, region, detector, physicalId), "version"))) {
            access.require(operation("Update", resourceType), named(kind, detector, physicalId), region);
            lists.restore(kind, region, detector, (ObjectNode) held);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return guardDuty.listTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
        tags.forEach(request.putObject("tags")::put);
        access.require("guardduty:TagResource", request, region);
        guardDuty.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
        keys.forEach(request.putArray("tagKeys")::add);
        access.require("guardduty:UntagResource", request, region);
        guardDuty.untagResource(arn, keys);
    }

    /** Cloud Control names a filter with its detector in front, and a list with it behind. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String[] names = physicalId.split("\\|");
        String id = FILTER.equals(resourceType) ? names[names.length - 1] : names[0];
        Kind kind = KINDS.get(resourceType);
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            String detector = detectorOf(region);
            lists.get(kind, region, detector, id);
            access.require(operation("Delete", resourceType), named(kind, detector, id), region);
            lists.delete(kind, region, detector, id);
        }, "BadRequestException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
