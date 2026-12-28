package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * What a provisioner with a record of its own made or replaced in an update and the stack could not delete: {@link
 * ReplacementCleanup} has one for the others. The resource is what it is after the update or its rollback, so that is
 * done, and the stack takes the other one over to delete it later.
 */
public final class UndeletedReplacement {

    private static final String ATTR = "__FlociUndeletedReplacement";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private UndeletedReplacement() {
    }

    /**
     * The entity of {@code resource} that has {@code physicalId}, for what its delete takes.
     *
     * @param named      the properties that name it beside its physical ID
     * @param attributes of it
     */
    static StackResource of(StackResource resource, String physicalId, Map<String, String> named,
                            Map<String, String> attributes) {
        StackResource entity = new StackResource();
        entity.setLogicalId(resource.getLogicalId());
        entity.setResourceType(resource.getResourceType());
        entity.setPhysicalId(physicalId);
        entity.getAttributes().putAll(attributes);
        ObjectNode told = MAPPER.createObjectNode();
        named.forEach(told::put);
        CfnHandlerAccess.keep(entity, told);
        return entity;
    }

    /**
     * Undoes an update that made {@code replacement}: {@code restore} makes the resource what it was, whatever becomes
     * of the replacement, and then {@code delete} deletes that. One that cannot be deleted is left.
     */
    static void undo(StackResource resource, StackResource replacement, Runnable restore, Runnable delete) {
        restore.run();
        try {
            delete.run();
        } catch (RuntimeException failure) {
            leave(resource, replacement, Objects.requireNonNullElse(failure.getMessage(),
                    failure.getClass().getSimpleName()));
        }
    }

    static void leave(StackResource resource, StackResource replacement, String reason) {
        replacement.setStatusReason(reason);
        resource.getAttributes().put(ATTR, MAPPER.writeValueAsString(replacement));
    }

    /** What {@link #leave} left with the resource, which does not have it any more then. */
    public static Optional<StackResource> take(StackResource resource) {
        return Optional.ofNullable(resource.getAttributes().remove(ATTR))
                .map(replacement -> MAPPER.readValue(replacement, StackResource.class));
    }
}
