package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.core.storage.StorageBackend;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.UnaryOperator;

/** The tags of an AgentCore resource that is stored as the JSON its API answers, under its {@code tags} member. */
final class BedrockAgentCoreNodeTags {

    private BedrockAgentCoreNodeTags() {
    }

    static Map<String, String> read(StorageBackend<String, ObjectNode> storage, String key, String arn) {
        return of(find(storage, key, arn));
    }

    static void change(StorageBackend<String, ObjectNode> storage, String key, String arn,
                       UnaryOperator<Map<String, String>> change) {
        ObjectNode resource = find(storage, key, arn).deepCopy();
        Map<String, String> tags = change.apply(of(resource));
        tags.forEach(resource.putObject("tags")::put);
        storage.put(key, resource);
    }

    private static ObjectNode find(StorageBackend<String, ObjectNode> storage, String key, String arn) {
        return storage.get(key).orElseThrow(() -> new AwsException("ResourceNotFoundException",
                "AgentCore resource not found: " + arn, 404));
    }

    private static Map<String, String> of(ObjectNode resource) {
        Map<String, String> tags = new LinkedHashMap<>();
        resource.path("tags").properties()
                .forEach(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue(), "")));
        return tags;
    }
}
