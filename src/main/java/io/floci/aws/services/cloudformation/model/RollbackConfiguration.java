package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** The alarms a stack operation is rolled back for, and how long they count after it. A null was not given. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RollbackConfiguration(List<Trigger> triggers, Integer monitoringTimeInMinutes) {

    public RollbackConfiguration {
        triggers = triggers == null ? null : List.copyOf(triggers);
    }

    /** This, given for an update, with {@code former}'s where it gives none. */
    RollbackConfiguration over(RollbackConfiguration former) {
        return former == null ? this : new RollbackConfiguration(triggers == null ? former.triggers : triggers,
                monitoringTimeInMinutes == null ? former.monitoringTimeInMinutes : monitoringTimeInMinutes);
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Trigger(String arn, String type) {
    }
}
