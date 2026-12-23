package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.Digests;
import org.jboss.logging.Logger;

import java.util.function.Supplier;

/**
 * What a policy resource wrote to its targets, so that taking the policy off again takes off only that.
 *
 * <p>A policy resource has no entity of its own: it sets a policy on a topic, a queue, a bucket. When a stack update
 * moves a target from one policy resource to a new one, the new resource writes first and the old one is deleted
 * after, so an unconditional clear on delete takes the new policy off, a Deny in it too. A resource records the
 * policy it wrote as a digest in its attributes, and clears a target only while the target still holds a policy
 * with that digest. A resource from before the record was kept has none and clears as it always did.
 *
 * <p>Two resources that wrote the same document cannot be told apart: the delete of the first clears what the
 * second wrote, as CloudFormation does.
 */
final class CfnWrittenPolicy {

    private static final Logger LOG = Logger.getLogger(CfnWrittenPolicy.class);

    private CfnWrittenPolicy() {
    }

    /** The record of {@code policy} a resource keeps in an attribute: its SHA-256, an absent policy as an empty one. */
    static String record(String policy) {
        return Digests.sha256Hex(policy == null ? "" : policy);
    }

    /** Whether a target holding {@code current} holds what {@code recorded} names; a missing record holds anything. */
    static boolean holds(String recorded, String current) {
        return recorded == null || recorded.equals(record(current));
    }

    /**
     * Runs {@code clear} unless the target holds a policy other than the one {@code recorded} names. A target that
     * is gone is as cleared as it can be: {@code goneCodes} are the error codes that say so, as for
     * {@link CfnDeletes#safeDelete}.
     *
     * @param what what is cleared, for the log
     * @param target the topic, queue or bucket
     * @param recorded the digest the resource recorded, or null for a resource from before it was recorded
     * @param current reads the policy the target holds now
     * @param clear takes the policy off
     */
    static void clearIfHeld(String what, String target, String recorded, Supplier<String> current, Runnable clear,
                            String... goneCodes) {
        CfnDeletes.safeDelete(what, target, () -> {
            if (recorded == null || holds(recorded, current.get())) {
                clear.run();
            } else {
                LOG.debugv("{0} {1} holds a policy this resource did not write, left as it is", what, target);
            }
        }, goneCodes);
    }
}
