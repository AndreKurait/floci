package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.Digests;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnDynamicReferences;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges.PropertyChange;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Tells a property that reads UNCHANGED in the template, but whose value comes from somewhere the
 * template text does not show, from one that really did not move. The forms CloudFormation compares
 * keep a {@code Ref} or {@code Fn::GetAtt} of a resource, an {@code Fn::ImportValue} and an
 * {@code Fn::GetStackOutput} as written, so a role, policy or key that arrives through one of them
 * can differ while the property reads UNCHANGED, and a provisioner that skips a write on UNCHANGED
 * would leave the old value in the service.
 *
 * <p>The answer is made once, where the engine states the change, so no provisioner has to ask it
 * again. A {@code Ref} or {@code Fn::GetAtt} is resolved over the state the update started from and
 * over the state as the update has changed it, and a difference reads as changed. An export, a stack
 * output and a dynamic reference are read now on both sides, but for one to a plain parameter that the stack kept the
 * value of ({@link CloudFormationTemplateEngine#deployed}), so the earlier value is the one stored: a
 * resource keeps a digest of what each such property resolved to when it was last given its values
 * ({@link #lookupValues}), and the property reads as changed when the digest of what it resolves to now
 * differs. A property that has no digest yet (the resource was last written by a build that kept none, or
 * the lookup could not be read then) is compared as a {@code Ref} is, over the previous and the current
 * state: that finds a {@code Ref} or {@code Fn::GetAtt} that moved inside the same expression, or a value
 * only the previous deployment cannot resolve, and leaves a lookup both sides read alike as unchanged, so an
 * update that is not owed a write is not acted on again, as a rotation would be.
 *
 * <p>That is not a closed case. An export, a stack output or a dynamic reference that itself moved while the
 * resource kept no digest is read alike on both sides, so the write is skipped, and the digest kept from then
 * on is the new one, which hides the old value in the service from every later update. Only a resource last
 * written by a build that kept no digest, or whose lookup could not be read then, is open to it.
 *
 * <p>A value that cannot be resolved now is left to the provisioner, which fails on it; one that only the
 * previous deployment cannot resolve reads as changed, since skipping is the unsafe direction.
 */
public final class CfnResolvedChanges {

    /** What the lookups of a resource resolved to when it was last given its values; see {@link #lookupValues}. */
    static final String LOOKUP_VALUES_ATTR = "__FlociLookupValues";

    /** The line that marks these digests as those of an update whose rollback was skipped. It holds no digest. */
    private static final String SKIPPED = "skipped\n";

    private static final Logger LOG = Logger.getLogger(CfnResolvedChanges.class);

    private CfnResolvedChanges() {
    }

    /**
     * {@code changes} with every UNCHANGED property read as CHANGED when the value it resolves to differs:
     * {@code previous} resolves the previous properties over the state the update started from,
     * {@code current} the current ones over the state as this update has changed it, and {@code resource}
     * holds the digest of what its lookups resolved to when it was last written (null for none).
     */
    static PropertyChanges withResolvedMoves(PropertyChanges changes, String logicalId, String resourceType,
                                             CloudFormationTemplateEngine previous,
                                             CloudFormationTemplateEngine current, StackResource resource) {
        if (changes.unchanged().isEmpty()) {
            return changes;
        }
        Map<String, String> recorded = recorded(resource);
        return changes.withMoved(change -> moved(change, logicalId, resourceType, previous, current, recorded));
    }

    private static boolean moved(PropertyChange change, String logicalId, String resourceType,
                                 CloudFormationTemplateEngine previous, CloudFormationTemplateEngine current,
                                 Map<String, String> recorded) {
        JsonNode written = change.current();
        if (written == null || current == null || !readsElsewhere(written)) {
            return false;
        }
        boolean lookup;
        JsonNode now;
        try {
            lookup = readsLookup(written, current);
            now = current.resolveNodeOmittingNoValue(written);
        } catch (RuntimeException e) {
            LOG.warnv("The value of property {0} of {1} ({2}) cannot be resolved, the provisioner reports it: {3}",
                    change.name(), logicalId, resourceType, e.getMessage());
            return false;
        }
        if (lookup) {
            String before = recorded.get(change.name());
            if (before != null) {
                return !before.equals(digest(now));
            }
            LOG.debugv("No digest of property {0} of {1} ({2}) is kept, so it is compared with the previous deployment",
                    change.name(), logicalId, resourceType);
        }
        if (previous == null || change.prior() == null) {
            return false;
        }
        try {
            return !Objects.equals(previous.resolveNodeOmittingNoValue(change.prior()), now);
        } catch (RuntimeException e) {
            LOG.warnv("The previous value of property {0} of {1} ({2}) cannot be resolved; it reads as changed: {3}",
                    change.name(), logicalId, resourceType, e.getMessage());
            return true;
        }
    }

    /**
     * {@code changes} with every CHANGED property read as UNCHANGED that resolves to what the resource was last given.
     * For the rollback to a stack's last stable state, which cannot tell what a dynamic reference had in the update
     * that failed: a resource that update did not reach has the value of then still.
     */
    static PropertyChanges withoutUnmoved(PropertyChanges changes, String logicalId,
                                          CloudFormationTemplateEngine current, StackResource resource) {
        Map<String, String> recorded = recorded(resource);
        return changes.withUnmoved(change -> {
            String before = recorded.get(change.name());
            if (before == null) {
                return false;
            }
            try {
                return before.equals(digest(current.resolveNodeOmittingNoValue(change.current())));
            } catch (RuntimeException e) {
                LOG.debugv("The value of property {0} of {1} cannot be resolved, so it stays changed: {2}",
                        change.name(), logicalId, e.getMessage());
                return false;
            }
        });
    }

    /**
     * What each property of the resource that reads an export, a stack output or a dynamic reference
     * resolves to now, as one digest each; null when there is none. A property that cannot be resolved at
     * this moment keeps the digest {@code resource} holds for it. Taken before the resource is written
     * and kept with {@link #remember} once it is.
     */
    static String lookupValues(JsonNode properties, CloudFormationTemplateEngine engine, StackResource resource) {
        if (properties == null || engine == null || !properties.isObject()) {
            return null;
        }
        Map<String, String> kept = recorded(resource);
        Map<String, String> digests = new TreeMap<>();
        for (Map.Entry<String, JsonNode> property : properties.properties()) {
            if (!readsElsewhere(property.getValue())) {
                continue;
            }
            try {
                if (readsLookup(property.getValue(), engine)) {
                    digests.put(property.getKey(), digest(engine.resolveNodeOmittingNoValue(property.getValue())));
                }
            } catch (RuntimeException e) {
                LOG.debugv("The value of property {0} cannot be resolved, so the digest it had is kept: {1}",
                        property.getKey(), e.getMessage());
                String before = kept.get(property.getKey());
                if (before != null) {
                    digests.put(property.getKey(), before);
                }
            }
        }
        if (digests.isEmpty()) {
            return null;
        }
        StringBuilder text = new StringBuilder();
        digests.forEach((name, digest) -> text.append(name).append('=').append(digest).append('\n'));
        return text.toString();
    }

    /**
     * Why a rollback that writes {@code properties} once more may not give {@code resource} what it was last written
     * with, or null where it does: {@code engine} has the value of that deployment for each dynamic reference, or the
     * digest of the property says that its references did not move. Asked within
     * {@link CloudFormationTemplateEngine#readingOnce}, the values compared are the ones that are written. The answer
     * names the property and the kind of its references, never what they read.
     *
     * <p>A build that did not look for a reference that {@code Fn::Base64} encodes kept no digest for it. Such a
     * property is written with what the reference reads now, as that build did: that is what the update just wrote.
     *
     * @param skipped whether a rollback skipped the resource. It can be back in part, as a policy on its former bucket,
     *                while its digests are those of the update that was to be undone, so they do not count. After
     *                {@link #skip} that stays so until the resource is written whole.
     */
    static String unlikeWritten(JsonNode properties, CloudFormationTemplateEngine engine, StackResource resource,
                                boolean skipped) {
        String text = resource.getAttributes().get(LOOKUP_VALUES_ATTR);
        Map<String, String> recorded = skipped || text != null && text.startsWith(SKIPPED)
                ? Map.of() : recorded(resource);
        Map<String, String> kept = engine.deployedReferences();
        for (Map.Entry<String, JsonNode> property : properties.properties()) {
            JsonNode value = property.getValue();
            String references = engine.dynamicReferenceText(value);
            if (CfnDynamicReferences.holdsOnlyKept(references, kept)) {
                continue;
            }
            String reads = property.getKey() + " reads a dynamic reference ("
                    + String.join(", ", CfnDynamicReferences.kindsIn(references, kept)) + ")";
            String before = recorded.get(property.getKey());
            if (before == null) {
                if (CfnDynamicReferences.holdsOnlyKept(
                        engine.resolveNodeWithoutDynamicReferences(value).toString(), kept)) {
                    continue;
                }
                return reads + ", and it is not known what value it had";
            }
            try {
                if (!before.equals(digest(engine.resolveNodeOmittingNoValue(value)))) {
                    return reads + " and no longer resolves to the value it was last written with";
                }
            } catch (RuntimeException e) {
                LOG.warnv("The value of property {0} of {1} cannot be resolved for its rollback: {2}",
                        property.getKey(), resource.getLogicalId(), e.getMessage());
                return reads + " that cannot be resolved now";
            }
        }
        return null;
    }

    /** Notes that a rollback skipped the resource, which an update that fails then keeps with the digests. */
    static void skip(StackResource resource) {
        String text = resource.getAttributes().get(LOOKUP_VALUES_ATTR);
        if (text != null && !text.startsWith(SKIPPED)) {
            set(resource, SKIPPED + text);
        }
    }

    /** Keeps what {@link #lookupValues} found with the resource that was written with it. */
    static void remember(StackResource resource, String lookupValues) {
        set(resource, lookupValues);
    }

    /** A resource rolled back holds the values it held before the update, so it takes the digest it had then. */
    static void restore(StackResource resource, StackResource previous) {
        set(resource, previous.getAttributes().get(LOOKUP_VALUES_ATTR));
    }

    private static void set(StackResource resource, String lookupValues) {
        if (lookupValues == null && !resource.getAttributes().containsKey(LOOKUP_VALUES_ATTR)) {
            return;
        }
        Map<String, String> attributes = new HashMap<>(resource.getAttributes());
        if (lookupValues == null) {
            attributes.remove(LOOKUP_VALUES_ATTR);
        } else {
            attributes.put(LOOKUP_VALUES_ATTR, lookupValues);
        }
        resource.setAttributes(attributes);
    }

    private static Map<String, String> recorded(StackResource resource) {
        String text = resource == null ? null : resource.getAttributes().get(LOOKUP_VALUES_ATTR);
        Map<String, String> recorded = new HashMap<>();
        if (text != null) {
            for (String line : text.split("\n")) {
                int separator = line.indexOf('=');
                if (separator > 0) {
                    recorded.put(line.substring(0, separator), line.substring(separator + 1));
                }
            }
        }
        return recorded;
    }

    private static String digest(JsonNode resolved) {
        return Digests.sha256Hex(resolved.toString());
    }

    /** Whether the node reads an export, a stack output or a dynamic reference, which are read now and never stored. */
    public static boolean readsLookup(JsonNode node, CloudFormationTemplateEngine engine) {
        return containsExternalLookup(node) || engine.readsDynamicReference(node);
    }

    /** Whether the node holds an intrinsic call or a dynamic reference, so its value is not what is written. */
    private static boolean readsElsewhere(JsonNode node) {
        String text = node.toString();
        return text.contains("\"Ref\"") || text.contains("\"Fn::") || CfnDynamicReferences.holdsDynamicReference(text);
    }

    /** Whether the node reads an export or another stack's output, whose value is read now, never stored. */
    static boolean containsExternalLookup(JsonNode node) {
        return CloudFormationTemplateEngine.containsGetStackOutput(node) || !node.findValues("Fn::ImportValue").isEmpty();
    }
}
