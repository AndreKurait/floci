package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.Digests;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * What a policy resource wrote to its targets, so that taking the policy off again leaves what another resource of
 * the stack took over.
 *
 * <p>A policy resource has no entity of its own: it sets a policy on a topic, a queue, a bucket, a role. When a stack
 * update moves a target from one policy resource to a new one, the new resource writes first and the old one is
 * deleted after, so an unconditional clear on delete takes the new policy off, a Deny in it too.
 *
 * <p>A resource keeps a claim for each target it wrote: the target's key and a digest of the document. Before a
 * resource takes a policy off a target, it asks the other resources of its stack whether one of them claims the
 * target with the document the target holds now. If one does, the policy is that resource's and stays. In every other
 * case the policy goes, also when somebody edited it since: the stack no longer has a resource that owns it, and
 * CloudFormation takes off what a resource put there. A resource with no peers, or whose peers kept no claims (they
 * were stored before claims were kept), takes the policy off as it always did.
 *
 * <p>Two resources that wrote the same document claim the same thing: the delete of the first leaves what the second
 * has, and the delete of the second takes it off.
 *
 * <p>The types of which a stack can have several for one target go further ({@link #clearUnlessLastApplied}): while
 * another resource of the stack claims the target, whatever document it names, the target keeps the policy it has.
 *
 * <p>Other resources that attach something to an entity claim it by its key alone ({@link #isClaimed}), as a second
 * resource can name the same: a security group rule, a subscription, a listener's certificate, an LF-Tag.
 */
final class CfnWrittenPolicy {

    /** The attribute holding a resource's claims, one line for each target: the digest, a tab, the key. */
    static final String CLAIMS_ATTR = "__FlociPolicyClaims";

    /**
     * The claims a resource had before an update moved it to another target, until that update is over: the policy it
     * wrote is still on the target it leaves, and another resource of the stack may write over it.
     */
    static final String LEFT_CLAIMS_ATTR = "__FlociPolicyClaimsLeft";

    /**
     * The prefix of the mark a topic keeps for a subscription its own list made, followed by the subscription's ARN.
     * A topic stored before it claimed what its list names has these marks and no claims, and the mark names the
     * subscription as a claim would.
     */
    static final String INLINE_SUBSCRIPTION_MARK = "__FlociInlineSubscription:";

    private static final Logger LOG = Logger.getLogger(CfnWrittenPolicy.class);

    private CfnWrittenPolicy() {
    }

    /** The digest of {@code policy} as a claim keeps it: its SHA-256, an absent policy as an empty one. */
    static String digest(String policy) {
        return Digests.sha256Hex(policy == null ? "" : policy);
    }

    /** Records that the resource wrote {@code policy} to each of {@code keys}, and nothing else. */
    static void claim(Map<String, String> attributes, Collection<String> keys, String policy) {
        String digest = digest(policy);
        claim(attributes, keys.stream().map(key -> digest + "\t" + key).toList());
    }

    /** As above, for what has a value of its own under each key. */
    static void claim(Map<String, String> attributes, Map<String, String> written) {
        claim(attributes, written.entrySet().stream()
                .map(entry -> digest(entry.getValue()) + "\t" + entry.getKey()).toList());
    }

    private static void claim(Map<String, String> attributes, List<String> claims) {
        if (claims.isEmpty()) {
            attributes.remove(CLAIMS_ATTR);
        } else {
            attributes.put(CLAIMS_ATTR, String.join("\n", claims));
        }
    }

    /**
     * The key of the inline policy a role, user or group holds under a name ({@code kind} is {@code Role},
     * {@code User} or {@code Group}), shared by every resource type that puts one so each sees the other's claim.
     */
    static String inlinePolicyKey(String kind, String principal, String policyName) {
        return "iam:" + kind + ":" + principal + ":" + policyName;
    }

    /**
     * The resources among {@code stackResources} that may claim what {@code resource} would take off: those still in
     * the stack other than itself that kept claims, or the marks of a topic that kept none. A resource is itself by
     * its logical id, since the stack hands out copies of its resources, and a copy of this one must not count as
     * its own peer. What a rollback could not delete is another one than the resource made anew under its logical id.
     */
    static List<StackResource> claimingPeers(StackResource resource, Collection<StackResource> stackResources) {
        return stackResources.stream()
                .filter(peer -> !(Objects.equals(peer.getLogicalId(), resource.getLogicalId())
                        && isUndeleted(peer) == isUndeleted(resource))
                        && !"DELETE_COMPLETE".equals(peer.getStatus())
                        && peer.getAttributes() != null && (peer.getAttributes().containsKey(CLAIMS_ATTR)
                        || peer.getAttributes().keySet().stream()
                        .anyMatch(key -> key.startsWith(INLINE_SUBSCRIPTION_MARK))))
                .toList();
    }

    private static boolean isUndeleted(StackResource resource) {
        return resource.getAttributes() != null
                && resource.getAttributes().containsKey(CfnRollback.UNDELETED_CREATE_ATTR);
    }

    /**
     * The attributes of the other resources of the stack as this deployment has them, for a provision that takes a
     * policy off a target the resource no longer lists.
     */
    static List<Map<String, String>> peersOf(ProvisionContext ctx, StackResource resource) {
        List<Map<String, String>> peers = ctx.engine().attributesOfOtherResources(resource.getLogicalId());
        return peers == null ? List.of() : peers;
    }

    /** The attributes of the peers. */
    static List<Map<String, String>> attributesOf(Collection<StackResource> peers) {
        return peers.stream().map(StackResource::getAttributes).toList();
    }

    /** The digests of the documents the peers say they wrote to {@code key}. */
    static Set<String> claimed(Collection<Map<String, String>> peers, String key) {
        Set<String> digests = new HashSet<>();
        String suffix = "\t" + key;
        for (Map<String, String> peer : peers) {
            Stream.of(CLAIMS_ATTR, LEFT_CLAIMS_ATTR).map(peer::get).filter(Objects::nonNull).flatMap(String::lines)
                    .filter(line -> line.endsWith(suffix))
                    .forEach(line -> digests.add(line.substring(0, line.length() - suffix.length())));
        }
        return digests;
    }

    /**
     * Whether one of the peers claims {@code key}, whatever document it names, or carries the mark of a topic that
     * made the subscription {@code key} names.
     */
    static boolean isClaimed(Collection<Map<String, String>> peers, String key) {
        return !claimed(peers, key).isEmpty()
                || peers.stream().anyMatch(peer -> peer.containsKey(INLINE_SUBSCRIPTION_MARK + key));
    }

    /** Whether a target holding {@code current} holds a document one of the {@code claimed} digests names. */
    static boolean holdsClaimed(Set<String> claimed, String current) {
        return claimed.contains(digest(current));
    }

    /**
     * Runs {@code clear} unless a peer claims {@code key} with the document the target holds now. The target is read
     * only when a peer claims the key at all. A target that is gone is as cleared as it can be: {@code goneCodes} are
     * the error codes that say so, as for {@link CfnDeletes#safeDelete}.
     *
     * @param what what is cleared, for the log
     * @param target the topic, queue or bucket
     * @param key the claim key of the target
     * @param peers the attributes of the other resources of the stack
     * @param current reads the policy the target holds now
     * @param clear takes the policy off
     */
    static void clearUnlessClaimed(String what, String target, String key, Collection<Map<String, String>> peers,
                                   Supplier<String> current, Runnable clear, String... goneCodes) {
        Set<String> claimed = claimed(peers, key);
        CfnDeletes.safeDelete(what, target, () -> {
            if (!claimed.isEmpty() && holdsClaimed(claimed, current.get())) {
                LOG.debugv("{0} {1} holds a policy another resource of the stack wrote, left as it is", what, target);
            } else {
                clear.run();
            }
        }, goneCodes);
    }

    /**
     * Runs {@code clear} unless a peer claims {@code key}, whatever the target holds: for a type of which a stack can
     * have several for one target, which must not lose its policy while one of them is left. A policy that the resource
     * with the attributes {@code own} wrote, and no peer, is the one applied last, which CloudFormation does not
     * delete then: {@link CfnExceptions#lastAppliedPolicy} is thrown.
     */
    static void clearUnlessShared(String what, String target, String key, Map<String, String> own,
                                  Collection<Map<String, String>> peers, Supplier<String> current, Runnable clear,
                                  String... goneCodes) {
        if (!clearUnlessLastApplied(what, target, key, own, peers, current, clear, goneCodes)) {
            throw CfnExceptions.lastAppliedPolicy();
        }
    }

    /**
     * As {@link #clearUnlessShared}, but false where that refuses, for a resource with several targets: it goes through
     * them all, so that none of them keeps a policy the stack has no resource for, and is refused after that.
     */
    static boolean clearUnlessLastApplied(String what, String target, String key, Map<String, String> own,
                                          Collection<Map<String, String>> peers, Supplier<String> current,
                                          Runnable clear, String... goneCodes) {
        Set<String> claimed = claimed(peers, key);
        AtomicBoolean lastApplied = new AtomicBoolean();
        CfnDeletes.safeDelete(what, target, () -> {
            if (claimed.isEmpty()) {
                clear.run();
                return;
            }
            String held = current.get();
            lastApplied.set(holdsClaimed(claimed(List.of(own), key), held) && !holdsClaimed(claimed, held));
            LOG.debugv("{0} {1} is that of another policy of the stack, too, left as it is", what, target);
        }, goneCodes);
        return !lastApplied.get();
    }

    /**
     * Whether every target that {@code resource} shares with one of {@code peers} is also that of one that
     * {@code goes} later, so the policy goes with that one. False where it shares none.
     */
    static boolean goesWithPeers(StackResource resource, Collection<StackResource> peers,
                                 Predicate<StackResource> goes) {
        List<Map<String, String>> all = attributesOf(peers);
        List<Map<String, String>> later = attributesOf(peers.stream().filter(goes).toList());
        List<String> shared = resource.getAttributes().getOrDefault(CLAIMS_ATTR, "").lines()
                .map(line -> line.substring(line.indexOf('\t') + 1)).filter(key -> isClaimed(all, key)).toList();
        return !shared.isEmpty() && shared.stream().allMatch(key -> isClaimed(later, key));
    }
}
