package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.bedrockagentcorecontrol.model.Gateway;
import io.floci.aws.services.bedrockagentcorecontrol.model.GatewayTarget;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** CRUD for AgentCore gateways and their targets. Metadata registry only. */
@ApplicationScoped
public class BedrockAgentCoreGatewayService {

    // The service's own monitor is the one lock of a stored gateway's writes (tags, update, targets, delete). It is a
    // leaf: no other lock is taken while it is held, only the store, so it cannot take part in a deadlock. A tag
    // write holds it for its whole read, change and store, so a failed store's restore never overwrites another
    // caller's committed change, and a gateway a delete has removed is not put back.

    private static final String ARN_SERVICE = "bedrock-agentcore";
    private static final String STATUS_READY = "READY";
    private static final String STATUS_DELETING = "DELETING";
    private static final String LOWER = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final int DEFAULT_PAGE = 100;
    private static final int MAX_PAGE = 1000;
    private static final String CUSTOM_JWT = "CUSTOM_JWT";
    private static final List<String> AUTHORIZER_TYPES =
            List.of(CUSTOM_JWT, "AWS_IAM", "NONE", "AUTHENTICATE_ONLY");
    private static final String KMS_KEY = "kmsKeyArn";
    private static final List<String> GATEWAY_SETTINGS = List.of("protocolConfiguration", "authorizerConfiguration",
            KMS_KEY, "customTransformConfiguration", "interceptorConfigurations", "policyEngineConfiguration",
            "exceptionLevel", "wafConfiguration", "domainOverride", "workloadIdentityTemplateArn");
    private static final List<String> TARGET_SETTINGS = List.of("credentialProviderConfigurations",
            "metadataConfiguration", "privateEndpoint", "certificateConfigurations");

    private final StorageBackend<String, Gateway> storage;
    private final RegionResolver regionResolver;
    private final BedrockAgentCoreGatewayKeys keys;

    @Inject
    public BedrockAgentCoreGatewayService(StorageFactory storageFactory, RegionResolver regionResolver,
                                          BedrockAgentCoreGatewayKeys keys) {
        this(storageFactory.create("bedrockagentcore", "bedrock-agentcore-gateways.json",
                new TypeReference<Map<String, Gateway>>() {}), regionResolver, keys);
    }

    BedrockAgentCoreGatewayService(StorageBackend<String, Gateway> storage, RegionResolver regionResolver,
                                   BedrockAgentCoreGatewayKeys keys) {
        this.storage = storage;
        this.regionResolver = regionResolver;
        this.keys = keys;
    }

    public Gateway create(String name, String authorizerType, String roleArn, String description,
                          Map<String, String> tags, String region) {
        return create(name, authorizerType, roleArn, description, null, tags, null, region);
    }

    /** Creates a gateway with the settings {@code request} has ({@link Gateway#getSettings}). */
    public Gateway create(String name, String authorizerType, String roleArn, String description,
                          JsonNode request, Map<String, String> tags, String clientToken, String region) {
        ObjectNode settings = settings(request, GATEWAY_SETTINGS);
        validate(name, authorizerType, roleArn, settings);
        Optional<Gateway> made = madeBefore(name, clientToken, region);
        if (made.isPresent()) {
            return made.get();
        }
        Instant now = Instant.now();
        String id = sanitize(name) + "-" + BedrockAgentCoreControllerSupport.random(LOWER, 10);
        Gateway gateway = new Gateway();
        gateway.setGatewayId(id);
        gateway.setName(name);
        gateway.setRoleArn(roleArn);
        gateway.setAuthorizerType(authorizerType);
        gateway.setProtocolType("MCP");
        gateway.setStatus(STATUS_READY);
        gateway.setDescription(description);
        gateway.setSettings(settings);
        gateway.setClientToken(clientToken);
        gateway.setGatewayUrl("https://" + id + ".gateway." + AwsEndpoints.host("bedrock-agentcore", region));
        gateway.setWorkloadIdentityArn(regionResolver.buildArn(ARN_SERVICE, region,
                BedrockAgentCoreResourceType.WORKLOAD_IDENTITY.resource(id)));
        gateway.setCreatedAt(now);
        gateway.setUpdatedAt(now);
        gateway.setAccountId(regionResolver.getAccountId());
        if (tags != null) {
            gateway.getTags().putAll(tags);
        }
        // Before the monitor is held: AWS KMS and IAM decide on the key.
        if (settings.has(KMS_KEY)) {
            keys.use(roleArn, kmsKey(settings), gatewayArn(gateway, region));
        }
        synchronized (this) {
            made = madeBefore(name, clientToken, region);
            if (made.isPresent()) {
                return made.get();
            }
            storage.put(key(region, id), gateway);
            return gateway;
        }
    }

    /** The gateway a request with {@code clientToken} made before. Where none did, {@code name} has to be free. */
    private Optional<Gateway> madeBefore(String name, String clientToken, String region) {
        List<Gateway> held = storage.scan(k -> k.startsWith(keyPrefix(region)));
        Optional<Gateway> made = held.stream()
                .filter(gateway -> clientToken != null && clientToken.equals(gateway.getClientToken())).findFirst();
        if (made.isEmpty() && held.stream().anyMatch(gateway -> name.equals(gateway.getName()))) {
            throw new AwsException("ConflictException", "A gateway with name '" + name + "' already exists.", 409);
        }
        return made;
    }

