package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * What the targets of a policy resource had when the stack was last stable, for the types of which a stack can have
 * several for one target ({@link CfnWrittenPolicy}).
 *
 * <p>The first resource that changes a target after that keeps what it finds, and any later one has it from that
 * resource. Failed updates that are left as they are add to it, and RollbackStack puts it back: the policy of a
 * resource that goes back, or none once a new one is deleted, need not be what the target had.
 *
 * <p>A resource keeps it in {@link CfnRollback#STABLE_POLICIES_ATTR}, by claim key, with the digests of what it wrote
 * to the target since. The attribute goes once the stack is stable again.
 */
final class CfnStablePolicies {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private CfnStablePolicies() {
    }

    /**
     * A target and what it had, null for no policy. {@code outside} when no resource of the stack had written that:
     * a policy put by hand, or one that a resource left there as it dropped the target.
     */
    record Kept(String key, String target, String policy, boolean outside) {
    }

    /**
     * Keeps {@code held}, which {@code r} finds on the target as it is about to change it, unless {@code r} or one of
     * its {@code peers} has kept what was there before an earlier change.
     */
    static void keep(StackResource r, String key, String target, String held,
                     Collection<Map<String, String>> peers) {
        ObjectNode kept = read(r.getAttributes());
        if (kept.has(key)) {
            return;
        }
        ObjectNode earlier = peers.stream().map(peer -> read(peer).get(key)).filter(Objects::nonNull).findFirst()
                .map(entry -> (ObjectNode) entry.deepCopy())
                .orElseGet(() -> MAPPER.createObjectNode().put("policy", held)
                        .put("outside", isFromOutside(key, held, r.getAttributes(), peers)));
        kept.set(key, earlier.put("target", target).put("wrote", ""));
        r.getAttributes().put(CfnRollback.STABLE_POLICIES_ATTR, kept.toString());
    }

    /**
     * What a create finds on a target that a peer has a policy for, for the rollback of the create to put back: none as
     * well, or one from outside the stack.
     */
    static ObjectNode found(StackResource r, String key, String held, Collection<Map<String, String>> peers) {
        return MAPPER.createObjectNode().put("previous", held)
                .put("outside", isFromOutside(key, held, r.getAttributes(), peers));
    }

    /**
     * Whether the rollback of a create is to put back what it {@link #found}: not the policy of a peer that has another
     * one by now, or that is gone.
     */
    static boolean isStillToPutBack(JsonNode found, String key, Collection<StackResource> peers) {
        String previous = CfnRollback.snapshotText(found, "previous");
        // A record of an earlier version does not say whose the policy was.
        return previous == null || JsonNodes.asBoolean(found.path("outside"), true) || CfnWrittenPolicy.holdsClaimed(
                CfnWrittenPolicy.claimed(CfnWrittenPolicy.attributesOf(peers), key), previous);
    }

    /** Whether neither the resource with the attributes {@code own} nor a peer wrote {@code policy}, null for none. */
    private static boolean isFromOutside(String key, String policy, Map<String, String> own,
                                 Collection<Map<String, String>> peers) {
        return !CfnWrittenPolicy.holdsClaimed(CfnWrittenPolicy.claimed(peers, key), policy)
                && !CfnWrittenPolicy.holdsClaimed(CfnWrittenPolicy.claimed(List.of(own), key), policy);
    }

    /** Adds {@code policy} to what {@code r} wrote to a target it keeps the earlier policy of. */
    static void wrote(StackResource r, String key, String policy) {
        ObjectNode kept = read(r.getAttributes());
        if (kept.get(key) instanceof ObjectNode entry) {
            String wrote = JsonNodes.asText(entry.path("wrote"), "");
            entry.put("wrote", (wrote.isEmpty() ? "" : wrote + "\n") + CfnWrittenPolicy.digest(policy));
            r.getAttributes().put(CfnRollback.STABLE_POLICIES_ATTR, kept.toString());
        }
    }

    /**
     * What {@code r} writes to each of its {@code targets}, null to take the policy off: {@code policy}. As
     * RollbackStack takes {@code r} back, a target that it shares with another resource gets what it had when the
     * stack was last stable, the policy of that resource or one from outside the stack, and one that no failed update
     * changed is not written. {@code keyOf} gives the claim key of a target.
     */
    static Map<String, String> toWrite(StackResource r, Collection<String> targets, UnaryOperator<String> keyOf,
                                       String policy, Collection<Map<String, String>> peers, ProvisionContext ctx) {
        Map<String, String> writes = new LinkedHashMap<>();
        targets.forEach(target -> writes.put(target, policy));
        if (!goesBack(ctx)) {
            return writes;
        }
        List<Map<String, String>> declared =
                ctx.engine().attributesOfOthersDeclared(r.getResourceType(), r.getLogicalId());
        for (String target : targets) {
            String key = keyOf.apply(target);
            Optional<Kept> kept = keptBy(r, key);
            boolean several = CfnWrittenPolicy.isClaimed(declared, key);
            if (kept.isPresent()) {
                kept.filter(had -> isPolicyOfPeer(had, peers) || had.outside() && several)
                        .ifPresent(had -> writes.put(target, had.policy()));
            } else if (several && CfnWrittenPolicy.holdsClaimed(
                    CfnWrittenPolicy.claimed(List.of(r.getAttributes()), key), policy)) {
                writes.remove(target);
            }
        }
        return writes;
    }

    /**
     * What a target gets that {@code r} leaves as RollbackStack takes it back: the policy of a peer that it had when
     * the stack was last stable, or what it had from outside the stack. Empty where the policy of {@code r} goes.
     */
    static Optional<Kept> toLeave(StackResource r, String key, Collection<Map<String, String>> peers,
                                  ProvisionContext ctx) {
        return goesBack(ctx) ? keptBy(r, key).filter(kept -> kept.outside() || isPolicyOfPeer(kept, peers))
                : Optional.empty();
    }

    /** Whether the update takes the stack back to its last stable state, where nothing is kept for another time. */
    static boolean goesBack(ProvisionContext ctx) {
        return ctx.isUpdate() && ctx.engine().goesBack();
    }

    /**
     * Puts back what the targets had, as RollbackStack deletes {@code r}, which a failed update added. A target that
     * by now has a policy from outside the stack is left as it is, and so is one whose kept policy no resource has any
     * more: the stack had none for it. A target that is gone reads as one without a policy.
     *
     * @param read reads the policy the target has now, null when it has none
     * @param write gives the target its kept policy, or takes the one it has off
     * @return the targets that are done with
     */
    static List<Kept> putBack(StackResource r, Collection<StackResource> peers, Function<Kept, String> read,
                              Consumer<Kept> write) {
        List<Map<String, String>> others = CfnWrittenPolicy.attributesOf(peers);
        return keptBy(r).stream()
                .filter(kept -> kept.outside() || isPolicyOfPeer(kept, others))
                .filter(kept -> {
                    String held = read.apply(kept);
                    if (held == null || !isOfTheStack(r, kept.key(), held, others)) {
                        return false;
                    }
                    if (!held.equals(kept.policy())) {
                        write.accept(kept);
                    }
                    return true;
                }).toList();
    }

    /** Has {@code r} keep what it did before an update that is undone, whose {@code snapshot} has it as "stable". */
    static void restore(StackResource r, JsonNode snapshot) {
        String kept = CfnRollback.snapshotText(snapshot, "stable");
        if (kept == null) {
            r.getAttributes().remove(CfnRollback.STABLE_POLICIES_ATTR);
        } else {
            r.getAttributes().put(CfnRollback.STABLE_POLICIES_ATTR, kept);
        }
    }

    /** The targets {@code r} has kept the earlier policy of. */
    static List<Kept> keptBy(StackResource r) {
        return read(r.getAttributes()).properties().stream().map(entry -> new Kept(entry.getKey(),
                CfnRollback.snapshotText(entry.getValue(), "target"),
                CfnRollback.snapshotText(entry.getValue(), "policy"),
                JsonNodes.asBoolean(entry.getValue().path("outside"), false))).toList();
    }

    private static Optional<Kept> keptBy(StackResource r, String key) {
        return keptBy(r).stream().filter(kept -> kept.key().equals(key)).findFirst();
    }

    private static boolean isPolicyOfPeer(Kept kept, Collection<Map<String, String>> peers) {
        return kept.policy() != null
                && CfnWrittenPolicy.holdsClaimed(CfnWrittenPolicy.claimed(peers, kept.key()), kept.policy());
    }

    private static boolean isOfTheStack(StackResource r, String key, String held,
                                        Collection<Map<String, String>> others) {
        Set<String> wrote = new HashSet<>(CfnWrittenPolicy.claimed(others, key));
        wrote.addAll(CfnWrittenPolicy.claimed(List.of(r.getAttributes()), key));
        JsonNodes.asText(read(r.getAttributes()).path(key).path("wrote"), "").lines().forEach(wrote::add);
        return CfnWrittenPolicy.holdsClaimed(wrote, held);
    }

    private static ObjectNode read(Map<String, String> attributes) {
        String kept = attributes.get(CfnRollback.STABLE_POLICIES_ATTR);
        return kept == null ? MAPPER.createObjectNode() : (ObjectNode) MAPPER.readTree(kept);
    }
}
