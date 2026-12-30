package io.floci.aws.services.cloudformation.provisioners;

import tools.jackson.databind.JsonNode;

/**
 * What an update in place gives another value than the stack gave it before, both as the schema types them. The rest is
 * not written: it may have been changed outside the stack since.
 */
record UpdatedProperties(JsonNode before, JsonNode given, PropertyChanges changes) {

    /** {@code given} is what {@link CfnPropertyTypes#readValidated} read from the current template. */
    static UpdatedProperties of(String type, JsonNode given, PropertyChanges changes, ProvisionContext ctx) {
        return new UpdatedProperties(CfnPropertyTypes.readValidated(type, ctx.priorProperties(), ctx.priorEngine()),
                given, changes);
    }

    boolean moves(String name) {
        return !before.path(name).equals(given.path(name));
    }

    /** Also what the change record says is to be written again. */
    boolean writes(String name) {
        PropertyChanges.Kind kind = changes.kindOf(name);
        return moves(name) || kind != null && kind != PropertyChanges.Kind.UNCHANGED;
    }
}
