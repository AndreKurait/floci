package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CfnResolvedChanges;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The tags an update takes from a KMS key, and then gives it. The handlers AWS published compare the tags of the
 * previous template with those of this one, each key with its value
 * (<a href="https://github.com/aws-cloudformation/aws-cloudformation-resource-providers-kms/blob/074efa5e6127d5d384e40618c31e557942e2a248/common/src/main/java/software/amazon/kms/common/TagHelper.java#L119-L155">TagHelper</a>).
 * A tag that both have stays as the key has it, also where it was changed outside the stack, and one that gets another
 * value is taken away and given again.
 *
 * @param taken the keys of those it takes away
 * @param given those it gives after that
 */
record KmsTagChange(Set<String> taken, Map<String, String> given) {

    private static final String TAGS = "Tags";

    /**
     * What the update in flight does to the tags of {@code key}. It is called before anything is written, as it
     * requires what giving a tag another value needs: both actions, for the update and for its rollback.
     *
     * @param owned  the keys of the tags the key has from the stack
     * @param wanted the tags of this template
     * @param held   the tags the key has
     */
    static KmsTagChange of(StackResource key, JsonNode props, Set<String> owned, Map<String, String> wanted,
                           Map<String, String> held, ProvisionContext ctx) {
        if (ctx.leaves(key.getResourceType(), props, TAGS)) {
            return new KmsTagChange(Set.of(), Map.of());
        }
        Map<String, String> before = before(props, owned, wanted, held, ctx);
        Map<String, String> given = new LinkedHashMap<>(ctx.givenTags(key, wanted));
        Set<String> changed = new HashSet<>(given.keySet());
        changed.removeIf(tag -> !before.containsKey(tag) || Objects.equals(before.get(tag), given.get(tag)));
        if (!ctx.writesAll() && !ctx.restoresPrevious()) {
            given.entrySet().removeAll(before.entrySet());
        }
        if (!changed.isEmpty()) {
            ctx.requireUntag(key);
            ctx.requireTag(key);
        }
        Set<String> taken = MovedTags.dropped(owned, wanted);
        taken.addAll(changed);
        return new KmsTagChange(taken, given);
    }

    /**
     * The tags the previous template gave. Both templates read a value from outside the stack, as of an export or a
     * secret, as it is by now, so where such a tag reads alike in both, the one the key has tells whether it moved.
     */
    private static Map<String, String> before(JsonNode props, Set<String> owned, Map<String, String> wanted,
                                              Map<String, String> held, ProvisionContext ctx) {
        Map<String, String> before;
        try {
            before = ProvisionContext.resolveTags(ctx.priorProperties(), TAGS, ctx.priorEngine());
        } catch (RuntimeException unresolved) {
            // What the previous template read is gone, so the tags of the stack are compared as the key has them.
            return CfnRollback.valuesOf(held, owned);
        }
        for (String tag : lookedUp(props, wanted, ctx.engine())) {
            if (Objects.equals(before.get(tag), wanted.get(tag))) {
                before.remove(tag);
                before.putAll(CfnRollback.valuesOf(held, List.of(tag)));
            }
        }
        return before;
    }

    /** The keys of those of the tags {@code wanted} that read an export, a stack output or a dynamic reference. */
    private static Set<String> lookedUp(JsonNode props, Map<String, String> wanted,
                                        CloudFormationTemplateEngine engine) {
        if (wanted.isEmpty() || !CfnResolvedChanges.readsLookup(props.path(TAGS), engine)) {
            return Set.of();
        }
        if (!props.path(TAGS).isArray()) {
            return wanted.keySet();
        }
        Set<String> keys = new HashSet<>();
        for (JsonNode tag : props.path(TAGS)) {
            if (CfnResolvedChanges.readsLookup(tag, engine)) {
                keys.addAll(ProvisionContext.resolveTags(JsonNodeFactory.instance.objectNode()
                        .set(TAGS, JsonNodeFactory.instance.arrayNode().add(tag)), TAGS, engine).keySet());
            }
        }
        return keys;
    }

    /**
     * What undoes a change of the tags with {@code keys}, made the same way as the change: a tag with another value is
     * taken away and given again. All other tags of the key stay.
     *
     * @param former those of them the key had before
     * @param held   the tags the key has by now
     */
    static KmsTagChange back(Collection<String> keys, Map<String, String> former, Map<String, String> held) {
        Set<String> taken = new HashSet<>(keys);
        taken.removeIf(tag -> !held.containsKey(tag) || Objects.equals(held.get(tag), former.get(tag)));
        Map<String, String> given = new LinkedHashMap<>(former);
        given.entrySet().removeAll(held.entrySet());
        return new KmsTagChange(taken, given);
    }

    /** The keys of the tags the update may change, which are the ones its rollback puts back. */
    Set<String> keys() {
        return Ec2Tags.touched(taken, given);
    }

    /** Makes the change with the service's own requests, in the order of the handlers. */
    void make(Consumer<List<String>> untag, Consumer<Map<String, String>> tag) {
        if (!taken.isEmpty()) {
            untag.accept(List.copyOf(taken));
        }
        if (!given.isEmpty()) {
            tag.accept(given);
        }
    }
}
