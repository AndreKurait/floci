package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.provisioners.CfnDynamicReferences;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges.PropertyChange;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

/**
 * Tells which properties an update leaves as the stack last wrote them. One that reads UNCHANGED in the template can
 * still take another value: a {@code Ref} or {@code Fn::GetAtt} of a resource this update replaced, or of a parameter
 * with another value, keeps its text. A provisioner that skipped that write would leave the old value in the service.
 *
 * <p>So the previous property is resolved over the state the update started from, the current one over the state as
 * the update has changed it, and the two have to be equal. What the stack wrote from an export, another stack's output
 * or a dynamic reference is not known here, since both sides would read today's value, and a macro is not expanded.
 * A property with one of these is not said to be left, nor is one that does not resolve, or any that reads something
 * when no previous deployment is known: writing it once more is the safe direction.
 */
final class CfnResolvedChanges {

    private static final Logger LOG = Logger.getLogger(CfnResolvedChanges.class);

    private CfnResolvedChanges() {
    }

    /**
     * {@code changes} with the properties this update leaves: {@code previous} resolves the previous properties over
     * the state the update started from (null when it is not known), {@code current} the current ones over the state
     * as the update has changed it.
     */
    static PropertyChanges withLeft(PropertyChanges changes, String logicalId, String resourceType,
                                    CloudFormationTemplateEngine previous, CloudFormationTemplateEngine current) {
        return changes.withLeft(change -> left(change, logicalId, resourceType, previous, current));
    }

    private static boolean left(PropertyChange change, String logicalId, String resourceType,
                                CloudFormationTemplateEngine previous, CloudFormationTemplateEngine current) {
        if (!readsElsewhere(change.prior()) && !readsElsewhere(change.current())) {
            return true;
        }
        if (previous == null || readsLookup(change.prior()) || readsLookup(change.current())) {
            return false;
        }
        try {
            JsonNode before = previous.resolveKnownNodeWithoutDynamicReferences(change.prior());
            JsonNode now = current.resolveKnownNodeWithoutDynamicReferences(change.current());
            // A parameter, a mapping or a function can put a dynamic reference together that the text does not show.
            return before != null && before.equals(now) && !CfnDynamicReferences.holdsDynamicReference(now.toString());
        } catch (RuntimeException e) {
            LOG.debugv("Property {0} of {1} ({2}) cannot be compared with the previous deployment, so it is written "
                    + "again: {3}", change.name(), logicalId, resourceType, e.getMessage());
            return false;
        }
    }

    /** Whether the value takes anything from outside its own text: a reference, a function or a dynamic reference. */
    private static boolean readsElsewhere(JsonNode value) {
        String text = value.toString();
        return text.contains("\"Ref\"") || text.contains("\"Fn::") || CfnDynamicReferences.holdsDynamicReference(text);
    }

    /** A lookup both sides would read now, or a macro the engine does not expand: neither can show a difference. */
    private static boolean readsLookup(JsonNode value) {
        return CloudFormationService.containsExternalLookup(value) || value.toString().contains("\"Fn::Transform\"");
    }
}
