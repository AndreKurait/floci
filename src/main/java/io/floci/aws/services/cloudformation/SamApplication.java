package io.floci.aws.services.cloudformation;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;

/** The nested stack of an {@code AWS::Serverless::Application}. */
final class SamApplication {

    private SamApplication() {
    }

    /**
     * The stack of the template at the {@code Location}, or empty when that names an application of the AWS Serverless
     * Application Repository, which Floci does not have. An intrinsic function there is refused as SAM does, as an
     * object that lacks an {@code ApplicationId}.
     */
    static Optional<ObjectNode> stack(ObjectMapper mapper, String applicationId, JsonNode properties) {
        JsonNode location = required(applicationId, properties, "Location");
        if (location.isObject()) {
            required(applicationId, location, "ApplicationId");
            required(applicationId, location, "SemanticVersion");
            return Optional.empty();
        }
        ObjectNode definition = mapper.createObjectNode().put("Type", "AWS::CloudFormation::Stack");
        ObjectNode stack = definition.putObject("Properties");
        stack.set("TemplateURL", location.deepCopy());
        for (String property : List.of("Parameters", "NotificationARNs", "TimeoutInMinutes")) {
            if (properties.hasNonNull(property)) {
                stack.set(property, properties.get(property).deepCopy());
            }
        }
        stack.set("Tags", SamTransformProcessor.functionTags(mapper, applicationId, properties.path("Tags")));
        return Optional.of(definition);
    }

    private static JsonNode required(String applicationId, JsonNode node, String property) {
        if (!node.hasNonNull(property)) {
            throw SamTransformProcessor.invalidResource(applicationId,
                    "Resource is missing the required [" + property + "] property.");
        }
        return node.get(property);
    }
}
