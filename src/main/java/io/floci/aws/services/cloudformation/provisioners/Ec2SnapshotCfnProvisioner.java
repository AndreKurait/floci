package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2BlockPublicAccessService;
import io.floci.aws.services.ec2.Ec2BlockPublicAccessService.Setting;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * EBS snapshots, whose physical ID is their ARN, and the Region's block public access setting for them, whose physical
 * ID is the account.
 */
@ApplicationScoped
public class Ec2SnapshotCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String SNAPSHOT = "AWS::EC2::Snapshot";
    private static final String BLOCK_PUBLIC_ACCESS = "AWS::EC2::SnapshotBlockPublicAccess";
    private static final Duration COPY = Duration.ofMinutes(15);

    private final Ec2Service ec2;
    private final Ec2BlockPublicAccessService blockPublicAccess;

    @Inject
    public Ec2SnapshotCfnProvisioner(Ec2Service ec2, Ec2BlockPublicAccessService blockPublicAccess) {
        this.ec2 = ec2;
        this.blockPublicAccess = blockPublicAccess;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SNAPSHOT, BLOCK_PUBLIC_ACCESS);
    }

    /** The setting is always there, so a create writes over it, also over what another resource of the stack set. */
    @Override
    public boolean writesOverExisting(String resourceType) {
        return BLOCK_PUBLIC_ACCESS.equals(resourceType);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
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
            case SNAPSHOT -> snapshot(r, values, tags, creates, ctx);
            case BLOCK_PUBLIC_ACCESS -> blockPublicAccess(r, text(values, "State"), creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void snapshot(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        String region = ctx.region();
        List<Tag> newTags = Ec2Tags.validatedTags(tags);
        if (creates) {
            Ec2Service.validateNewResourceTags(newTags);
            String id = ec2.createSnapshot(region, text(values, "VolumeId"), text(values, "Description"), newTags,
                    false).getSnapshotId();
            r.setPhysicalId(AwsArnUtils.Arn.of("ec2", region, "", Ec2ResourceType.SNAPSHOT.prefix() + id).toString());
            awaitCompleted(region, id);
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> { });
        }
        Snapshot made = find(region, id(r.getPhysicalId()));
        r.getAttributes().put("Arn", r.getPhysicalId());
        r.getAttributes().put("SnapshotId", made.getSnapshotId());
        r.getAttributes().put("Encrypted", String.valueOf(made.isEncrypted()));
        if (made.getKmsKeyId() != null) {
            r.getAttributes().put("KmsKeyId", made.getKmsKeyId());
        }
        r.getAttributes().put("OwnerId", made.getOwnerId());
        r.getAttributes().put("Progress", made.getProgress());
        r.getAttributes().put("StartTime", made.getStartTime().toString());
        r.getAttributes().put("State", made.getState());
        r.getAttributes().put("StorageTier", "standard");
        r.getAttributes().put("VolumeSize", String.valueOf(made.getVolumeSize()));
    }

    private void awaitCompleted(String region, String id) {
        Instant deadline = Instant.now().plus(COPY);
        Snapshot snapshot = find(region, id);
        while (!"completed".equals(snapshot.getState())) {
            if ("error".equals(snapshot.getState()) || Instant.now().isAfter(deadline)) {
                throw new AwsException("NotStabilized", "The snapshot " + id + " was not completed: it is "
                        + snapshot.getState() + ".", 400);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for the snapshot " + id, e);
            }
            snapshot = find(region, id);
        }
    }

    private Snapshot find(String region, String id) {
        return ec2.describeSnapshots(region, List.of(id), List.of(), Map.of()).getFirst();
    }

    private static String id(String arn) {
        return AwsArnUtils.resourceIfArnFor(arn, "ec2", Ec2ResourceType.SNAPSHOT.typeName()).orElse(arn);
    }

    private void blockPublicAccess(StackResource r, String state, boolean creates, ProvisionContext ctx) {
        Runnable enable = () -> blockPublicAccess.enable(Setting.SNAPSHOT, ctx.region(), state);
        if (creates) {
            r.setPhysicalId(ctx.accountId());
            takeOver(r, null, Map.of(), ctx, enable);
        } else {
            change(r, null, Map.of(), ctx, enable);
        }
        r.getAttributes().put("AccountId", r.getPhysicalId());
    }

    /** A snapshot's own settings never change in place. */
    @Override
    Object held(String resourceType, String physicalId, String region) {
        return BLOCK_PUBLIC_ACCESS.equals(resourceType) ? blockPublicAccess.getState(Setting.SNAPSHOT, region) : null;
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (!BLOCK_PUBLIC_ACCESS.equals(resourceType)) {
            return;
        }
        String state = held.stringValue();
        if (Ec2BlockPublicAccessService.UNBLOCKED.equals(state)) {
            blockPublicAccess.disable(Setting.SNAPSHOT, region);
        } else {
            blockPublicAccess.enable(Setting.SNAPSHOT, region, state);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return Ec2Tags.current(ec2, region, id(arn));
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ec2.createTags(region, List.of(id(arn)), Ec2Tags.validatedTags(tags));
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ec2.deleteTags(region, List.of(id(arn)), keys.stream().map(key -> new Tag(key, null)).toList());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (BLOCK_PUBLIC_ACCESS.equals(resourceType)) {
            blockPublicAccess.disable(Setting.SNAPSHOT, region);
        } else {
            CfnDeletes.safeDelete(resourceType, physicalId, () -> ec2.deleteSnapshot(region, id(physicalId), false),
                    "InvalidSnapshot.NotFound");
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
