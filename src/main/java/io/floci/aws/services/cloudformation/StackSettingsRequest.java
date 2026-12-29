package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsQueryBooleans;
import io.floci.aws.services.cloudformation.model.DeploymentConfig;
import io.floci.aws.services.cloudformation.model.RollbackConfiguration;
import io.floci.aws.services.cloudformation.model.RollbackConfiguration.Trigger;
import io.floci.aws.services.cloudformation.model.StackSettings;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Reads what CreateStack, UpdateStack and CreateChangeSet ask of a stack beside its template. */
final class StackSettingsRequest {

    private static final String ROLLBACK = "RollbackConfiguration.";
    private static final String TRIGGERS = ROLLBACK + "RollbackTriggers";
    private static final String MONITORING = ROLLBACK + "MonitoringTimeInMinutes";

    private StackSettingsRequest() {
    }

    static StackSettings settings(MultivaluedMap<String, String> params) {
        List<Trigger> triggers = triggers(params);
        Integer monitoring = integer(params.getFirst(MONITORING));
        return new StackSettings(list(params, "NotificationARNs"),
                triggers == null && monitoring == null ? null : new RollbackConfiguration(triggers, monitoring),
                integer(params.getFirst("TimeoutInMinutes")));
    }

    /**
     * How the operation runs. DisableRollback has two places, and an operation in EXPRESS mode that names neither is
     * not rolled back.
     */
    static DeploymentConfig deployment(MultivaluedMap<String, String> params) {
        String mode = Objects.requireNonNullElse(params.getFirst("DeploymentConfig.Mode"), DeploymentConfig.STANDARD);
        Boolean own = flag(params.getFirst("DisableRollback"));
        Boolean ofDeployment = flag(params.getFirst("DeploymentConfig.DisableRollback"));
        if (own != null && ofDeployment != null && !own.equals(ofDeployment)) {
            throw new AwsException("ValidationError", "Conflicting values for DisableRollback: the top-level "
                    + "DisableRollback and DeploymentConfig.DisableRollback must not be set to different values.", 400);
        }
        Boolean disableRollback = own == null ? ofDeployment : own;
        return new DeploymentConfig(mode,
                disableRollback == null ? DeploymentConfig.EXPRESS.equals(mode) : disableRollback);
    }

    private static List<Trigger> triggers(MultivaluedMap<String, String> params) {
        if (!sent(params, TRIGGERS)) {
            return null;
        }
        List<Trigger> triggers = new ArrayList<>();
        for (int i = 1; params.containsKey(TRIGGERS + ".member." + i + ".Arn"); i++) {
            String member = TRIGGERS + ".member." + i;
            triggers.add(new Trigger(params.getFirst(member + ".Arn"), params.getFirst(member + ".Type")));
        }
        return triggers;
    }

    private static List<String> list(MultivaluedMap<String, String> params, String name) {
        if (!sent(params, name)) {
            return null;
        }
        List<String> values = new ArrayList<>();
        for (int i = 1; params.getFirst(name + ".member." + i) != null; i++) {
            values.add(params.getFirst(name + ".member." + i));
        }
        return values;
    }

    /** Whether the request names the list, which it does with its name alone where the list is empty. */
    private static boolean sent(MultivaluedMap<String, String> params, String list) {
        return params.keySet().stream().anyMatch(key -> key.equals(list) || key.startsWith(list + ".member."));
    }

    private static Boolean flag(String value) {
        return value == null ? null : (Boolean) AwsQueryBooleans.parse(value);
    }

    static Integer integer(String value) {
        try {
            return value == null ? null : Integer.valueOf(value);
        } catch (NumberFormatException notANumber) {
            throw new AwsException("ValidationError", "Invalid integer: " + value, 400);
        }
    }
}
