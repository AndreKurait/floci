package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.secretsmanager.SecretsManagerResourceType;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

@ApplicationScoped
public class BedrockAgentCoreCredentialProviderService {

    /** What the ARN of a credential provider names, to what the provider is stored as. */
    private static final Map<BedrockAgentCoreResourceType, String> STORED_AS = Map.of(
            BedrockAgentCoreResourceType.API_KEY_CREDENTIAL_PROVIDER, "apikey",
            BedrockAgentCoreResourceType.OAUTH2_CREDENTIAL_PROVIDER, "oauth2");

    private final StorageBackend<String, ObjectNode> storage;
    private final RegionResolver regionResolver;

    @Inject
    public BedrockAgentCoreCredentialProviderService(StorageFactory storageFactory,
                                                     RegionResolver regionResolver) {
        this(storageFactory.create("bedrockagentcore", "bedrock-agentcore-credential-providers.json",
                new TypeReference<Map<String, ObjectNode>>() {}), regionResolver);
    }

    BedrockAgentCoreCredentialProviderService(StorageBackend<String, ObjectNode> storage,
                                              RegionResolver regionResolver) {
        this.storage = storage;
        this.regionResolver = regionResolver;
    }

    public synchronized ObjectNode createApiKey(ObjectNode request, String region) {
        String name = requiredName(request);
        String key = key("apikey", region, name);
        if (storage.get(key).isPresent()) {
            throw new AwsException("ConflictException", "API key credential provider already exists: " + name, 409);
        }
        String source = text(request, "apiKeySecretSource");
        if (source == null) {
            source = "MANAGED";
        }
        if (!source.equals("MANAGED") && !source.equals("EXTERNAL")) {
            throw new AwsException("ValidationException", "apiKeySecretSource must be MANAGED or EXTERNAL", 400);
        }
        String apiKey = text(request, "apiKey");
        if (apiKey != null && apiKey.length() > 65536) {
            throw new AwsException("ValidationException", "apiKey exceeds maximum length of 65536", 400);
        }
        JsonNode secretConfig = request.get("apiKeySecretConfig");
        if (source.equals("EXTERNAL")) {
            if (secretConfig == null || !secretConfig.isObject()
                    || !secretConfig.hasNonNull("secretId") || !secretConfig.hasNonNull("jsonKey")) {
                throw new AwsException("ValidationException",
                        "apiKeySecretConfig with secretId and jsonKey is required for EXTERNAL source", 400);
            }
            String secretId = JsonNodes.asText(secretConfig.path("secretId"));
            String jsonKey = JsonNodes.asText(secretConfig.path("jsonKey"));
            if (secretId.length() < 1 || secretId.length() > 2048) {
                throw new AwsException("ValidationException", "secretId must be between 1 and 2048 characters", 400);
            }
            if (jsonKey.length() < 1 || jsonKey.length() > 128) {
                throw new AwsException("ValidationException", "jsonKey must be between 1 and 128 characters", 400);
            }
        }
        BedrockAgentCoreTagValidation.validateTags(request.get("tags"));
        Instant now = Instant.now();
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.put("name", name);
        item.put("credentialProviderArn", credentialProviderArn(region, name));
        item.put("apiKeySecretSource", source);
        if (source.equals("EXTERNAL")) {
            String secretId = JsonNodes.asText(secretConfig.path("secretId"));
            String jsonKey = JsonNodes.asText(secretConfig.path("jsonKey"));
            item.putObject("apiKeySecretArn").put("secretArn", secretId);
            item.put("apiKeySecretJsonKey", jsonKey);
        } else {
            item.putObject("apiKeySecretArn").put("secretArn", managedSecretArn(region, name));
            item.put("apiKeySecretJsonKey", "apiKey");
        }
        item.put("createdTime", now.getEpochSecond());
        item.put("lastUpdatedTime", now.getEpochSecond());
        if (request.hasNonNull("tags")) {
            item.set("tags", request.get("tags").deepCopy());
        }
        storage.put(key, item);
        return item.deepCopy();
    }

