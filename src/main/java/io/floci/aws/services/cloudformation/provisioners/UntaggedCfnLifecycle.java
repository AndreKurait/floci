package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;

import java.util.List;
import java.util.Map;

/**
 * As {@link InPlaceCfnLifecycle}, for the types without tags and for those whose tags are part of the definition
 * {@link #held} gives, so that nothing keeps them apart.
 */
abstract class UntaggedCfnLifecycle extends InPlaceCfnLifecycle {

    @Override
    final Map<String, String> heldTags(String arn, String region) {
        return Map.of();
    }

    @Override
    final void tag(String arn, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("The type has no tags apart from its definition");
    }

    @Override
    final void untag(String arn, List<String> keys, String region) {
        throw new UnsupportedOperationException("The type has no tags apart from its definition");
    }

    /** Runs {@code write}, which changes the resource where it is. A failure puts back what it had. */
    void change(StackResource r, ProvisionContext ctx, Runnable write) {
        change(r, null, Map.of(), ctx, write);
    }

    /**
     * As above, for a type that gives its tags with {@link MovedTags} in {@code tags}. An update of the tags alone runs
     * nothing else, and its rollback puts back what that records: the rest stays as it is by then.
     */
    void change(StackResource r, ProvisionContext ctx, Runnable write, Runnable tags) {
        if (ctx.changesTagsAlone(r)) {
            tags.run();
            return;
        }
        change(r, ctx, () -> {
            write.run();
            tags.run();
        });
    }
}
