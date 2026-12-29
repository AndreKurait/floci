package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.EbsKeyUser;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeModification;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Provisions {@code AWS::EC2::Volume} and {@code AWS::EC2::VolumeAttachment}. The KMS key of an encrypted volume is
 * used as whoever the stack operation makes its requests as, for the volume and for attaching it.
 */
@ApplicationScoped
public class Ec2VolumeCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(Ec2VolumeCfnProvisioner.class);
    private static final String VOLUME = "AWS::EC2::Volume";
    private static final String ATTACHMENT = "AWS::EC2::VolumeAttachment";
    private static final String SNAPSHOT_ATTR = "__FlociEc2VolumeUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociEc2VolumeTagKeys";
    /** The id of the snapshot an attempt to delete the volume took, for the next attempt. */
    private static final String FINAL_SNAPSHOT_ATTR = "__FlociEc2VolumeFinalSnapshot";
    /** "Update requires: Updates are not supported." */
    private static final List<String> FIXED = List.of("AvailabilityZone", "AvailabilityZoneId", "Encrypted",
            "KmsKeyId", "SnapshotId");
    /** The types whose IOPS ModifyVolume takes. */
    private static final Set<String> TYPES_WITH_IOPS = Set.of("gp3", "gp3a", "io1", "io2", "io2a");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2;
    private final CfnResourceAccess access;

    public Ec2VolumeCfnProvisioner(Ec2Service ec2, CfnResourceAccess access) {
        this.ec2 = ec2;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(VOLUME, ATTACHMENT);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean update = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        switch (r.getResourceType()) {
            case VOLUME -> {
                String digest = SettledValues.digest(props, ctx);
                if (update && SettledValues.unchanged(r, props, digest, ctx)) {
                    return;
                }
                if (update) {
                    updateVolume(r, props, ctx);
                } else {
                    createVolume(r, props, ctx);
                }
                SettledValues.record(r, digest);
            }
            case ATTACHMENT -> {
                if (!update || ctx.changes(ATTACHMENT, props).requiresReplacement()) {
                    attach(r, props, ctx);
                }
            }
            default -> throw new IllegalArgumentException("Unsupported resource type: " + r.getResourceType());
        }
    }

    private void createVolume(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        Integer size = ctx.resolveOptionalInt(props, "Size");
        String snapshotId = ctx.resolveOptional(props, "SnapshotId");
        String kmsKeyId = ctx.resolveOptional(props, "KmsKeyId");
        if (ctx.resolveOptional(props, "SourceVolumeId") != null) {
            throw new AwsException("UnsupportedOperation", VOLUME + " cannot copy a volume (SourceVolumeId).", 400);
        }
        if (size == null && snapshotId == null) {
            throw new AwsException("MissingParameter", "The request must contain the parameter size/snapshot", 400);
        }
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        List<Tag> volumeTags = Ec2Tags.validatedTags(tags);
        Ec2Service.validateNewResourceTags(volumeTags);

        String zone = zone(props, ctx);
        String type = ctx.resolveOptional(props, "VolumeType");
        Boolean encrypted = ctx.resolveOptionalBoolean(props, "Encrypted");
        Integer iops = ctx.resolveOptionalInt(props, "Iops");
        Integer throughput = ctx.resolveOptionalInt(props, "Throughput");
        Map<String, Object> members = new HashMap<>();
        members.put("AvailabilityZone", zone);
        members.put("VolumeType", type);
        members.put("Size", size);
        members.put("Encrypted", encrypted);
        members.put("KmsKeyId", kmsKeyId);
        members.put("Iops", iops);
        members.put("Throughput", throughput);
        members.put("SnapshotId", snapshotId);
        Ec2QueryForm.requireCreate("ec2:CreateVolume", "volume", members, volumeTags, ctx);
        Volume volume;
        try (EbsKeyUser.Scope keys = keyUser(access, region).enter()) {
            volume = ec2.createVolume(region, zone, type, size == null ? 0 : size, encrypted, kmsKeyId, iops,
                    throughput, snapshotId, volumeTags, null);
        }
        String volumeId = volume.getVolumeId();
        r.setPhysicalId(volumeId);
        r.getAttributes().put("VolumeId", volumeId);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        CfnRollback.guarded(r, ctx, true, () -> delete(VOLUME, volumeId, region), () -> { }, () -> {
            Volume made = madeVolume(volumeId, region);
            if (kmsKeyId != null && !made.isEncrypted()) {
                throw new AwsException("ValidationError", VOLUME + " with a KmsKeyId requires Encrypted: true.", 400);
            }
        });
    }

    private static String zone(JsonNode props, ProvisionContext ctx) {
        String zone = ctx.resolveOptional(props, "AvailabilityZone");
        String zoneId = ctx.resolveOptional(props, "AvailabilityZoneId");
        if ((zone == null) == (zoneId == null)) {
            throw new AwsException("ValidationError", VOLUME
                    + " requires either AvailabilityZone or AvailabilityZoneId, but not both.", 400);
        }
        return zone != null ? zone : Ec2Service.zoneNameForZoneId(ctx.region(), zoneId);
    }

    /**
     * Tags first, ModifyVolume last: it takes the size, type and performance in one step. Size never goes back, as
     * "AWS CloudFormation does not attempt to modify an Amazon EBS volume to a smaller size on rollback".
     */
    private void updateVolume(StackResource r, JsonNode props, ProvisionContext ctx) {
        PropertyChanges changes = ctx.changes(VOLUME, props);
        Set<String> written = changes.byName().keySet().stream()
                .filter(name -> changes.kindOf(name) != PropertyChanges.Kind.DROPPED
                        && EksCfnProvisioner.changed(changes, name, ctx))
                .collect(Collectors.toSet());
        FIXED.stream().filter(written::contains).findFirst().ifPresent(name -> {
            throw new AwsException("ValidationError", "Updates are not supported for property " + name + " of "
                    + VOLUME + ".", 400);
        });
        String region = ctx.region();
        String volumeId = ctx.priorPhysicalId();
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Map<String, String> currentTags = Ec2Tags.current(ec2, region, volumeId);
        Volume volume = volume(volumeId, region);
        // A new type goes with the performance the template gives it, changed or not.
        boolean retyped = written.contains("VolumeType");
        Integer size = written.contains("Size") ? ctx.resolveOptionalInt(props, "Size") : null;
        String type = retyped ? ctx.resolveOptional(props, "VolumeType") : null;
        Integer iops = retyped || written.contains("Iops") ? ctx.resolveOptionalInt(props, "Iops") : null;
        Integer throughput = retyped || written.contains("Throughput")
                ? ctx.resolveOptionalInt(props, "Throughput") : null;
        boolean modifies = differs(size, volume.getSize()) || differs(type, volume.getVolumeType())
                || differs(iops, volume.getIops()) || differs(throughput, volume.getThroughput());

        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("volumeId", volumeId)
                .put("volumeType", volume.getVolumeType()).put("iops", volume.getIops())
                .put("throughput", volume.getThroughput());
        Ec2Tags.snapshotOwned(snapshot, owned, tags, currentTags, r.getAttributes().get(TAG_KEYS_ATTR));
        CfnRollback.noteTagsAlone(snapshot, r, ctx);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undoInPlace(r), () -> {
            if (!ctx.leavesTags(r)) {
                Ec2Tags.reconcileOwned(ec2, region, volumeId, MovedTags.dropped(owned, tags),
                        ctx.givenTags(r, tags), currentTags);
            }
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
            if (modifies) {
                modify(region, volumeId, size, type, iops, throughput);
            }
        });
    }

    private static boolean differs(Object declared, Object current) {
        return declared != null && !declared.equals(current);
    }

    private void modify(String region, String volumeId, Integer size, String type, Integer iops, Integer throughput) {
        VolumeModification modification = ec2.modifyVolume(region, volumeId, size, type, iops, throughput, null, false);
        if ("failed".equals(modification.getModificationState())) {
            throw new AwsException("InternalFailure", modification.getStatusMessage(), 500);
        }
    }

    private void undoInPlace(StackResource r) {
        JsonNode before = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (before == null) {
            return;
        }
        String region = CfnRollback.snapshotText(before, "region");
        String volumeId = CfnRollback.snapshotText(before, "volumeId");
        if (!CfnRollback.takeTagsAlone(before)) {
            restorePerformance(region, volumeId, before);
        }
        Ec2Tags.restoreOwned(ec2, region, volumeId, r, TAG_KEYS_ATTR, before);
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private void restorePerformance(String region, String volumeId, JsonNode before) {
        Volume volume = volume(volumeId, region);
        String type = CfnRollback.snapshotText(before, "volumeType");
        int iops = JsonNodes.asInt(before.path("iops"), 0);
        Integer throughput = before.path("throughput").isNull() ? null : JsonNodes.asInt(before.path("throughput"), 0);
        if (!type.equals(volume.getVolumeType()) || iops != volume.getIops()
                || !Objects.equals(throughput, volume.getThroughput())) {
            modify(region, volumeId, null, type, TYPES_WITH_IOPS.contains(type) ? iops : null, throughput);
        }
    }

    /** Every property is create-only; a volume still attached can't be attached again, on AWS too. */
    private void attach(StackResource r, JsonNode props, ProvisionContext ctx) {
        String volumeId = ctx.resolveOptional(props, "VolumeId");
        String instanceId = ctx.resolveOptional(props, "InstanceId");
        try (EbsKeyUser.Scope keys = keyUser(access, ctx.region()).enter()) {
            ec2.attachVolume(ctx.region(), volumeId, instanceId, ctx.resolveOptional(props, "Device"));
        }
        r.setPhysicalId(volumeId + "|" + instanceId);
    }

    /** Whom the KMS keys of a stack's volumes are used as: who makes the stack's requests. */
    static EbsKeyUser keyUser(CfnResourceAccess access, String region) {
        return access.requester(region).map(EbsKeyUser::of).orElseGet(EbsKeyUser::unchecked);
    }

    /** The volume CreateVolume answered. EC2 asks for its key after that, and withdraws a volume that is refused it. */
    private Volume madeVolume(String volumeId, String region) {
        try {
            return volume(volumeId, region);
        } catch (AwsException e) {
            if (!"InvalidVolume.NotFound".equals(e.getErrorCode())) {
                throw e;
            }
            throw new AwsException("AccessDenied", "Volume " + volumeId + " does not exist: its KMS key cannot be used,"
                    + " or not by who makes the stack's requests.", 403);
        }
    }

    private Volume volume(String volumeId, String region) {
        return ec2.describeVolumes(region, List.of(volumeId), Map.of(), null, null).volumes().getFirst();
    }

    /**
     * Deletes the volume or attachment of the stack. {@code DeletionPolicy: Snapshot}: a volume is deleted only once
     * its snapshot is complete, and a snapshot that cannot be taken fails the delete and keeps it.
     */
    @Override
    public void delete(StackResource resource, String region) {
        String volumeId = resource.getPhysicalId();
        Volume volume = snapshotOwed(resource, region);
        if (volume != null) {
            takeFinalSnapshot(resource, volume, region);
        }
        delete(resource.getResourceType(), volumeId, region);
    }

    @Override
    public Map<String, JsonNode> deleteRequests(StackResource resource, String region) {
        Volume volume = snapshotOwed(resource, region);
        return volume == null ? Map.of() : Map.of("ec2:CreateSnapshot",
                MAPPER.createObjectNode().put("VolumeId", volume.getVolumeId()));
    }

    /** The volume the stack's delete of {@code resource} snapshots first, or null when it takes no snapshot. */
    private Volume snapshotOwed(StackResource resource, String region) {
        if (!VOLUME.equals(resource.getResourceType()) || !CfnFinalSnapshots.owed(resource)) {
            return null;
        }
        try {
            return volume(resource.getPhysicalId(), region);
        } catch (AwsException failure) {
            if (!"InvalidVolume.NotFound".equals(failure.getErrorCode())) {
                throw failure;
            }
            return null;
        }
    }

    /**
     * Takes the snapshot and notes its id, which EC2 makes up. One that an earlier attempt took is kept only while the
     * volume is being deleted, which nobody can write to any more. Otherwise a fresh one is taken, and only once that
     * is complete does the old one go.
     */
    private void takeFinalSnapshot(StackResource resource, Volume volume, String region) {
        String volumeId = volume.getVolumeId();
        String earlier = resource.getAttributes().get(FINAL_SNAPSHOT_ATTR);
        boolean taken = earlier != null && !ec2.describeSnapshots(region, List.of(), List.of(),
                Map.of("snapshot-id", List.of(earlier))).isEmpty();
        if (taken && "deleting".equals(volume.getState())) {
            LOG.debugv("Snapshot {0} of volume {1} is already taken", earlier, volumeId);
            return;
        }
        try {
            resource.getAttributes().put(FINAL_SNAPSHOT_ATTR, ec2.createFinalSnapshot(region, volumeId,
                    "Final snapshot of " + volumeId));
        } catch (AwsException failure) {
            throw CfnFinalSnapshots.refused("volume", volumeId, null, failure);
        }
        if (taken) {
            ec2.deleteSnapshot(region, earlier, false);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (VOLUME.equals(resourceType)) {
            CfnDeletes.safeDelete("volume", physicalId, () -> ec2.deleteVolume(region, physicalId),
                    "InvalidVolume.NotFound");
            return;
        }
        int separator = physicalId.indexOf('|');
        CfnDeletes.safeDelete("volume attachment", physicalId, () -> ec2.detachVolume(region,
                        physicalId.substring(0, separator), physicalId.substring(separator + 1), null, false),
                "InvalidVolume.NotFound", "InvalidVolume.NotAttached", "InvalidAttachment.NotFound",
                "InvalidInstanceID.NotFound");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        if (!ReplacementCleanup.rollback(resource, this::delete)) {
            undoInPlace(resource);
        }
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        SettledValues.carryFailedUndo(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }
}
