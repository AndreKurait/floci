package io.floci.aws.services.cloudformation.provisioners;

import tools.jackson.databind.JsonNode;

/**
 * What a stack decides of a resource's handler while the provisioner runs: what only the provisioner finds out, told
 * before it uses it. Each method may throw to stop the provision, which then has made nothing with it.
 */
public interface HandlerChecks {

    /** The checks of a provision that decides nothing. */
    HandlerChecks NONE = new HandlerChecks() {
    };

    /** Told each name {@link ProvisionContext#generatePhysicalName} generates, with the logical id it is for. */
    default void generatedName(String logicalId, String name) {
    }

    /** Told the OpenAPI definition an API's {@code BodyS3Location} names, as it was read. */
    default void apiDefinition(JsonNode definition) {
    }
}