    /** The key {@code settings} name, {@code ""} where they name none. */
    private static String kmsKey(JsonNode settings) {
        return settings == null ? "" : JsonNodes.asText(settings.path(KMS_KEY));
    }

    private static void validate(String name, String authorizerType, String roleArn, ObjectNode settings) {
        if (name == null || name.isBlank()) {
            throw new AwsException("ValidationException", "name is required", 400);
        }
        if (authorizerType == null || authorizerType.isBlank()) {
            throw new AwsException("ValidationException", "authorizerType is required", 400);
        }
        if (!AUTHORIZER_TYPES.contains(authorizerType)) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notInEnum(authorizerType, "authorizerType", AUTHORIZER_TYPES));
        }
        if (roleArn == null || roleArn.isBlank()) {
            throw new AwsException("ValidationException", "roleArn is required", 400);
        }
        if (CUSTOM_JWT.equals(authorizerType) && settings.path("authorizerConfiguration").isEmpty()) {
            throw new AwsException("ValidationException",
                    "authorizerConfiguration is required when authorizerType is CUSTOM_JWT", 400);
        }
    }

    private static ObjectNode settings(JsonNode request, List<String> names) {
        ObjectNode settings = JsonNodeFactory.instance.objectNode();
        if (request != null) {
            names.stream().filter(request::hasNonNull)
                    .forEach(name -> settings.set(name, request.get(name).deepCopy()));
        }
        return settings;
    }

    // ── Tagging ──

    public Map<String, String> getTagsByArn(String region, String arn) {
        return new HashMap<>(findByArn(region, arn).getTags());
    }

    public void tagByArn(String region, String arn, Map<String, String> tags) {
        synchronized (this) {
            Gateway gateway = findByArn(region, arn);
            Map<String, String> previous = gateway.getTags();
            gateway.setTags(TagCommits.with(previous, tags));
            TagCommits.put(storage, key(region, gateway.getGatewayId()), gateway, previous, gateway::setTags);
        }
    }

    public void untagByArn(String region, String arn, List<String> keys) {
        synchronized (this) {
            Gateway gateway = findByArn(region, arn);
            Map<String, String> previous = gateway.getTags();
            gateway.setTags(TagCommits.without(previous, keys));
            TagCommits.put(storage, key(region, gateway.getGatewayId()), gateway, previous, gateway::setTags);
        }
    }

    private Gateway findByArn(String region, String arn) {
        String resource = BedrockAgentCoreArns.resource(arn);
        if (resource == null || !resource.startsWith(BedrockAgentCoreResourceType.GATEWAY.prefix())) {
            throw new AwsException("ValidationException", "Unsupported resource ARN: " + arn, 400);
        }
        return get(resource.substring(BedrockAgentCoreResourceType.GATEWAY.prefix().length()), region);
    }

    public Gateway get(String id, String region) {
        return storage.get(key(region, id))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Gateway not found: " + id, 404));
    }

    /** Gives the gateway what the request has in place of all it had: a member left out is reset. */
    public Gateway update(String id, String name, String authorizerType, String roleArn,
                          String description, JsonNode request, String region) {
        Gateway gateway = get(id, region);
        ObjectNode settings = settings(request, GATEWAY_SETTINGS);
        validate(name, authorizerType, roleArn, settings);
        if (!name.equals(gateway.getName())) {
            throw new AwsException("ValidationException", "The name of a gateway cannot be changed.", 400);
        }
        if (settings.has(KMS_KEY) && !(kmsKey(settings).equals(kmsKey(gateway.getSettings()))
                && roleArn.equals(gateway.getRoleArn()))) {
            keys.use(roleArn, kmsKey(settings), gatewayArn(gateway, region));
        }
        return replace(id, authorizerType, roleArn, description, request, region);
    }

    /**
     * Gives the gateway these values in place of all it had. Its key is not asked for: {@link #update} did, and a stack
     * puts back the one the gateway had.
     */
    public synchronized Gateway replace(String id, String authorizerType, String roleArn, String description,
                                        JsonNode request, String region) {
        Gateway gateway = get(id, region);
        gateway.setAuthorizerType(authorizerType);
        gateway.setRoleArn(roleArn);
        gateway.setDescription(description);
        gateway.setSettings(settings(request, GATEWAY_SETTINGS));
        gateway.setUpdatedAt(Instant.now());
        storage.put(key(region, id), gateway);
        return gateway;
    }

    public synchronized Gateway delete(String id, String region) {
        Gateway gateway = get(id, region);
        storage.delete(key(region, id));
        gateway.setStatus(STATUS_DELETING);
        return gateway;
    }

    public PaginatedResult<Gateway> list(Integer maxResults, String nextToken, String region) {
        String prefix = keyPrefix(region);
        List<Gateway> all = storage.scan(k -> k.startsWith(prefix));
        return Pagination.paginate(
                all,
                Gateway::getGatewayId,
                maxResults,
                nextToken,
                DEFAULT_PAGE,
                MAX_PAGE,
                "ValidationException");
    }

    public String gatewayArn(Gateway gateway, String region) {
        return regionResolver.buildArn(ARN_SERVICE, region, BedrockAgentCoreResourceType.GATEWAY.prefix() + gateway.getGatewayId());
    }

    // ── Targets ──

    /** Creates a target with the settings {@code request} has ({@link GatewayTarget#getSettings}). */
    public synchronized GatewayTarget createTarget(String gatewayId, String name, JsonNode targetConfiguration,
                                                   String description, JsonNode request, String clientToken,
                                                   String region) {
        if (targetConfiguration == null || targetConfiguration.isNull()) {
            throw new AwsException("ValidationException", "targetConfiguration is required", 400);
        }
        Gateway gateway = get(gatewayId, region);
        if (clientToken != null) {
            for (GatewayTarget held : gateway.getTargets()) {
                if (clientToken.equals(held.getClientToken())) {
                    return held;
                }
            }
        }
        requireFreeName(gateway, name, null);
        Instant now = Instant.now();
        GatewayTarget target = new GatewayTarget();
        target.setTargetId(BedrockAgentCoreControllerSupport.randomAlphanumeric(10));
        target.setName(name);
        target.setStatus(STATUS_READY);
        target.setTargetConfiguration(targetConfiguration);
        target.setDescription(description);
        target.setSettings(settings(request, TARGET_SETTINGS));
        target.setClientToken(clientToken);
        target.setCreatedAt(now);
        target.setUpdatedAt(now);
        gateway.getTargets().add(target);
        storage.put(key(region, gatewayId), gateway);
        return target;
    }

    public GatewayTarget getTarget(String gatewayId, String targetId, String region) {
        return findTarget(get(gatewayId, region), targetId);
    }

    /** Changes what the request has of the target and leaves the rest as it is. */
    public synchronized GatewayTarget updateTarget(String gatewayId, String targetId, String name,
                                                   JsonNode targetConfiguration, String description,
                                                   JsonNode request, String region) {
        GatewayTarget target = getTarget(gatewayId, targetId, region);
        ObjectNode settings = settings(target.getSettings(), TARGET_SETTINGS);
        settings.setAll(settings(request, TARGET_SETTINGS));
        return replaceTarget(gatewayId, targetId, name != null ? name : target.getName(),
                targetConfiguration != null ? targetConfiguration : target.getTargetConfiguration(),
                description != null ? description : target.getDescription(), settings, region);
    }

    /** Gives the target these values in place of all it had. */
    public synchronized GatewayTarget replaceTarget(String gatewayId, String targetId, String name,
                                                    JsonNode targetConfiguration, String description,
                                                    JsonNode settings, String region) {
        Gateway gateway = get(gatewayId, region);
        GatewayTarget target = findTarget(gateway, targetId);
        requireFreeName(gateway, name, targetId);
        target.setName(name);
        target.setTargetConfiguration(targetConfiguration);
        target.setDescription(description);
        target.setSettings(settings);
        target.setUpdatedAt(Instant.now());
        storage.put(key(region, gatewayId), gateway);
        return target;
    }

    public synchronized GatewayTarget deleteTarget(String gatewayId, String targetId, String region) {
        Gateway gateway = get(gatewayId, region);
        GatewayTarget target = findTarget(gateway, targetId);
        gateway.getTargets().removeIf(t -> targetId.equals(t.getTargetId()));
        target.setStatus(STATUS_DELETING);
        storage.put(key(region, gatewayId), gateway);
        return target;
    }

    public PaginatedResult<GatewayTarget> listTargets(String gatewayId, Integer maxResults, String nextToken, String region) {
        Gateway gateway = get(gatewayId, region);
        return Pagination.paginate(
                gateway.getTargets(),
                GatewayTarget::getTargetId,
                maxResults,
                nextToken,
                DEFAULT_PAGE,
                MAX_PAGE,
                "ValidationException");
    }

    private static void requireFreeName(Gateway gateway, String name, String targetId) {
        if (name != null && gateway.getTargets().stream()
                .anyMatch(held -> name.equals(held.getName()) && !held.getTargetId().equals(targetId))) {
            throw new AwsException("ConflictException",
                    "A target with name '" + name + "' already exists on the gateway.", 409);
        }
    }

    private GatewayTarget findTarget(Gateway gateway, String targetId) {
        return gateway.getTargets().stream()
                .filter(t -> t.getTargetId().equals(targetId))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Gateway target not found: " + targetId, 404));
    }

    private static String sanitize(String name) {
        String s = name.toLowerCase().replaceAll("[^a-z0-9]", "");
        if (s.isEmpty()) {
            s = "gw";
        }
        return s.length() > 40 ? s.substring(0, 40) : s;
    }


    private static String key(String region, String id) {
        return keyPrefix(region) + id;
    }

    private static String keyPrefix(String region) {
        return "gateway:" + region + ":";
    }
}
