package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.guardduty.GuardDutyResourceType;
import io.floci.aws.services.guardduty.GuardDutyService;
import io.floci.aws.services.guardduty.model.Detector;
import io.floci.aws.services.guardduty.model.MemberAccount;
import io.floci.aws.services.guardduty.model.PublishingDestination;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions the detector of a Region, its member accounts and the buckets it publishes its findings to. The physical
 * id of a member or a destination does not name the detector, which an account has one of in a Region.
 */
@ApplicationScoped
public class GuardDutyDetectorCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String DETECTOR = "AWS::GuardDuty::Detector";
    private static final String MEMBER = "AWS::GuardDuty::Member";
    private static final String DESTINATION = "AWS::GuardDuty::PublishingDestination";

    private final GuardDutyService guardDuty;
    private final RegionResolver regionResolver;

    @Inject
    public GuardDutyDetectorCfnProvisioner(GuardDutyService guardDuty, RegionResolver regionResolver) {
        this.guardDuty = guardDuty;
        this.regionResolver = regionResolver;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(DETECTOR, MEMBER, DESTINATION);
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
        Map<String, String> tags = Map.of();
        switch (r.getResourceType()) {
            case DETECTOR -> {
                tags = ctx.resolveTags(props, "Tags");
                detector(r, values, tags, creates, ctx);
            }
            case MEMBER -> member(r, values, creates, ctx);
            case DESTINATION -> {
                tags = ctx.resolveTags(props, "Tags");
                destination(r, values, tags, creates, ctx);
            }
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void detector(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        ObjectNode request = lowerCamel(take(values, "Enable", "FindingPublishingFrequency", "Features"));
        ArrayNode sources = features(structure(values, "DataSources"));
        if (!sources.isEmpty()) {
            if (request.has("features")) {
                throw refused("A detector takes DataSources or Features, not both.");
            }
            request.set("features", sources);
        }
        if (creates) {
            request.set("tags", MAPPER.valueToTree(tags));
            r.setPhysicalId(guardDuty.createDetector(ctx.region(), regionResolver.getAccountId(), request).getId());
        } else {
            change(r, arn(r.getPhysicalId(), ctx.region()), tags, ctx,
                    () -> guardDuty.updateDetector(ctx.region(), r.getPhysicalId(), request));
        }
        r.getAttributes().put("Id", r.getPhysicalId());
    }

    /** The features that the data sources became when GuardDuty replaced them. */
    private static ArrayNode features(JsonNode sources) {
        ArrayNode features = MAPPER.createArrayNode();
        feature(features, "S3_DATA_EVENTS", sources.path("S3Logs").path("Enable"));
        feature(features, "EKS_AUDIT_LOGS", sources.path("Kubernetes").path("AuditLogs").path("Enable"));
        feature(features, "EBS_MALWARE_PROTECTION",
                sources.path("MalwareProtection").path("ScanEc2InstanceWithFindings").path("EbsVolumes"));
        return features;
    }

    private static void feature(ArrayNode features, String name, JsonNode enabled) {
        if (enabled.isBoolean()) {
            features.addObject().put("name", name).put("status", enabled.asBoolean() ? "ENABLED" : "DISABLED");
        }
    }

    private void member(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String declared = text(values, "DetectorId");
        String detector = declared != null ? declared : detectorOf(region);
        String account = creates ? text(values, "MemberId") : r.getPhysicalId();
        String status = text(values, "Status");
        if (status != null && !Set.of("Created", "Invited").contains(status)) {
            throw refused("The Status of a member is Created or Invited, not " + status + ".");
        }
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("accountDetails").addObject().put("accountId", account).put("email", text(values, "Email"));
        Runnable write = () -> {
            guardDuty.createMembers(region, detector, request);
            MemberAccount made = memberOf(region, detector, account);
            if ("Invited".equals(status) && "Created".equals(made.relationshipStatus())) {
                guardDuty.putMember(region, new MemberAccount(account, made.email(), status, made.administratorId(),
                        detector, made.invitedAt(), made.updatedAt()));
            }
        };
        if (creates) {
            if (account != null && guardDuty.findMember(region, detector, account).isPresent()) {
                throw CfnExceptions.alreadyExists(MEMBER, detector + "|" + account);
            }
            write.run();
            r.setPhysicalId(account);
        } else {
            change(r, null, Map.of(), ctx, write);
        }
    }

    private void destination(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                             ProvisionContext ctx) {
        String region = ctx.region();
        String detector = text(values, "DetectorId");
        ObjectNode request = lowerCamel(take(values, "DestinationType", "DestinationProperties"));
        if (creates) {
            request.set("tags", MAPPER.valueToTree(tags));
            r.setPhysicalId(guardDuty.createPublishingDestination(region, detector, request).destinationId());
        } else {
            change(r, guardDuty.publishingDestinationArn(region, detector, r.getPhysicalId()), tags, ctx,
                    () -> guardDuty.updatePublishingDestination(region, detector, r.getPhysicalId(), request));
        }
        r.getAttributes().put("Id", r.getPhysicalId());
        r.getAttributes().put("Status", destinationOf(region, r.getPhysicalId()).status());
        r.getAttributes().put("PublishingFailureStartTimestamp", "0");
    }

    private static ObjectNode lowerCamel(ObjectNode request) {
        return (ObjectNode) ApiShapeConverter.convert(request, ApiShapeConverter.OMIT_NULL_PROPERTIES);
    }

    private static AwsException refused(String message) {
        return new AwsException("BadRequestException", message, 400);
    }

    private String detectorOf(String region) {
        return guardDuty.listDetectorIds(region, regionResolver.getAccountId(), null, null).items().stream()
                .findFirst().orElseThrow(() -> refused("The account has no detector in " + region + "."));
    }

    private MemberAccount memberOf(String region, String detector, String account) {
        return guardDuty.findMember(region, detector, account)
                .orElseThrow(() -> refused("The detector has no member " + account + "."));
    }

    private PublishingDestination destinationOf(String region, String id) {
        return guardDuty.describePublishingDestination(region, detectorOf(region), id);
    }

    private String arn(String detector, String region) {
        return regionResolver.buildArn("guardduty", region, GuardDutyResourceType.DETECTOR.prefix() + detector);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case DETECTOR -> guardDuty.getDetector(region, physicalId);
            case MEMBER -> memberOf(region, detectorOf(region), physicalId);
            default -> destinationOf(region, physicalId);
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case DETECTOR -> guardDuty.restoreSettings(region, MAPPER.convertValue(held, Detector.class));
            case MEMBER -> {
                requireHeld(resourceType, physicalId, region);
                guardDuty.putMember(region, MAPPER.convertValue(held, MemberAccount.class));
            }
            default -> {
                ObjectNode request = MAPPER.createObjectNode();
                ObjectNode properties = request.putObject("destinationProperties");
                List.of("destinationArn", "kmsKeyArn").forEach(name -> properties.put(name, text(held, name)));
                guardDuty.updatePublishingDestination(region, detectorOf(region), physicalId, request);
            }
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return guardDuty.listTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        guardDuty.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        guardDuty.untagResource(arn, keys);
    }

    /** Cloud Control names a member and a destination with their detector in front. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String id = physicalId.substring(physicalId.indexOf('|') + 1);
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case DETECTOR -> guardDuty.deleteDetector(region, id);
                case MEMBER -> guardDuty.deleteMember(region, detectorOf(region), id);
                default -> guardDuty.deletePublishingDestination(region, detectorOf(region), id);
            }
        }, "BadRequestException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
