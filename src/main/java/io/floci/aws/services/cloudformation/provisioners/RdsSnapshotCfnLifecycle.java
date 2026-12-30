package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

/** What the RDS snapshot types share: a snapshot is known by its ARN, and an update changes its tags alone. */
abstract class RdsSnapshotCfnLifecycle extends RdsCfnLifecycle {

    /** Takes a snapshot of {@code source} and publishes it. */
    abstract void take(StackResource r, String identifier, String source, Map<String, String> tags, String region);

    /** Publishes the snapshot RDS holds as {@code identifier}. */
    abstract void publish(StackResource r, String identifier, String region);

    void provisionSnapshot(StackResource r, String identifier, String source, Map<String, String> tags,
                           PropertyChanges changes, ProvisionContext ctx) {
        if (ctx.isUpdate() && !isStub(r, ctx) && !changes.requiresReplacement()) {
            String arn = ctx.priorPhysicalId();
            updateInPlace(r, ctx, arn, arn, rds().storedTags(arn), tags, () -> publish(r, name(arn), ctx.region()));
        } else {
            take(r, identifier, source, tags, ctx.region());
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    @Override
    void recordSettings(String arn, String region, ObjectNode snapshot) {
        // The tags are all that an update changes.
    }

    @Override
    String restoreSettings(String arn, String region, JsonNode snapshot) {
        return arn;
    }
}
