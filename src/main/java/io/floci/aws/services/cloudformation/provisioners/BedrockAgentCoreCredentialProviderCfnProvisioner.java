package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreCredentialProviderService;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions the API key and OAuth2 credential providers of Bedrock AgentCore. The physical ID and {@code Ref} are the
 * ARN, the schema's {@code primaryIdentifier}; the API names a provider by the last part of it.
 *
 * <p>AgentCore answers no key and no client secret, and Floci keeps none, so what an update puts back holds none
 * either.
 */
@ApplicationScoped
public class BedrockAgentCoreCredentialProviderCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String API_KEY = "AWS::BedrockAgentCore::ApiKeyCredentialProvider";
    private static final String OAUTH2 = "AWS::BedrockAgentCore::OAuth2CredentialProvider";

    private static final ApiShapeConverter.Rules API_NAMES = new ApiShapeConverter.Rules(Map.of(),
            Set.of("AdditionalHeaderClaims", "AdditionalPayloadClaims", "Tags"), Set.of(), true);

    private final BedrockAgentCoreCredentialProviderService providers;

    @Inject
    public BedrockAgentCoreCredentialProviderCfnProvisioner(BedrockAgentCoreCredentialProviderService providers) {
        this.providers = providers;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(API_KEY, OAUTH2);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        PropertyChanges changes = ctx.changes(r.getResourceType(), props);
        boolean creates = !ctx.isUpdate() || stub || changes.requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        boolean configured = changes.written().isEmpty() || !ctx.leavesAllBut(r.getResourceType(), props, "Tags");
        switch (r.getResourceType()) {
            case API_KEY -> apiKey(r, values, tags, creates, configured, ctx);
            case OAUTH2 -> oauth2(r, values, tags, creates, configured, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void apiKey(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                        boolean configured, ProvisionContext ctx) {
        ObjectNode request = request(take(values, "Name", "ApiKey", "ApiKeySecretConfig", "ApiKeySecretSource"));
        write(r, request, tags, creates, ctx, () -> providers.createApiKey(request, ctx.region()), () -> {
            // A template that gives the key no more leaves it as it is.
            if (configured && request.size() > 1) {
                providers.updateApiKey(request, ctx.region());
            }
        });
        ObjectNode provider = providers.getApiKey(name(r.getPhysicalId()), ctx.region());
        r.getAttributes().put("ApiKeySecretArn.SecretArn", text(provider.path("apiKeySecretArn"), "secretArn"));
        r.getAttributes().put("ApiKeySecretJsonKey", text(provider, "apiKeySecretJsonKey"));
        publish(r, provider);
    }

    private void oauth2(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                        boolean configured, ProvisionContext ctx) {
        ObjectNode request = request(take(values, "Name", "CredentialProviderVendor", "Oauth2ProviderConfigInput"));
        write(r, request, tags, creates, ctx, () -> providers.createOauth2(request, ctx.region()), () -> {
            if (configured && request.has("oauth2ProviderConfigInput")) {
                providers.updateOauth2(request, ctx.region());
            }
        });
        ObjectNode provider = providers.getOauth2(name(r.getPhysicalId()), ctx.region());
        r.getAttributes().put("ClientSecretArn.SecretArn", text(provider.path("clientSecretArn"), "secretArn"));
        r.getAttributes().put("ClientSecretJsonKey", text(provider, "clientSecretJsonKey"));
        r.getAttributes().put("ClientSecretSource", text(provider, "clientSecretSource"));
        r.getAttributes().put("CallbackUrl", text(provider, "callbackUrl"));
        r.getAttributes().put("Status", text(provider, "status"));
        publish(r, provider);
    }

    private interface Create {
        ObjectNode run();
    }

    private void write(StackResource r, ObjectNode request, Map<String, String> tags, boolean creates,
                       ProvisionContext ctx, Create create, Runnable update) {
        if (creates) {
            if (!tags.isEmpty()) {
                tags.forEach(request.putObject("tags")::put);
            }
            create(r.getResourceType(), text(request, "name"), "ConflictException", () ->
                    r.setPhysicalId(text(create.run(), "credentialProviderArn")));
        } else {
            change(r, BedrockAgentCoreCredentialProviderService.tagArn(r.getPhysicalId()), tags, ctx, update);
        }
    }

    private static void publish(StackResource r, ObjectNode provider) {
        r.getAttributes().put("CredentialProviderArn", r.getPhysicalId());
        r.getAttributes().put("CreatedTime", time(provider, "createdTime"));
        r.getAttributes().put("LastUpdatedTime", time(provider, "lastUpdatedTime"));
    }

    private static String time(ObjectNode provider, String name) {
        return Instant.ofEpochSecond(provider.path(name).asLong()).toString();
    }

    private static ObjectNode request(ObjectNode declared) {
        return (ObjectNode) ApiShapeConverter.convert(declared, API_NAMES);
    }

    /** The name a provider's ARN ends with. */
    private static String name(String arn) {
        String resource = AwsArnUtils.parse(arn).resource();
        return resource.substring(resource.lastIndexOf('/') + 1);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return API_KEY.equals(resourceType) ? providers.getApiKey(name(physicalId), region)
                : providers.getOauth2(name(physicalId), region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        providers.restore((ObjectNode) held, region);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return providers.getTagsByArn(region, arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        providers.tagByArn(region, arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        providers.untagByArn(region, arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (API_KEY.equals(resourceType)) {
                providers.deleteApiKey(name(physicalId), region);
            } else {
                providers.deleteOauth2(name(physicalId), region);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
