package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.services.cloudformation.CfnHandlerRequests;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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

    /**
     * How the tags of one resource are read, taken away and given, and how it gets back those it had before a failed
     * update, some of which its service may no longer take anew.
     */
    record Calls(Supplier<Map<String, String>> held, Consumer<List<String>> untag, Consumer<Map<String, String>> tag,
                 Consumer<Map<String, String>> putBack) {

        Calls(Supplier<Map<String, String>> held, Consumer<List<String>> untag, Consumer<Map<String, String>> tag) {
            this(held, untag, tag, tag);
        }
    }

    /**
     * Gives {@code resource} the tags of {@code props} where the update changes them. It comes last in an update, whose
     * other steps then need not undo it; when it fails itself, it puts back the tags it found.
     *
     * @param arn     what the calls name the resource by, its ARN for most
     * @param tagging the calls for that and the region it is given
     */
    static void move(StackResource resource, JsonNode props, ProvisionContext ctx, String arn,
                     BiFunction<String, String, Calls> tagging) {
        move(resource, ctx.resolveTags(props, property(resource)), ctx, arn, tagging);
    }

    /** As above, for {@code wanted} in place of the tags the template has. */
    static void move(StackResource resource, Map<String, String> wanted, ProvisionContext ctx, String arn,
                     BiFunction<String, String, Calls> tagging) {
        if (!ctx.leavesTags(resource)) {
            move(resource, wanted, owned(resource, ctx), ctx, arn, tagging);
        }
    }

    /** As above, for an update that is known to change the tags, of which the stack gave {@code owned}. */
    static void move(StackResource resource, Map<String, String> wanted, Set<String> owned, ProvisionContext ctx,
                     String arn, BiFunction<String, String, Calls> tagging) {
        Calls calls = tagging.apply(arn, ctx.region());
        move(resource, wanted, ctx.givenTags(resource, wanted), ctx, arn, tagging, calls, calls.held().get(), owned);
    }

    /** The keys of the tags that {@code resource} has from the stack. */
    static Set<String> owned(StackResource resource, ProvisionContext ctx) {
        return owned(resource, property(resource), ctx);
    }

    /** As above, for a type that has its tags in {@code property}. */
    static Set<String> owned(StackResource resource, String property, ProvisionContext ctx) {
        return Ec2Tags.ownedKeys(resource, KEYS_ATTR, property, ctx);
    }

    /**
     * Those of the tags {@code held} that an update to {@code wanted} may change, for a type that says itself which
     * requests that takes: not the ones given outside the stack.
     */
    static Map<String, String> touched(Map<String, String> held, Set<String> owned, Map<String, String> wanted) {
        Map<String, String> touched = new LinkedHashMap<>(held);
        touched.keySet().retainAll(Ec2Tags.touched(owned, wanted));
        return touched;
    }

    /** The keys of {@code owned}, the tags the stack gave, that the template {@code wanted} is of no longer has. */
    static Set<String> dropped(Collection<String> owned, Map<String, String> wanted) {
        Set<String> dropped = new LinkedHashSet<>(owned);
        dropped.removeAll(wanted.keySet());
        return dropped;
    }

    /**
     * As {@link #after}, for a type whose update takes the whole list of tags, so that those the template does not have
     * go, whoever gave them: the right to take one that the stack did not give is asked for here.
     */
    static Map<String, String> whole(StackResource resource, Map<String, String> held, Map<String, String> wanted,
                                     ProvisionContext ctx) {
        requireOthers(resource, held, wanted, ctx);
        return after(resource, held, wanted, ctx);
    }

    /** Requires what taking those of the tags {@code held} needs that neither the stack gave nor is {@code wanted}. */
    private static void requireOthers(StackResource resource, Map<String, String> held, Map<String, String> wanted,
                                      ProvisionContext ctx) {
        Set<String> others = new HashSet<>(held.keySet());
        others.removeIf(SystemTags::isSystem);
        others.removeAll(wanted.keySet());
        others.removeAll(owned(resource, ctx));
        if (!others.isEmpty()) {
            ctx.requireUntag(resource);
        }
    }

    /** What {@code resource} has of the tags {@code held} and {@code wanted} after the update that changes them. */
    static Map<String, String> after(StackResource resource, Map<String, String> held, Map<String, String> wanted,
                                     ProvisionContext ctx) {
        if (!ctx.onlyTakesTags(resource)) {
            return wanted;
        }
        Map<String, String> left = new LinkedHashMap<>(held);
        left.keySet().retainAll(wanted.keySet());
        return left;
    }

    /** Records that the stack gave {@code resource} the tags {@code given}, for a type that moves them itself. */
    static void record(StackResource resource, Map<String, String> given) {
        Ec2Tags.recordKeys(resource, KEYS_ATTR, given);
    }

    /**
     * As {@link #move}, for an update whose rollback puts nothing back, or gives the resource all of the previous
     * template again: it records no tags to put back.
     */
    static void moveForGood(StackResource resource, Map<String, String> wanted, ProvisionContext ctx, String arn,
                            BiFunction<String, String, Calls> tagging) {
        try {
            move(resource, wanted, ctx, arn, tagging);
        } finally {
            // Also where the tags could not be put back: a record of them alone would pass for the undo of the update.
            resource.getAttributes().remove(SNAPSHOT_ATTR);
        }
    }

    /** As {@link #moveAll}, for such an update. */
    static void moveAllForGood(StackResource resource, Map<String, String> wanted, ProvisionContext ctx, String arn,
                               BiFunction<String, String, Calls> tagging) {
        try {
            moveAll(resource, wanted, ctx, arn, tagging);
        } finally {
            // Also where the tags could not be put back: a record of them alone would pass for the undo of the update.
            resource.getAttributes().remove(SNAPSHOT_ATTR);
        }
    }

    /** The property that holds the tags of {@code resource}, which has them as a list or a map of its own. */
    private static String property(StackResource resource) {
        return CfnHandlerRequests.tagPointer(resource.getResourceType()).substring(1);
    }

    /**
     * As {@link #move}, for a type whose update takes away every tag the template does not have, whoever gave it. Only
     * the resource tells whether it has one that the stack did not give, so the right to take that is asked for here.
     */
    static void moveAll(StackResource resource, JsonNode props, ProvisionContext ctx, String arn,
                        BiFunction<String, String, Calls> tagging) {
        moveAll(resource, ctx.resolveTags(props, property(resource)), ctx, arn, tagging);
    }

    /** As above, for {@code wanted} in place of the tags the template has. */
    static void moveAll(StackResource resource, Map<String, String> wanted, ProvisionContext ctx, String arn,
                        BiFunction<String, String, Calls> tagging) {
        if (!ctx.leavesTags(resource)) {
            Calls calls = tagging.apply(arn, ctx.region());
            Map<String, String> held = calls.held().get();
            Set<String> owned = held.keySet().stream()
                    .filter(key -> !SystemTags.isSystem(key)).collect(Collectors.toSet());
            requireOthers(resource, held, wanted, ctx);
            if (!held.entrySet().containsAll(wanted.entrySet()) && ctx.onlyTakesTags(resource)) {
                ctx.requireTag(resource);
            }
            move(resource, wanted, wanted, ctx, arn, tagging, calls, held, owned);
        }
    }

    /**
     * The tags {@code props} has, where the update in flight changes them and an earlier one recorded what the stack
     * gave: for {@link #keep}, before the update writes anything. Null for a type whose tags have no property of their
     * own, which records them itself.
     */
    static Map<String, String> given(StackResource resource, JsonNode props, ProvisionContext ctx) {
        return resource.getAttributes().containsKey(KEYS_ATTR) && !ctx.leavesTags(resource)
                && CfnHandlerRequests.tagPointer(resource.getResourceType()) != null
                ? ctx.resolveTags(props, property(resource)) : null;
    }

    /**
     * Has the record name {@code given}, which may be null for no change: an update that made the resource anew gave it
     * its tags then, and {@link #move} was not called. The record would still be that of the resource before.
     */
    static void keep(StackResource resource, Map<String, String> given) {
        if (given != null) {
            Ec2Tags.recordKeys(resource, KEYS_ATTR, given);
        }
    }

    /** @param given those of the tags {@code wanted} that the resource gets where it does not have them */
    private static void move(StackResource resource, Map<String, String> wanted, Map<String, String> given,
                             ProvisionContext ctx, String arn, BiFunction<String, String, Calls> tagging, Calls calls,
                             Map<String, String> held, Set<String> owned) {
        ObjectNode snapshot = JacksonConfig.jsonMapper().createObjectNode().put("arn", arn)
                .put("region", ctx.region());
        CfnRollback.putTagSnapshot(snapshot, Ec2Tags.touched(owned, wanted), held);
        snapshot.put("ownedKeys", resource.getAttributes().get(KEYS_ATTR));
        resource.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(resource, ctx, false, () -> { }, () -> restore(resource, tagging),
                () -> CfnRollback.reconcileTags(held, dropped(owned, wanted), given, calls.untag(), calls.tag()));
        Ec2Tags.recordKeys(resource, KEYS_ATTR, wanted);
    }

    /**
     * Whether {@code resource} has what {@link #restore} puts back, for a type whose update of the tags alone records
     * nothing else.
     */
    static boolean recorded(StackResource resource) {
        return resource.getAttributes().containsKey(SNAPSHOT_ATTR);
    }

    /**
     * Puts back the tags {@link #move} found.
     *
     * @return whether the update was to move any, also where the resource had them already
     */
    static boolean restore(StackResource resource, BiFunction<String, String, Calls> tagging) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        Calls calls = tagging.apply(CfnRollback.snapshotText(snapshot, "arn"),
                CfnRollback.snapshotText(snapshot, "region"));
        CfnRollback.reconcileTags(calls.held().get(), CfnRollback.snapshotTagKeys(snapshot),
                CfnRollback.snapshotTags(snapshot), calls.untag(), calls.putBack());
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