    public ObjectNode getApiKey(String name, String region) {
        validateName(name);
        return storage.get(key("apikey", region, name))
                .map(ObjectNode::deepCopy)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "API key credential provider not found: " + name, 404));
    }

    public PaginatedResult<ObjectNode> listApiKeys(Integer maxResults, String nextToken, String region) {
        List<ObjectNode> items = storage.scan(k -> k.startsWith(prefix("apikey", region))).stream()
                .map(ObjectNode::deepCopy)
                .toList();
        return Pagination.paginate(items, node -> JsonNodes.asText(node.path("name")),
                maxResults, nextToken, 100, 100, "ValidationException");
    }

    public synchronized ObjectNode updateApiKey(ObjectNode request, String region) {
        String name = requiredName(request);
        ObjectNode item = getApiKey(name, region);
        String apiKey = text(request, "apiKey");
        if (apiKey != null && apiKey.length() > 65536) {
            throw new AwsException("ValidationException", "apiKey exceeds maximum length of 65536", 400);
        }
        String source = text(request, "apiKeySecretSource");
        JsonNode secretConfig = request.get("apiKeySecretConfig");
        if (source != null) {
            if (!source.equals("MANAGED") && !source.equals("EXTERNAL")) {
                throw new AwsException("ValidationException", "apiKeySecretSource must be MANAGED or EXTERNAL", 400);
            }
            item.put("apiKeySecretSource", source);
        } else {
            source = JsonNodes.asText(item.path("apiKeySecretSource"), "MANAGED");
        }
        if (source.equals("EXTERNAL")) {
            if (secretConfig == null || !secretConfig.isObject()
                    || !secretConfig.hasNonNull("secretId") || !secretConfig.hasNonNull("jsonKey")) {
                throw new AwsException("ValidationException",
                        "apiKeySecretConfig with secretId and jsonKey is required for EXTERNAL source", 400);
            }
        }
        if (secretConfig != null && secretConfig.isObject()) {
            String secretId = JsonNodes.asText(secretConfig.path("secretId"));
            String jsonKey = JsonNodes.asText(secretConfig.path("jsonKey"));
            if (secretId.length() < 1 || secretId.length() > 2048) {
                throw new AwsException("ValidationException", "secretId must be between 1 and 2048 characters", 400);
            }
            if (jsonKey.length() < 1 || jsonKey.length() > 128) {
                throw new AwsException("ValidationException", "jsonKey must be between 1 and 128 characters", 400);
            }
            item.putObject("apiKeySecretArn").put("secretArn", secretId);
            item.put("apiKeySecretJsonKey", jsonKey);
        } else if (source.equals("MANAGED")) {
            item.putObject("apiKeySecretArn").put("secretArn", managedSecretArn(region, name));
            item.put("apiKeySecretJsonKey", "apiKey");
        }
        item.put("lastUpdatedTime", Instant.now().getEpochSecond());
        storage.put(key("apikey", region, name), item);
        return item.deepCopy();
    }

    public synchronized void deleteApiKey(String name, String region) {
        getApiKey(name, region);
        storage.delete(key("apikey", region, name));
    }

    public synchronized ObjectNode createOauth2(ObjectNode request, String region) {
        String name = requiredName(request);
        String key = key("oauth2", region, name);
        if (storage.get(key).isPresent()) {
            throw new AwsException("ConflictException", "OAuth2 credential provider already exists: " + name, 409);
        }
        String vendor = text(request, "credentialProviderVendor");
        validateOauthVendor(vendor);
        JsonNode configInput = request.get("oauth2ProviderConfigInput");
        if (configInput == null || !configInput.isObject() || configInput.size() != 1) {
            throw new AwsException("ValidationException",
                    "oauth2ProviderConfigInput must contain exactly one provider configuration", 400);
        }
        Map.Entry<String, JsonNode> configEntry = configInput.properties().iterator().next();
        if (!configEntry.getKey().equals(expectedOauthConfigKey(vendor))) {
            throw new AwsException("ValidationException",
                    "oauth2ProviderConfigInput does not match credentialProviderVendor", 400);
        }
        if (!configEntry.getValue().isObject()) {
            throw new AwsException("ValidationException", "OAuth2 provider configuration must be an object", 400);
        }
        ObjectNode config = ((ObjectNode) configEntry.getValue()).deepCopy();
        validateOauthProviderConfig(vendor, config);
        String source = text(config, "clientSecretSource");
        if (source == null) {
            source = "MANAGED";
        }
        if (!source.equals("MANAGED") && !source.equals("EXTERNAL")) {
            throw new AwsException("ValidationException", "clientSecretSource must be MANAGED or EXTERNAL", 400);
        }
        JsonNode secretConfig = config.get("clientSecretConfig");
        if (source.equals("EXTERNAL")) {
            validateSecretReference(secretConfig, "clientSecretConfig");
        }
        String clientSecret = text(config, "clientSecret");
        if (clientSecret != null && clientSecret.length() > 2048) {
            throw new AwsException("ValidationException", "clientSecret exceeds maximum length of 2048", 400);
        }
        BedrockAgentCoreTagValidation.validateTags(request.get("tags"));

        Instant now = Instant.now();
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        item.put("name", name);
        item.put("credentialProviderArn", oauthCredentialProviderArn(region, name));
        item.put("credentialProviderVendor", vendor);
        item.put("callbackUrl", "https://" + AwsEndpoints.host("bedrock-agentcore", region) + "/oauth2/callback");
        item.put("clientSecretSource", source);
        if (source.equals("EXTERNAL")) {
            item.putObject("clientSecretArn").put("secretArn", JsonNodes.asText(secretConfig.path("secretId")));
            item.put("clientSecretJsonKey", JsonNodes.asText(secretConfig.path("jsonKey")));
        } else {
            item.putObject("clientSecretArn").put("secretArn", managedOauthSecretArn(region, name));
            item.put("clientSecretJsonKey", "clientSecret");
        }
        ObjectNode outputUnion = item.putObject("oauth2ProviderConfigOutput");
        outputUnion.set(configEntry.getKey(), oauthOutputConfig(vendor, config));
        item.put("status", "READY");
        item.put("createdTime", now.getEpochSecond());
        item.put("lastUpdatedTime", now.getEpochSecond());
        if (request.hasNonNull("tags")) {
            item.set("tags", request.get("tags").deepCopy());
        }
        storage.put(key, item);
        return item.deepCopy();
    }

    public ObjectNode getOauth2(String name, String region) {
        validateName(name);
        return storage.get(key("oauth2", region, name))
                .map(ObjectNode::deepCopy)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "OAuth2 credential provider not found: " + name, 404));
    }

    public PaginatedResult<ObjectNode> listOauth2(Integer maxResults, String nextToken, String region) {
        List<ObjectNode> items = storage.scan(k -> k.startsWith(prefix("oauth2", region))).stream()
                .map(ObjectNode::deepCopy)
                .toList();
        return Pagination.paginate(items, node -> JsonNodes.asText(node.path("name")),
                maxResults, nextToken, 20, 20, "ValidationException");
    }

    public synchronized ObjectNode updateOauth2(ObjectNode request, String region) {
        String name = requiredName(request);
        ObjectNode item = getOauth2(name, region);
        String vendor = text(request, "credentialProviderVendor");
        validateOauthVendor(vendor);
        JsonNode configInput = request.get("oauth2ProviderConfigInput");
        if (configInput == null || !configInput.isObject() || configInput.size() != 1) {
            throw new AwsException("ValidationException",
                    "oauth2ProviderConfigInput must contain exactly one provider configuration", 400);
        }
        Map.Entry<String, JsonNode> configEntry = configInput.properties().iterator().next();
        if (!configEntry.getKey().equals(expectedOauthConfigKey(vendor)) || !configEntry.getValue().isObject()) {
            throw new AwsException("ValidationException",
                    "oauth2ProviderConfigInput does not match credentialProviderVendor", 400);
        }
        ObjectNode config = ((ObjectNode) configEntry.getValue()).deepCopy();
        validateOauthProviderConfig(vendor, config);
        String source = text(config, "clientSecretSource");
        if (source == null) {
            source = JsonNodes.asText(item.path("clientSecretSource"), "MANAGED");
        }
        if (!source.equals("MANAGED") && !source.equals("EXTERNAL")) {
            throw new AwsException("ValidationException", "clientSecretSource must be MANAGED or EXTERNAL", 400);
        }
        JsonNode secretConfig = config.get("clientSecretConfig");
        if (source.equals("EXTERNAL")) {
            validateSecretReference(secretConfig, "clientSecretConfig");
        }
        String clientSecret = text(config, "clientSecret");
        if (clientSecret != null && clientSecret.length() > 2048) {
            throw new AwsException("ValidationException", "clientSecret exceeds maximum length of 2048", 400);
        }
        item.put("credentialProviderVendor", vendor);
        item.put("clientSecretSource", source);
        if (source.equals("EXTERNAL")) {
            item.putObject("clientSecretArn").put("secretArn", JsonNodes.asText(secretConfig.path("secretId")));
            item.put("clientSecretJsonKey", JsonNodes.asText(secretConfig.path("jsonKey")));
        } else {
            item.putObject("clientSecretArn").put("secretArn", managedOauthSecretArn(region, name));
            item.put("clientSecretJsonKey", "clientSecret");
        }
        ObjectNode outputUnion = JsonNodeFactory.instance.objectNode();
        outputUnion.set(configEntry.getKey(), oauthOutputConfig(vendor, config));
        item.set("oauth2ProviderConfigOutput", outputUnion);
        item.put("status", "READY");
        item.put("lastUpdatedTime", Instant.now().getEpochSecond());
        storage.put(key("oauth2", region, name), item);
        return item.deepCopy();
    }

    public synchronized void deleteOauth2(String name, String region) {
        getOauth2(name, region);
        storage.delete(key("oauth2", region, name));
    }

    /** Puts the settings of a provider back as an earlier answer gave them. Its tags stay as they are. */
    public synchronized void restore(ObjectNode provider, String region) {
        String arn = tagArn(JsonNodes.asText(provider.path("credentialProviderArn")));
        String key = keyByArn(region, arn);
        Map<String, String> tags = getTagsByArn(region, arn);
        ObjectNode restored = provider.deepCopy();
        tags.forEach(restored.putObject("tags")::put);
        storage.put(key, restored);
    }

    /** The ARN the tag calls take for the provider {@code credentialProviderArn} names. */
    public static String tagArn(String credentialProviderArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(credentialProviderArn);
        return AwsArnUtils.Arn.of(BedrockAgentCoreArns.SERVICE, arn.region(), arn.accountId(), arn.resource())
                .toString();
    }

    static boolean isTaggable(String arn) {
        return STORED_AS.keySet().stream().anyMatch(type -> BedrockAgentCoreArns.named(arn, type).isPresent());
    }

    /**
     * The tags of the provider {@code arn} names. {@code TagResource} takes the ARNs of {@code bedrock-agentcore}
     * alone, though a provider's own names {@code acps}.
     */
    public Map<String, String> getTagsByArn(String region, String arn) {
        return BedrockAgentCoreNodeTags.read(storage, keyByArn(region, arn), arn);
    }

    public synchronized void tagByArn(String region, String arn, Map<String, String> tags) {
        BedrockAgentCoreNodeTags.change(storage, keyByArn(region, arn), arn, held -> TagCommits.with(held, tags));
    }

    public synchronized void untagByArn(String region, String arn, List<String> tagKeys) {
        BedrockAgentCoreNodeTags.change(storage, keyByArn(region, arn), arn,
                held -> TagCommits.without(held, tagKeys));
    }

    private static String keyByArn(String region, String arn) {
        return STORED_AS.entrySet().stream()
                .flatMap(stored -> BedrockAgentCoreArns.named(arn, stored.getKey()).stream()
                        .map(provider -> key(stored.getValue(), region, provider.id())))
                .findFirst()
                .orElseThrow(() -> new AwsException("ValidationException", "Unsupported resource ARN: " + arn, 400));
    }

    private String credentialProviderArn(String region, String name) {
        return AwsArnUtils.Arn.of("acps", region, regionResolver.getAccountId(),
                BedrockAgentCoreResourceType.API_KEY_CREDENTIAL_PROVIDER.prefix() + name).toString();
    }

    private String managedSecretArn(String region, String name) {
        return AwsArnUtils.Arn.of("secretsmanager", region, regionResolver.getAccountId(),
                SecretsManagerResourceType.SECRET.resource("agentcore-" + name)).toString();
    }

    private String oauthCredentialProviderArn(String region, String name) {
        return AwsArnUtils.Arn.of("acps", region, regionResolver.getAccountId(),
                BedrockAgentCoreResourceType.OAUTH2_CREDENTIAL_PROVIDER.prefix() + name).toString();
    }

    private String managedOauthSecretArn(String region, String name) {
        return AwsArnUtils.Arn.of("secretsmanager", region, regionResolver.getAccountId(),
                SecretsManagerResourceType.SECRET.resource("agentcore-oauth2-" + name)).toString();
    }

    private static ObjectNode oauthOutputConfig(String vendor, ObjectNode config) {
        ObjectNode output = JsonNodeFactory.instance.objectNode();
        if (config.hasNonNull("clientId")) {
            output.put("clientId", JsonNodes.asText(config.get("clientId")));
        }
        if ("CustomOauth2".equals(vendor)) {
            if (config.has("oauthDiscovery")) {
                output.set("oauthDiscovery", config.get("oauthDiscovery").deepCopy());
            }
            for (String field : List.of("clientAuthenticationMethod", "onBehalfOfTokenExchangeConfig",
                    "tokenRefreshConfig", "privateEndpoint", "privateEndpointOverrides", "certificateConfigurations",
                    "privateKeyJwtConfig")) {
                if (config.has(field)) {
                    output.set(field, config.get(field).deepCopy());
                }
            }
        } else {
            output.set("oauthDiscovery", syntheticOauthDiscovery(vendor, config));
        }
        return output;
    }

    /** The vendor's endpoints, those of the application's own tenant where {@code config} gives them. */
    private static ObjectNode syntheticOauthDiscovery(String vendor, ObjectNode config) {
        ObjectNode discovery = JsonNodeFactory.instance.objectNode();
        ObjectNode metadata = discovery.putObject("authorizationServerMetadata");
        String slug = vendor.replace("Oauth2", "").toLowerCase();
        metadata.put("issuer", "https://" + slug + ".oauth.local");
        metadata.put("authorizationEndpoint", "https://" + slug + ".oauth.local/authorize");
        metadata.put("tokenEndpoint", "https://" + slug + ".oauth.local/token");
        for (String field : List.of("issuer", "authorizationEndpoint", "tokenEndpoint")) {
            if (config.hasNonNull(field)) {
                metadata.put(field, JsonNodes.asText(config.get(field)));
            }
        }
        return discovery;
    }

    private static void validateOauthVendor(String vendor) {
        if (vendor == null || !Set.of(
                "GoogleOauth2", "GithubOauth2", "SlackOauth2", "SalesforceOauth2", "MicrosoftOauth2",
                "CustomOauth2", "AtlassianOauth2", "LinkedinOauth2", "XOauth2", "OktaOauth2",
                "OneLoginOauth2", "PingOneOauth2", "FacebookOauth2", "YandexOauth2", "RedditOauth2",
                "ZoomOauth2", "TwitchOauth2", "SpotifyOauth2", "DropboxOauth2", "NotionOauth2",
                "HubspotOauth2", "CyberArkOauth2", "FusionAuthOauth2", "Auth0Oauth2", "CognitoOauth2")
                .contains(vendor)) {
            throw new AwsException("ValidationException", "credentialProviderVendor is invalid", 400);
        }
    }

    private static String expectedOauthConfigKey(String vendor) {
        return switch (vendor) {
            case "GoogleOauth2" -> "googleOauth2ProviderConfig";
            case "GithubOauth2" -> "githubOauth2ProviderConfig";
            case "SlackOauth2" -> "slackOauth2ProviderConfig";
            case "SalesforceOauth2" -> "salesforceOauth2ProviderConfig";
            case "MicrosoftOauth2" -> "microsoftOauth2ProviderConfig";
            case "CustomOauth2" -> "customOauth2ProviderConfig";
            case "AtlassianOauth2" -> "atlassianOauth2ProviderConfig";
            case "LinkedinOauth2" -> "linkedinOauth2ProviderConfig";
            default -> "includedOauth2ProviderConfig";
        };
    }

    private static void validateOauthProviderConfig(String vendor, ObjectNode config) {
        if ("CustomOauth2".equals(vendor)) {
            JsonNode discovery = config.get("oauthDiscovery");
            if (discovery == null || !discovery.isObject() || discovery.size() != 1) {
                throw new AwsException("ValidationException",
                        "custom OAuth2 configuration requires exactly one oauthDiscovery member", 400);
            }
            if (discovery.has("discoveryUrl")) {
                String discoveryUrl = JsonNodes.asText(discovery.path("discoveryUrl"));
                if (!discoveryUrl.matches(".+/\\.well-known/(openid-configuration|oauth-authorization-server)")) {
                    throw new AwsException("ValidationException", "oauthDiscovery.discoveryUrl is invalid", 400);
                }
            } else if (discovery.has("authorizationServerMetadata")) {
                JsonNode metadata = discovery.get("authorizationServerMetadata");
                if (metadata == null || !metadata.isObject()
                        || !metadata.hasNonNull("issuer")
                        || !metadata.hasNonNull("authorizationEndpoint")
                        || !metadata.hasNonNull("tokenEndpoint")) {
                    throw new AwsException("ValidationException",
                            "authorizationServerMetadata requires issuer, authorizationEndpoint, and tokenEndpoint", 400);
                }
            } else {
                throw new AwsException("ValidationException", "oauthDiscovery union member is invalid", 400);
            }
        } else {
            String clientId = text(config, "clientId");
            if (clientId == null || clientId.length() < 1 || clientId.length() > 256) {
                throw new AwsException("ValidationException", "clientId must be between 1 and 256 characters", 400);
            }
        }
        String clientId = text(config, "clientId");
        if (clientId != null && clientId.length() > 256) {
            throw new AwsException("ValidationException", "clientId must not exceed 256 characters", 400);
        }
    }

    private static void validateSecretReference(JsonNode secretConfig, String fieldName) {
        if (secretConfig == null || !secretConfig.isObject()
                || !secretConfig.hasNonNull("secretId") || !secretConfig.hasNonNull("jsonKey")) {
            throw new AwsException("ValidationException",
                    fieldName + " with secretId and jsonKey is required", 400);
        }
        String secretId = JsonNodes.asText(secretConfig.path("secretId"));
        String jsonKey = JsonNodes.asText(secretConfig.path("jsonKey"));
        if (secretId.length() < 1 || secretId.length() > 2048) {
            throw new AwsException("ValidationException", "secretId must be between 1 and 2048 characters", 400);
        }
        if (jsonKey.length() < 1 || jsonKey.length() > 128) {
            throw new AwsException("ValidationException", "jsonKey must be between 1 and 128 characters", 400);
        }
    }

    private static String requiredName(ObjectNode request) {
        String name = text(request, "name");
        validateName(name);
        return name;
    }

    private static void validateName(String name) {
        if (name == null || name.length() < 1 || name.length() > 128 || !name.matches("[a-zA-Z0-9\\-_]+")) {
            throw new AwsException("ValidationException", "name must match [a-zA-Z0-9\\-_]+ and be 1-128 characters", 400);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    private static String key(String type, String region, String name) {
        return prefix(type, region) + name;
    }

    private static String prefix(String type, String region) {
        return "credential-provider:" + type + ":" + region + ":";
    }
}
