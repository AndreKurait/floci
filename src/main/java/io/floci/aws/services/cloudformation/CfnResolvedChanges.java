package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.provisioners.CfnDynamicReferences;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges.PropertyChange;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.Objects;

/**
 * Tells a property that reads UNCHANGED in the template, but whose value comes from somewhere the
 * template text does not show, from one that really did not move. The forms CloudFormation compares
 * keep a {@code Ref} or {@code Fn::GetAtt} of a resource, an {@code Fn::ImportValue} and an
 * {@code Fn::GetStackOutput} as written, so a role, policy or key that arrives through one of them
 * can differ while the property reads UNCHANGED, and a provisioner that skips a write on UNCHANGED
 * would leave the old value in the service.
 *
 * <p>The answer is made once, where the engine states the change, so no provisioner has to ask it
 * again. A value that cannot be told apart from the old one by what is stored (an export or a stack
 * output is read now, on both sides; a dynamic reference resolves to its current value on both) reads
 * as changed: the write is idempotent, and skipping it is the unsafe direction. A value that cannot be
 * resolved, or a previous deployment that is not known, is no evidence of a change.
 */
final class CfnResolvedChanges {

    private static final Logger LOG = Logger.getLogger(CfnResolvedChanges.class);

    private CfnResolvedChanges() {
    }

    /**
     * {@code changes} with every UNCHANGED property read as CHANGED when the value it resolves to may
     * differ: {@code previous} resolves the previous properties over the state the update started
     * from, {@code current} the current ones over the state as this update has changed it.
     */
    static PropertyChanges withResolvedMoves(PropertyChanges changes, String logicalId, String resourceType,
                                             CloudFormationTemplateEngine previous,
                                             CloudFormationTemplateEngine current) {
        if (changes.unchanged().isEmpty()) {
            return changes;
        }
        return changes.withMoved(change -> moved(change, logicalId, resourceType, previous, current));
    }

    private static boolean moved(PropertyChange change, String logicalId, String resourceType,
                                 CloudFormationTemplateEngine previous, CloudFormationTemplateEngine current) {
        JsonNode written = change.current();
        if (written == null || current == null || !readsElsewhere(written)) {
            return false;
        }
        try {
            if (containsExternalLookup(written)
                    || CfnDynamicReferences.holdsDynamicReference(
                            current.resolveNodeWithoutDynamicReferences(written).toString())) {
                return true;
            }
            return previous != null && change.prior() != null
                    && !Objects.equals(previous.resolveNodeOmittingNoValue(change.prior()),
                            current.resolveNodeOmittingNoValue(written));
        } catch (RuntimeException e) {
            LOG.warnv("The resolved value of property {0} of {1} ({2}) could not be compared with the previous "
                    + "one; it stays unchanged: {3}", change.name(), logicalId, resourceType, e.getMessage());
            return false;
        }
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
