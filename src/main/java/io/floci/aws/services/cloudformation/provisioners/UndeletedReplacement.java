package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.databind.ObjectMapper;

import java.util.Objects;
import java.util.Optional;

/**
 * The replacement that a rollback could not delete, for a provisioner with a record of its own: {@link
 * ReplacementCleanup} has one for the others. The resource is what it was before the update, so the rollback is done,
 * and the stack takes the replacement over to delete it later.
 */
public final class UndeletedReplacement {

    private static final String ATTR = "__FlociUndeletedReplacement";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private UndeletedReplacement() {
    }

    /** @param replacement with the attributes its delete takes */
    static void leave(StackResource resource, StackResource replacement, RuntimeException failure) {
        replacement.setLogicalId(resource.getLogicalId());
        replacement.setResourceType(resource.getResourceType());
        replacement.setStatusReason(Objects.requireNonNullElse(failure.getMessage(),
                failure.getClass().getSimpleName()));
        resource.getAttributes().put(ATTR, MAPPER.writeValueAsString(replacement));
    }

    /** What {@link #leave} left with the resource, which does not have it any more then. */
    public static Optional<StackResource> take(StackResource resource) {
        return Optional.ofNullable(resource.getAttributes().remove(ATTR))
                .map(replacement -> MAPPER.readValue(replacement, StackResource.class));
    }
}
