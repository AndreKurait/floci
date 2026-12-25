package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The tags of a resource that an update keeps, for a type whose service has actions of their own for them. The update
 * moves them from those of the previous template to those of this one, and its rollback puts back the ones it found. A
 * tag that neither template has, one given outside the stack, stays throughout.
 */
final class MovedTags {

    /**
     * The tags the update in flight may have changed, as they were, with the resource's ARN and region. It is dropped
     * and carried over with what the undo of the update needs ({@link CfnHandlerWork}).
     */
    static final String SNAPSHOT_ATTR = "__FlociMovedTags";
    /** The keys the stack gave last, for an update that has no previous template to tell. */
    private static final String KEYS_ATTR = "__FlociMovedTagKeys";

    private MovedTags() {
    }

    /** How the tags of one resource are read, taken away and given. */
    record Calls(Supplier<Map<String, String>> held, Consumer<List<String>> untag, Consumer<Map<String, String>> tag) {
    }

    /**
     * Gives {@code resource} the tags of {@code props} where the update changes them. It comes last in an update, whose
     * other steps then need not undo it; when it fails itself, it puts back the tags it found.
     *
     * @param tagging the calls for the ARN and the region it is given
     */
    static void move(StackResource resource, JsonNode props, ProvisionContext ctx, String arn,
                     BiFunction<String, String, Calls> tagging) {
        if (!ctx.leavesTags(resource)) {
            Calls calls = tagging.apply(arn, ctx.region());
            move(resource, props, ctx, arn, tagging, calls, calls.held().get(),
                    Ec2Tags.ownedKeys(resource, KEYS_ATTR, ctx));
        }
    }

    /** As {@link #move}, for a type whose update takes away every tag the template does not have, whoever gave it. */
    static void moveAll(StackResource resource, JsonNode props, ProvisionContext ctx, String arn,
                        BiFunction<String, String, Calls> tagging) {
        if (!ctx.leavesTags(resource)) {
            Calls calls = tagging.apply(arn, ctx.region());
            Map<String, String> held = calls.held().get();
            move(resource, props, ctx, arn, tagging, calls, held, held.keySet().stream()
                    .filter(key -> !key.startsWith("aws:")).collect(Collectors.toSet()));
        }
    }

    private static void move(StackResource resource, JsonNode props, ProvisionContext ctx, String arn,
                             BiFunction<String, String, Calls> tagging, Calls calls, Map<String, String> held,
                             Set<String> owned) {
        Map<String, String> wanted = ctx.resolveTags(props, "Tags");
        if (!Ec2Tags.changesOwned(owned, wanted, held)) {
            return;
        }
        ObjectNode snapshot = JacksonConfig.jsonMapper().createObjectNode().put("arn", arn)
                .put("region", ctx.region());
        CfnRollback.putTagSnapshot(snapshot, Ec2Tags.touched(owned, wanted), held);
        snapshot.put("ownedKeys", resource.getAttributes().get(KEYS_ATTR));
        resource.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(resource, ctx, false, () -> { }, () -> restore(resource, tagging),
                () -> CfnRollback.reconcileTags(held, owned, wanted, calls.untag(), calls.tag()));
        Ec2Tags.recordKeys(resource, KEYS_ATTR, wanted);
    }

    /**
     * Puts back the tags {@link #move} found.
     *
     * @return whether the update had moved any
     */
    static boolean restore(StackResource resource, BiFunction<String, String, Calls> tagging) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        Calls calls = tagging.apply(CfnRollback.snapshotText(snapshot, "arn"),
                CfnRollback.snapshotText(snapshot, "region"));
        CfnRollback.reconcileTags(calls.held().get(), CfnRollback.snapshotTagKeys(snapshot),
                CfnRollback.snapshotTags(snapshot), calls.untag(), calls.tag());
        String owned = CfnRollback.snapshotText(snapshot, "ownedKeys");
        if (owned == null) {
            resource.getAttributes().remove(KEYS_ATTR);
        } else {
            resource.getAttributes().put(KEYS_ATTR, owned);
        }
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }
}
