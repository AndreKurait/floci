package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.Digests;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.databind.JsonNode;

/**
 * A digest of the values a resource's last create or update gave it. The value of another resource, a nested stack or
 * another stack can change under a template that stays the same, where {@link ProvisionContext#writes} sees nothing:
 * an update has nothing to do only when the digest is the same too.
 */
final class SettledValues {

    private static final String ATTR = "__FlociSettledValues";

    private SettledValues() {
    }

    static String digest(JsonNode props, ProvisionContext ctx) {
        return Digests.sha256Hex(ctx.engine().resolveNodeOmittingNoValue(props).toString());
    }

    static boolean unchanged(StackResource resource, JsonNode props, String digest, ProvisionContext ctx) {
        return !ctx.writes(resource.getResourceType(), props) && digest.equals(resource.getAttributes().get(ATTR));
    }

    static void record(StackResource resource, String digest) {
        resource.getAttributes().put(ATTR, digest);
    }

    /** After a rollback the resource has other values than the last ones recorded. */
    static void forget(StackResource resource) {
        resource.getAttributes().remove(ATTR);
    }
}
