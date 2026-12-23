package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.glue.GlueJsonHandler;
import io.floci.aws.services.glue.GlueService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/** What the {@code AWS::Glue::*} types share. */
abstract class GlueCfnLifecycle extends ApiCfnLifecycle {

    final GlueService glue;
    private final GlueJsonHandler handler;

    /** For the client proxies of the provisioners. */
    GlueCfnLifecycle() {
        this(null, null);
    }

    GlueCfnLifecycle(GlueService glue, GlueJsonHandler handler) {
        this.glue = glue;
        this.handler = handler;
    }

    /** {@code name} in the catalog's lower case, as a part of a physical ID that {@code separator} splits. */
    static String part(String name, String separator) {
        if (name.contains(separator)) {
            throw new AwsException("ValidationError", "Floci cannot deploy a Glue resource whose database or table"
                    + " name contains " + separator + ": " + name, 400);
        }
        return GlueService.normalizeName(name);
    }

    Object create(String resourceType, String name, ObjectNode request, Map<String, String> tags, String region) {
        if (!tags.isEmpty()) {
            tags.forEach(request.putObject("Tags")::put);
        }
        return create(resourceType, name, request, region);
    }

    @Override
    Object send(String action, JsonNode request, String region) throws Exception {
        return handler.handle(action, request, region).getEntity();
    }

    @Override
    String malformedCode() {
        return "InvalidInputException";
    }

    @Override
    boolean taken(AwsException refused) {
        return "AlreadyExistsException".equals(refused.getErrorCode());
    }

    @Override
    boolean gone(AwsException refused) {
        return "EntityNotFoundException".equals(refused.getErrorCode());
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return glue.getTags(arn, region);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        glue.tagResource(arn, tags, region);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        glue.untagResource(arn, keys, region);
    }
}
