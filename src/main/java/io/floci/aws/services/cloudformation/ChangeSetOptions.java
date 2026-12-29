package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.DeploymentConfig;
import io.floci.aws.services.cloudformation.model.StackSettings;

/**
 * What a request asks of a change set beside the template and its values, each null where the request leaves it out.
 *
 * @param settings       what the stack has once the change set ran
 * @param deployment     how the change set is executed
 * @param onStackFailure what becomes of the stack when the execution fails, instead of what an execution says
 * @param clientToken    tells a repeated request from another one
 * @param isOfStackSet   whether the template and its values are those of a stack set, which are not checked again here
 */
record ChangeSetOptions(StackSettings settings, DeploymentConfig deployment, String description,
                        String onStackFailure, boolean includeNestedStacks, String clientToken,
                        boolean isOfStackSet) {

    static final ChangeSetOptions NONE = of(null, null);
    static final ChangeSetOptions OF_STACK_SET = new ChangeSetOptions(null, null, null, null, false, null, true);

    /** Of the change set that a CreateStack or an UpdateStack runs. */
    static ChangeSetOptions of(StackSettings settings, DeploymentConfig deployment) {
        return new ChangeSetOptions(settings, deployment, null, null, false, null, false);
    }
}
