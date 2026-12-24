package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.ArnResourcePrefix;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What IAM asks Bedrock AgentCore of the resources a request names: the tags it keeps on the resource an ARN names, in
 * the account and Region the ARN names, which the request-resources table's resource-tag keys for the type take as
 * their values ({@code aws:ResourceTag/<key>}). A runtime, a runtime endpoint, a gateway, a memory or a harness answers
 * the tags the tag routes act on for the same ARN, so a runtime's ARN with a qualifier answers the runtime's; a custom
 * browser, a custom code interpreter or a browser profile answers those its tool holds. A credential provider or a
 * workload identity named by a request is found in the one token vault or directory there is. The table asks for a
 * consent portal, a code interpreter by its name or a configuration bundle to be found too, which Floci does not
 * serve, and for the memory an event is in, through the event's id, which the path of {@code GetEvent} and
 * {@code DeleteEvent} already names, their handler reading the event in that memory alone: those have no answer.
 */
@ApplicationScoped
public class BedrockAgentCoreStoredResourceArns implements StoredResourceArns {

    /** The resource words of the tools whose tags AgentCore keeps with the tool, which the tag routes do not serve. */
    private static final Set<String> TOOLS = Set.of(BedrockAgentCoreResourceType.BROWSER_CUSTOM.stem(),
            BedrockAgentCoreResourceType.CODE_INTERPRETER_CUSTOM.stem(),
            BedrockAgentCoreResourceType.BROWSER_PROFILE.stem());

    private final BedrockAgentCoreTagHandler tags;
    private final BedrockAgentCoreToolsService tools;
    private final RegionResolver regionResolver;

    @Inject
    public BedrockAgentCoreStoredResourceArns(BedrockAgentCoreTagHandler tags, BedrockAgentCoreToolsService tools,
                                              RegionResolver regionResolver) {
        this.tags = tags;
        this.tools = tools;
        this.regionResolver = regionResolver;
    }

    @Override
    public String namespace() {
        return "bedrock-agentcore";
    }

    /**
     * The credential provider or workload identity a request names: AgentCore keeps them all in the {@code default}
     * token vault and directory, which no request gives.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        BedrockAgentCoreResourceType named = switch (type) {
            case "apikeycredentialprovider" -> BedrockAgentCoreResourceType.API_KEY_CREDENTIAL_PROVIDER;
            case "oauth2credentialprovider" -> BedrockAgentCoreResourceType.OAUTH2_CREDENTIAL_PROVIDER;
            case "workload-identity" -> BedrockAgentCoreResourceType.WORKLOAD_IDENTITY;
            default -> null;
        };
        return named == null || names.size() != 1 ? Optional.empty()
                : Optional.of(regionResolver.buildArn("bedrock-agentcore", region, named.resource(names.getFirst())));
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "bedrock-agentcore")) {
            return Map.of();
        }
        try {
            return StoredResourceArns.withEmptyValues(tagsOf(AwsArnUtils.parse(arn).region(), arn));
        } catch (AwsException expected) {
            // No resource of the caller's under the ARN, or none AgentCore keeps tags on: there are no tags to read.
            return Map.of();
        }
    }

    private Map<String, String> tagsOf(String region, String arn) {
        String resource = AwsArnUtils.parse(arn).resource();
        int slash = resource.indexOf('/');
        String family = slash < 0 ? resource : resource.substring(0, slash);
        if (!TOOLS.contains(family)) {
            return tags.listTags(region, arn);
        }
        BedrockAgentCoreArns.requireLocal(regionResolver, region, arn);
        String id = resource.substring(slash + 1);
        ObjectNode tool = switch (ArnResourcePrefix.forStem(BedrockAgentCoreResourceType.values(), family)) {
            case BROWSER_CUSTOM -> tools.getBrowser(id, region);
            case CODE_INTERPRETER_CUSTOM -> tools.getCodeInterpreter(id, region);
            case null, default -> tools.getBrowserProfile(id, region);
        };
        Map<String, String> held = new LinkedHashMap<>();
        JsonNode stored = tool.get("tags");
        if (stored != null && stored.isObject()) {
            stored.properties().forEach(tag ->
                    held.put(tag.getKey(), tag.getValue().isNull() ? null : JsonNodes.asText(tag.getValue())));
        }
        return held;
    }
}
