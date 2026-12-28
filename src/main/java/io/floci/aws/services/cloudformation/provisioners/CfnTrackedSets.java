package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Sets of identifiers persisted in a resource's internal tracking attributes. */
public final class CfnTrackedSets {

    private CfnTrackedSets() {
    }

    /** Returns a mutable set so a provisioner can update the recorded identifiers. */
    public static Set<String> read(StackResource resource, String attribute) {
        String raw = resource.getAttributes().get(attribute);
        if (raw == null || raw.isEmpty()) {
            return new LinkedHashSet<>();
        }
        return new LinkedHashSet<>(List.of(raw.split("\n")));
    }

    /**
     * What to record after an update: the {@code declared} values, and where the update {@code left} the property the
     * {@code recorded} ones too. One an earlier update gave, whose rollback was skipped, is still on the resource then,
     * and the update that changes the property takes it off.
     */
    static Set<String> after(boolean left, Collection<String> recorded, Collection<String> declared) {
        Set<String> values = new LinkedHashSet<>(left ? recorded : List.of());
        values.addAll(declared);
        return values;
    }

    /**
     * Newline separated because an IAM policy name may contain a comma, per the
     * {@code [\w+=,.@-]+} pattern CloudFormation documents for {@code PolicyName}.
     */
    public static void write(StackResource resource, String attribute, Collection<String> values) {
        if (values.isEmpty()) {
            resource.getAttributes().remove(attribute);
            return;
        }
        resource.getAttributes().put(attribute, String.join("\n", values));
    }
}
