package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.eventbridge.model.InputTransformer;
import io.floci.aws.services.eventbridge.model.Target;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static io.floci.aws.core.common.SmithyValidationErrors.Violations.QUOTED;

/** The lengths, sizes and names that the EventBridge API model sets for a target. */
final class TargetLimits {

    private static final int MAX_PATHS = 100;
    private static final int MAX_LENGTH = 256;
    private static final int MAX_INPUT_LENGTH = 8192;
    private static final int MAX_ARN_LENGTH = 1600;
    private static final int MAX_GROUP_LENGTH = 100;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9\\_\\-]+");

    private TargetLimits() {}

    /** Checks the whole request, since EventBridge names every member that is out of range. */
    static void require(List<Target> targets) {
        List<String> violations = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) {
            Target target = targets.get(i);
            String member = "targets." + (i + 1) + ".member.";
            requireLength(violations, member + "arn", target.getArn(), MAX_ARN_LENGTH);
            requireLength(violations, member + "input", target.getInput(), MAX_INPUT_LENGTH);
            requireLength(violations, member + "inputPath", target.getInputPath(), MAX_LENGTH);
            if (target.getInputTransformer() != null) {
                addViolations(violations, member + "inputTransformer.", target.getInputTransformer());
            }
            if (target.getSqsParameters() != null) {
                requireLength(violations, member + "sqsParameters.messageGroupId",
                        target.getSqsParameters().getMessageGroupId(), MAX_GROUP_LENGTH);
            }
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    private static void requireLength(List<String> violations, String member, String value, int max) {
        String violation = value == null ? null : QUOTED.lengthOutOfRange(member, value, 0, max);
        if (violation != null) {
            violations.add(violation);
        }
    }

    private static void addViolations(List<String> violations, String member, InputTransformer transformer) {
        Map<String, String> paths = transformer.getInputPathsMap();
        String field = member + "inputPathsMap";
        if (paths.size() > MAX_PATHS) {
            violations.add(QUOTED.sizeOutOfRange(field, paths.toString(), paths.size(), 0, MAX_PATHS));
        }
        if (paths.keySet().stream().anyMatch(name -> name.length() > MAX_LENGTH || !NAME.matcher(name).matches())) {
            violations.add(QUOTED.mapKeys(field, paths.toString(),
                    SmithyValidationErrors.constraintSet(1, MAX_LENGTH, NAME.pattern(), null)));
        }
        if (paths.values().stream().anyMatch(path -> path.length() > MAX_LENGTH)) {
            violations.add(QUOTED.mapValues(field, paths.toString(),
                    List.of("Member must have length less than or equal to " + MAX_LENGTH,
                            "Member must have length greater than or equal to 0")));
        }
        String template = transformer.getInputTemplate();
        String violation = template == null ? QUOTED.notNull(member + "inputTemplate")
                : QUOTED.lengthOutOfRange(member + "inputTemplate", template, 1, MAX_INPUT_LENGTH);
        if (violation != null) {
            violations.add(violation);
        }
    }
}
