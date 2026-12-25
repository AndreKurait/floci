package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.kinesisvideo.KinesisVideoService;
import io.floci.aws.services.kinesisvideo.model.KinesisVideoStream;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions the streams of Amazon Kinesis Video Streams. */
@ApplicationScoped
public class KinesisVideoCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String STREAM = "AWS::KinesisVideo::Stream";
    private static final int NAME_MAX = 256;

    private final KinesisVideoService kinesisVideo;
    private final RegionResolver regionResolver;

    @Inject
    public KinesisVideoCfnProvisioner(KinesisVideoService kinesisVideo, RegionResolver regionResolver) {
        this.kinesisVideo = kinesisVideo;
        this.regionResolver = regionResolver;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(STREAM);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(STREAM, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String region = ctx.region();
        String device = text(values, "DeviceName");
        String media = text(values, "MediaType");
        Integer retention = number(values, "DataRetentionInHours");
        if (creates) {
            String named = text(values, "Name");
            String name = named != null ? named : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false);
            create(STREAM, name, "ResourceInUseException", () -> kinesisVideo.createStream(region, ctx.accountId(),
                    new KinesisVideoService.CreateStreamRequest(name, device, media, text(values, "KmsKeyId"),
                            retention, tags)));
            r.setPhysicalId(name);
        } else {
            // UpdateDataRetention is an action of its own, so each of the two runs only where the update changes it.
            boolean describes = !ctx.leaves(STREAM, props, "DeviceName", "MediaType");
            boolean retains = !ctx.leaves(STREAM, props, "DataRetentionInHours");
            change(r, stream(r.getPhysicalId(), region).streamArn(), tags, ctx, () -> update(r.getPhysicalId(),
                    describes ? device : null, describes ? media : null, retains ? retention : null, region));
        }
        r.getAttributes().put("Arn", stream(r.getPhysicalId(), region).streamArn());
        settle(r, tags, digest);
    }

    private void update(String name, String device, String media, Integer retention, String region) {
        String account = regionResolver.getAccountId();
        if (device != null || media != null) {
            kinesisVideo.updateStream(region, account, name, null, stream(name, region).version(), device, media);
        }
        KinesisVideoStream now = stream(name, region);
        if (retention != null && retention != now.dataRetentionInHours()) {
            kinesisVideo.updateDataRetention(region, account, name, null, now.version(),
                    retention - now.dataRetentionInHours());
        }
    }

    private KinesisVideoStream stream(String name, String region) {
        return kinesisVideo.describeStream(region, regionResolver.getAccountId(), name, null);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return stream(physicalId, region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        kinesisVideo.restoreStream(region, regionResolver.getAccountId(),
                MAPPER.convertValue(held, KinesisVideoStream.class));
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return kinesisVideo.describeStream(region, regionResolver.getAccountId(), null, arn).tags();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        kinesisVideo.tagStream(region, regionResolver.getAccountId(), null, arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        kinesisVideo.untagStream(region, regionResolver.getAccountId(), null, arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> kinesisVideo.deleteStream(region,
                regionResolver.getAccountId(), stream(physicalId, region).streamArn(), null),
                "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
