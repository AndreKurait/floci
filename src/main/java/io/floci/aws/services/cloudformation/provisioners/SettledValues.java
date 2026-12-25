package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.Digests;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.Map;

/**
 * A digest of the values a resource's last create or update gave it. The value of another resource, a nested stack or
 * another stack can change under a template that stays the same, where {@link ProvisionContext#writes} sees nothing:
 * an update has nothing to do only when the digest is the same too.
 */
final class SettledValues {

    private static final String ATTR = "__FlociSettledValues";

    private SettledValues() {
    }

    static String digest(JsonNode props, ProvisionContext ctx) {
        // Null for a resource without Properties.
        return Digests.sha256Hex(String.valueOf(ctx.engine().resolveNodeOmittingNoValue(props)));
    }

    static boolean unchanged(StackResource resource, JsonNode props, String digest, ProvisionContext ctx) {
        String type = resource.getResourceType();
        return !ctx.writes(type, props) && !ctx.changes(type, props).requiresReplacement()
                && digest.equals(resource.getAttributes().get(ATTR));
    }

    static void record(StackResource resource, String digest) {
        resource.getAttributes().put(ATTR, digest);
    }

    /** The attributes but for the digest, which an undo drops also where it had nothing to put back. */
    static Map<String, String> without(StackResource resource) {
        Map<String, String> attributes = new HashMap<>(resource.getAttributes());
        attributes.remove(ATTR);
        return attributes;
    }

    /** After a rollback the resource has other values than the last ones recorded. */
    static void forget(StackResource resource) {
        resource.getAttributes().remove(ATTR);
    }

    /**
     * For {@code mergeFailedUpdateResourceTracking}: carries the update snapshot of a failed update whose own undo did
     * not complete onto the previous resource, which the engine restores. The resource then has some of the new values
     * and the previous record still holds the digest of the earlier ones, so a rollback that skips the resource, and
     * with it {@code rollbackUpdate}, would leave an update to the earlier values nothing to write.
     */
    static void carryFailedUndo(StackResource previous, StackResource attempted, String snapshotAttr) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, snapshotAttr);
        if (attempted.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)) {
            forget(previous);
        }
    }
}
