package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * What a request asks of a stack beside its template. A null was not given, which leaves an update the stack's own,
 * unlike an empty list: "Specify an empty list to remove all notification topics" (UpdateStack in the API reference).
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StackSettings(List<String> notificationArns, RollbackConfiguration rollbackConfiguration,
                            Integer timeoutInMinutes) {

    public static final StackSettings NONE = new StackSettings(null, null, null);

    public StackSettings {
        notificationArns = notificationArns == null ? null : List.copyOf(notificationArns);
    }

    /** This, given for an update, over the stack's {@code former}. The timeout is of the stack's creation alone. */
    public StackSettings over(StackSettings former) {
        return new StackSettings(notificationArns == null ? former.notificationArns : notificationArns,
                rollbackConfiguration == null ? former.rollbackConfiguration
                        : rollbackConfiguration.over(former.rollbackConfiguration),
                former.timeoutInMinutes);
    }
}
