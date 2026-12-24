package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What IAM asks Bedrock AgentCore of the resources a request names: the tags it keeps on the resource an ARN names, in
 * the account and Region the ARN names, which the request-resources table's resource-tag keys for the type take as
 * their values ({@code aws:ResourceTag/<key>}). A resource answers the tags the tag routes act on for the same ARN, so
 * a runtime's ARN with a qualifier answers the runtime's. A credential provider or a workload identity named by a
 * request is found in the one token vault or directory there is. The table asks for a consent portal, a code
 * interpreter by its name or a configuration bundle to be found too, which Floci does not serve, and for the memory an
 * event is in, through the event's id, which the path of {@code GetEvent} and {@code DeleteEvent} already names, their
 * handler reading the event in that memory alone: those have no answer.
 */
@ApplicationScoped
public class BedrockAgentCoreStoredResourceArns implements StoredResourceArns {

    /** An ARN in no particular token vault or directory, as a list of what they hold is checked on. */
    private static final Pattern OPEN_CONTAINER = Pattern.compile(":(token-vault|workload-identity-directory)/\\*");

    private final BedrockAgentCoreTagHandler tags;
    private final RegionResolver regionResolver;

    @Inject
    public BedrockAgentCoreStoredResourceArns(BedrockAgentCoreTagHandler tags, RegionResolver regionResolver) {
        this.tags = tags;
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

    /** The ARN in the {@code default} token vault or directory, the only one there is, where a request names none. */
    @Override
    public Optional<String> spelled(String arn) {
        Matcher open = OPEN_CONTAINER.matcher(arn);
        return open.find() ? Optional.of(open.replaceFirst(":$1/default")) : Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "bedrock-agentcore")) {
            return Map.of();
        }
        try {
            return StoredResourceArns.withEmptyValues(tags.listTags(AwsArnUtils.parse(arn).region(), arn));
        } catch (AwsException expected) {
            // No resource of the caller's under the ARN, or none AgentCore keeps tags on: there are no tags to read.
            return Map.of();
        }
    }
}
