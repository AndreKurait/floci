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
}
