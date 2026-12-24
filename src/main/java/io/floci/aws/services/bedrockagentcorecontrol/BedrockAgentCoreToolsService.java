package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@ApplicationScoped
public class BedrockAgentCoreToolsService {

    private static final Pattern TOOL_NAME = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]{0,47}");

    /** What the ARN of a tool names, to what the tool is stored as. */
    private static final Map<BedrockAgentCoreResourceType, BedrockAgentCoreResourceType> STORED_AS = Map.of(
            BedrockAgentCoreResourceType.BROWSER_CUSTOM, BedrockAgentCoreResourceType.BROWSER,
            BedrockAgentCoreResourceType.BROWSER_PROFILE, BedrockAgentCoreResourceType.BROWSER_PROFILE,
            BedrockAgentCoreResourceType.CODE_INTERPRETER_CUSTOM, BedrockAgentCoreResourceType.CODE_INTERPRETER);

    private final StorageBackend<String, ObjectNode> storage;
    private final RegionResolver regionResolver;

    @Inject
    public BedrockAgentCoreToolsService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory.create("bedrockagentcore", "bedrock-agentcore-tools.json",
                new TypeReference<Map<String, ObjectNode>>() {}), regionResolver);
    }

    BedrockAgentCoreToolsService(StorageBackend<String, ObjectNode> storage, RegionResolver regionResolver) {
        this.storage = storage;
        this.regionResolver = regionResolver;
    }

    public ObjectNode createBrowser(ObjectNode request, String region) {
        String name = requiredText(request, "name");
        if (!TOOL_NAME.matcher(name).matches()) {
            throw new AwsException("ValidationException",
                    "name must match [a-zA-Z][a-zA-Z0-9_]{0,47}", 400);
        }
        JsonNode networkConfiguration = request.get("networkConfiguration");
        if (networkConfiguration == null || !networkConfiguration.isObject()) {
            throw new AwsException("ValidationException", "networkConfiguration is required", 400);
        }
        validateNetworkConfiguration(networkConfiguration, false);
        validateCommonCreateFields(request, true);
        String clientToken = optionalText(request, "clientToken");
        if (clientToken != null) {
            if (clientToken.length() < 33 || clientToken.length() > 256
                    || !clientToken.matches("[a-zA-Z0-9](-*[a-zA-Z0-9]){0,256}")) {
                throw new AwsException("ValidationException", "clientToken does not satisfy length or pattern constraints", 400);
            }
            ObjectNode existing = findByClientToken(BedrockAgentCoreResourceType.BROWSER, region, clientToken);
            if (existing != null) {
                return existing.deepCopy();
            }
        }
        if (findByName(BedrockAgentCoreResourceType.BROWSER, region, name) != null) {
            throw new AwsException("ConflictException", "Browser already exists: " + name, 409);
        }

        String id = name + "-" + BedrockAgentCoreControllerSupport.randomAlphanumeric(10);
        Instant now = Instant.now();
        ObjectNode browser = request.deepCopy();
        browser.put("browserId", id);
        browser.put("browserArn", regionResolver.buildArn("bedrock-agentcore", region, BedrockAgentCoreResourceType.BROWSER_CUSTOM.resource(id)));
        browser.put("status", "READY");
        browser.put("createdAt", now.toString());
        browser.put("lastUpdatedAt", now.toString());
        storage.put(key(BedrockAgentCoreResourceType.BROWSER, region, id), browser);
        return browser.deepCopy();
    }

    public ObjectNode getBrowser(String browserId, String region) {
        if ("aws.browser.v1".equals(browserId)) {
            ObjectNode browser = JsonNodeFactory.instance.objectNode();
            browser.put("browserId", browserId);
            browser.put("browserArn", regionResolver.buildArn("bedrock-agentcore", region, BedrockAgentCoreResourceType.BROWSER.resource(browserId)));
            browser.put("name", browserId);
            browser.put("status", "READY");
            browser.put("createdAt", "1970-01-01T00:00:00Z");
            browser.put("lastUpdatedAt", "1970-01-01T00:00:00Z");
            browser.putObject("networkConfiguration").put("networkMode", "PUBLIC");
            return browser;
        }
        if (browserId == null || !browserId.matches("[a-zA-Z][a-zA-Z0-9_]{0,47}-[a-zA-Z0-9]{10}")) {
            throw new AwsException("ValidationException", "browserId does not satisfy the required pattern", 400);
        }
        return storage.get(key(BedrockAgentCoreResourceType.BROWSER, region, browserId))
                .map(ObjectNode::deepCopy)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Browser not found: " + browserId, 404));
    }

    public ObjectNode createBrowserProfile(ObjectNode request, String region) {
        String name = requiredText(request, "name");
        if (!TOOL_NAME.matcher(name).matches()) {
            throw new AwsException("ValidationException",
                    "name must match [a-zA-Z][a-zA-Z0-9_]{0,47}", 400);
        }
        validateDescription(request.get("description"));
        BedrockAgentCoreTagValidation.validateTags(request.get("tags"));
        String clientToken = optionalText(request, "clientToken");
        if (clientToken != null) {
            if (clientToken.length() < 33 || clientToken.length() > 256
                    || !clientToken.matches("[a-zA-Z0-9](-*[a-zA-Z0-9]){0,256}")) {
                throw new AwsException("ValidationException", "clientToken does not satisfy length or pattern constraints", 400);
            }
            ObjectNode existing = findByClientToken(BedrockAgentCoreResourceType.BROWSER_PROFILE, region, clientToken);
            if (existing != null) {
                return existing.deepCopy();
            }
        }
        if (findByName(BedrockAgentCoreResourceType.BROWSER_PROFILE, region, name) != null) {
            throw new AwsException("ConflictException", "Browser profile already exists: " + name, 409);
        }
        String id = name + "-" + BedrockAgentCoreControllerSupport.randomAlphanumeric(10);
        Instant now = Instant.now();
        ObjectNode profile = request.deepCopy();
        profile.put("profileId", id);
        profile.put("profileArn", regionResolver.buildArn("bedrock-agentcore", region, BedrockAgentCoreResourceType.BROWSER_PROFILE.resource(id)));
        profile.put("status", "READY");
        profile.put("createdAt", now.toString());
        profile.put("lastUpdatedAt", now.toString());
        storage.put(key(BedrockAgentCoreResourceType.BROWSER_PROFILE, region, id), profile);
        return profile.deepCopy();
    }

    public ObjectNode createCodeInterpreter(ObjectNode request, String region) {
        String name = requiredText(request, "name");
        if (!TOOL_NAME.matcher(name).matches()) {
            throw new AwsException("ValidationException",
                    "name must match [a-zA-Z][a-zA-Z0-9_]{0,47}", 400);
        }
        JsonNode networkConfiguration = request.get("networkConfiguration");
        if (networkConfiguration == null || !networkConfiguration.isObject()) {
            throw new AwsException("ValidationException", "networkConfiguration is required", 400);
        }
        validateNetworkConfiguration(networkConfiguration, true);
        validateCommonCreateFields(request, false);
        String clientToken = optionalText(request, "clientToken");
        if (clientToken != null) {
            if (clientToken.length() < 33 || clientToken.length() > 256
                    || !clientToken.matches("[a-zA-Z0-9](-*[a-zA-Z0-9]){0,256}")) {
                throw new AwsException("ValidationException", "clientToken does not satisfy length or pattern constraints", 400);
            }
            ObjectNode existing = findByClientToken(BedrockAgentCoreResourceType.CODE_INTERPRETER, region, clientToken);
            if (existing != null) {
                return existing.deepCopy();
            }
        }
        if (findByName(BedrockAgentCoreResourceType.CODE_INTERPRETER, region, name) != null) {
            throw new AwsException("ConflictException", "Code interpreter already exists: " + name, 409);
        }
        String id = name + "-" + BedrockAgentCoreControllerSupport.randomAlphanumeric(10);
        Instant now = Instant.now();
        ObjectNode interpreter = request.deepCopy();
        interpreter.put("codeInterpreterId", id);
        interpreter.put("codeInterpreterArn", regionResolver.buildArn(
                "bedrock-agentcore", region, BedrockAgentCoreResourceType.CODE_INTERPRETER_CUSTOM.prefix() + id));
        interpreter.put("status", "READY");
        interpreter.put("createdAt", now.toString());
        interpreter.put("lastUpdatedAt", now.toString());
        storage.put(key(BedrockAgentCoreResourceType.CODE_INTERPRETER, region, id), interpreter);
        return interpreter.deepCopy();
    }

    public ObjectNode getCodeInterpreter(String codeInterpreterId, String region) {
        if ("aws.codeinterpreter.v1".equals(codeInterpreterId)) {
            ObjectNode interpreter = JsonNodeFactory.instance.objectNode();
            interpreter.put("codeInterpreterId", codeInterpreterId);
            interpreter.put("codeInterpreterArn", AwsArnUtils.Arn.of("bedrock-agentcore", region, "aws",
                    BedrockAgentCoreResourceType.CODE_INTERPRETER.resource("aws.codeinterpreter.v1")).toString());
            interpreter.put("name", codeInterpreterId);
            interpreter.put("status", "READY");
            interpreter.put("createdAt", "1970-01-01T00:00:00Z");
            interpreter.put("lastUpdatedAt", "1970-01-01T00:00:00Z");
            interpreter.putObject("networkConfiguration").put("networkMode", "SANDBOX");
            return interpreter;
        }
        if (codeInterpreterId == null
                || !codeInterpreterId.matches("[a-zA-Z][a-zA-Z0-9_]{0,47}-[a-zA-Z0-9]{10}")) {
            throw new AwsException("ValidationException",
                    "codeInterpreterId does not satisfy the required pattern", 400);
        }
        return storage.get(key(BedrockAgentCoreResourceType.CODE_INTERPRETER, region, codeInterpreterId))
                .map(ObjectNode::deepCopy)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Code interpreter not found: " + codeInterpreterId, 404));
    }

    public PaginatedResult<ObjectNode> listCodeInterpreters(Integer maxResults, String nextToken,
                                                             String type, String region) {
        if (type != null && !type.isBlank() && !"SYSTEM".equals(type) && !"CUSTOM".equals(type)) {
            throw new AwsException("ValidationException", "type must be SYSTEM or CUSTOM", 400);
        }
        List<ObjectNode> interpreters = new ArrayList<>();
        if (type == null || type.isBlank() || "SYSTEM".equals(type)) {
            interpreters.add(getCodeInterpreter("aws.codeinterpreter.v1", region));
        }
        if (type == null || type.isBlank() || "CUSTOM".equals(type)) {
            storage.scan(k -> k.startsWith(prefix(BedrockAgentCoreResourceType.CODE_INTERPRETER, region))).stream()
                    .map(ObjectNode::deepCopy)
                    .forEach(interpreters::add);
        }
        return Pagination.paginate(interpreters,
                node -> JsonNodes.asText(node.path("codeInterpreterId")), maxResults, nextToken,
                100, 100, "ValidationException");
    }

    public synchronized ObjectNode deleteCodeInterpreter(String codeInterpreterId, String clientToken, String region) {
        if ("aws.codeinterpreter.v1".equals(codeInterpreterId)) {
            throw new AwsException("ValidationException", "System code interpreter cannot be deleted", 400);
        }
        if (clientToken != null && !clientToken.isBlank()
                && (clientToken.length() < 33 || clientToken.length() > 256
                || !clientToken.matches("[a-zA-Z0-9](-*[a-zA-Z0-9]){0,256}"))) {
            throw new AwsException("ValidationException", "clientToken does not satisfy length or pattern constraints", 400);
        }
        String replayKey = deleteReplayKey(BedrockAgentCoreResourceType.CODE_INTERPRETER, region, codeInterpreterId, clientToken);
        ObjectNode replay = replayKey == null ? null : storage.get(replayKey).map(ObjectNode::deepCopy).orElse(null);
        if (replay != null) {
            return replay.deepCopy();
        }
        ObjectNode interpreter = getCodeInterpreter(codeInterpreterId, region);
        storage.delete(key(BedrockAgentCoreResourceType.CODE_INTERPRETER, region, codeInterpreterId));
        interpreter.put("status", "DELETING");
        interpreter.put("lastUpdatedAt", Instant.now().toString());
        if (replayKey != null) {
            storage.put(replayKey, interpreter.deepCopy());
        }
        return interpreter;
    }

    public ObjectNode getBrowserProfile(String profileId, String region) {
        if (profileId == null || !profileId.matches("[a-zA-Z][a-zA-Z0-9_]{0,47}-[a-zA-Z0-9]{10}")) {
            throw new AwsException("ValidationException", "profileId does not satisfy the required pattern", 400);
        }
        return storage.get(key(BedrockAgentCoreResourceType.BROWSER_PROFILE, region, profileId))
                .map(ObjectNode::deepCopy)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Browser profile not found: " + profileId, 404));
    }

    public PaginatedResult<ObjectNode> listBrowserProfiles(Integer maxResults, String nextToken,
                                                            String name, String region) {
        if (name != null && !name.isBlank() && !TOOL_NAME.matcher(name).matches()) {
            throw new AwsException("ValidationException",
                    "name must match [a-zA-Z][a-zA-Z0-9_]{0,47}", 400);
        }
        List<ObjectNode> profiles = storage.scan(k -> k.startsWith(prefix(BedrockAgentCoreResourceType.BROWSER_PROFILE, region))).stream()
                .map(ObjectNode::deepCopy)
                .filter(node -> name == null || name.isBlank() || name.equals(optionalText(node, "name")))
                .toList();
        return Pagination.paginate(profiles,
                node -> JsonNodes.asText(node.path("profileId")), maxResults, nextToken,
                100, 100, "ValidationException");
    }

    public synchronized ObjectNode deleteBrowserProfile(String profileId, String clientToken, String region) {
        if (clientToken != null && !clientToken.isBlank()
                && (clientToken.length() < 33 || clientToken.length() > 256
                || !clientToken.matches("[a-zA-Z0-9](-*[a-zA-Z0-9]){0,256}"))) {
            throw new AwsException("ValidationException", "clientToken does not satisfy length or pattern constraints", 400);
        }
        String replayKey = deleteReplayKey(BedrockAgentCoreResourceType.BROWSER_PROFILE, region, profileId, clientToken);
        ObjectNode replay = replayKey == null ? null : storage.get(replayKey).map(ObjectNode::deepCopy).orElse(null);
        if (replay != null) {
            return replay.deepCopy();
        }
        ObjectNode profile = getBrowserProfile(profileId, region);
        storage.delete(key(BedrockAgentCoreResourceType.BROWSER_PROFILE, region, profileId));
        profile.put("status", "DELETING");
        profile.put("lastUpdatedAt", Instant.now().toString());
        if (replayKey != null) {
            storage.put(replayKey, profile.deepCopy());
        }
        return profile;
    }

    public synchronized ObjectNode deleteBrowser(String browserId, String clientToken, String region) {
        if ("aws.browser.v1".equals(browserId)) {
            throw new AwsException("ValidationException", "System browser cannot be deleted", 400);
        }
        if (clientToken != null && !clientToken.isBlank()
                && (clientToken.length() < 33 || clientToken.length() > 256
                || !clientToken.matches("[a-zA-Z0-9](-*[a-zA-Z0-9]){0,256}"))) {
            throw new AwsException("ValidationException", "clientToken does not satisfy length or pattern constraints", 400);
        }
        String replayKey = deleteReplayKey(BedrockAgentCoreResourceType.BROWSER, region, browserId, clientToken);
        ObjectNode replay = replayKey == null ? null : storage.get(replayKey).map(ObjectNode::deepCopy).orElse(null);
        if (replay != null) {
            return replay.deepCopy();
        }
        ObjectNode browser = getBrowser(browserId, region);
        storage.delete(key(BedrockAgentCoreResourceType.BROWSER, region, browserId));
        browser.put("status", "DELETING");
        browser.put("lastUpdatedAt", Instant.now().toString());
        if (replayKey != null) {
            storage.put(replayKey, browser.deepCopy());
        }
        return browser;
    }

    public PaginatedResult<ObjectNode> listBrowsers(Integer maxResults, String nextToken, String type, String region) {
        if (type != null && !type.isBlank() && !"SYSTEM".equals(type) && !"CUSTOM".equals(type)) {
            throw new AwsException("ValidationException", "type must be SYSTEM or CUSTOM", 400);
        }
        List<ObjectNode> browsers = new ArrayList<>();
        if (type == null || type.isBlank() || "SYSTEM".equals(type)) {
            browsers.add(getBrowser("aws.browser.v1", region));
        }
        if (type == null || type.isBlank() || "CUSTOM".equals(type)) {
            storage.scan(k -> k.startsWith(prefix(BedrockAgentCoreResourceType.BROWSER, region))).stream()
                    .map(ObjectNode::deepCopy)
                    .forEach(browsers::add);
        }
        return Pagination.paginate(browsers,
                node -> JsonNodes.asText(node.path("browserId")), maxResults, nextToken,
                100, 100, "ValidationException");
    }

    /** Whether {@code arn} names a kind of tool that takes tags; AWS's own browser and code interpreter take none. */
    static boolean isTaggable(String arn) {
        return STORED_AS.keySet().stream().anyMatch(type -> BedrockAgentCoreArns.named(arn, type).isPresent());
    }

    public Map<String, String> getTagsByArn(String region, String arn) {
        return tagsOf(byKey(keyByArn(region, arn), arn));
    }

    public synchronized void tagByArn(String region, String arn, Map<String, String> tags) {
        String key = keyByArn(region, arn);
        ObjectNode tool = byKey(key, arn);
        storeTags(key, tool, TagCommits.with(tagsOf(tool), tags));
    }

    public synchronized void untagByArn(String region, String arn, List<String> tagKeys) {
        String key = keyByArn(region, arn);
        ObjectNode tool = byKey(key, arn);
        storeTags(key, tool, TagCommits.without(tagsOf(tool), tagKeys));
    }

    private static String keyByArn(String region, String arn) {
        return STORED_AS.entrySet().stream()
                .flatMap(stored -> BedrockAgentCoreArns.named(arn, stored.getKey()).stream()
                        .map(tool -> key(stored.getValue(), region, tool.id())))
                .findFirst()
                .orElseThrow(() -> new AwsException("ValidationException", "Unsupported resource ARN: " + arn, 400));
    }

    private ObjectNode byKey(String key, String arn) {
        return storage.get(key)
                .map(ObjectNode::deepCopy)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "AgentCore resource not found: " + arn, 404));
    }

    private static Map<String, String> tagsOf(ObjectNode tool) {
        Map<String, String> tags = new LinkedHashMap<>();
        tool.path("tags").properties().forEach(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue())));
        return tags;
    }

    private void storeTags(String key, ObjectNode tool, Map<String, String> tags) {
        tags.forEach(tool.putObject("tags")::put);
        storage.put(key, tool);
    }

    private ObjectNode findByClientToken(BedrockAgentCoreResourceType family, String region, String clientToken) {
        return storage.scan(k -> k.startsWith(prefix(family, region))).stream()
                .filter(node -> clientToken.equals(optionalText(node, "clientToken")))
                .findFirst()
                .map(ObjectNode::deepCopy)
                .orElse(null);
    }

    private ObjectNode findByName(BedrockAgentCoreResourceType family, String region, String name) {
        return storage.scan(k -> k.startsWith(prefix(family, region))).stream()
                .filter(node -> name.equals(optionalText(node, "name")))
                .findFirst()
                .map(ObjectNode::deepCopy)
                .orElse(null);
    }

    private static void validateCommonCreateFields(ObjectNode request, boolean browser) {
        validateDescription(request.get("description"));
        BedrockAgentCoreTagValidation.validateTags(request.get("tags"));
        JsonNode executionRoleArn = request.get("executionRoleArn");
        if (executionRoleArn != null && !executionRoleArn.isNull()) {
            if (!executionRoleArn.isString()) {
                throw new AwsException("ValidationException", "executionRoleArn must be a string", 400);
            }
            String arn = JsonNodes.asText(executionRoleArn);
            if (arn.length() < 1 || arn.length() > 2048
                    || !arn.matches("arn:" + AwsArnUtils.PARTITION_REGEX + ":iam::([0-9]{12})?:"
                        + IamResourceType.ROLE.prefix() + ".+")) {
                throw new AwsException("ValidationException", "executionRoleArn is invalid", 400);
            }
        }
        validateArray(request.get("certificates"), "certificates", 1, 200);
        validateArray(request.get("filesystemConfigurations"), "filesystemConfigurations", 0, 10);
        if (browser) {
            validateArray(request.get("enterprisePolicies"), "enterprisePolicies", 0, 100);
        }
    }

    private static void validateDescription(JsonNode description) {
        if (description == null || description.isNull()) {
            return;
        }
        if (!description.isString() || JsonNodes.asText(description).length() < 1
                || JsonNodes.asText(description).length() > 4096) {
            throw new AwsException("ValidationException", "description must be between 1 and 4096 characters", 400);
        }
    }

    private static void validateArray(JsonNode value, String field, int min, int max) {
        if (value == null || value.isNull()) {
            return;
        }
        if (!value.isArray() || value.size() < min || value.size() > max) {
            throw new AwsException("ValidationException",
                    field + " must contain between " + min + " and " + max + " items", 400);
        }
    }

    private static void validateNetworkConfiguration(JsonNode networkConfiguration, boolean codeInterpreter) {
        JsonNode modeNode = networkConfiguration.get("networkMode");
        if (modeNode == null || !modeNode.isString() || JsonNodes.asText(modeNode).isBlank()) {
            throw new AwsException("ValidationException", "networkConfiguration.networkMode is required", 400);
        }
        String mode = JsonNodes.asText(modeNode);
        boolean valid = codeInterpreter
                ? "PUBLIC".equals(mode) || "SANDBOX".equals(mode) || "VPC".equals(mode)
                : "PUBLIC".equals(mode) || "VPC".equals(mode);
        if (!valid) {
            throw new AwsException("ValidationException", codeInterpreter
                    ? "networkMode must be PUBLIC, SANDBOX, or VPC"
                    : "networkMode must be PUBLIC or VPC", 400);
        }
        JsonNode vpcConfig = networkConfiguration.get("vpcConfig");
        if ("VPC".equals(mode) && (vpcConfig == null || !vpcConfig.isObject())) {
            throw new AwsException("ValidationException", "vpcConfig is required when networkMode is VPC", 400);
        }
        if (vpcConfig == null || vpcConfig.isNull()) {
            return;
        }
        if (!vpcConfig.isObject()) {
            throw new AwsException("ValidationException", "vpcConfig must be an object", 400);
        }
        validateVpcIds(vpcConfig.get("securityGroups"), "securityGroups", "sg-[0-9a-zA-Z]{8,17}");
        validateVpcIds(vpcConfig.get("subnets"), "subnets", "subnet-[0-9a-zA-Z]{8,17}");
    }

    private static void validateVpcIds(JsonNode value, String field, String pattern) {
        if (value == null || !value.isArray() || value.isEmpty() || value.size() > 16) {
            throw new AwsException("ValidationException", field + " must contain between 1 and 16 items", 400);
        }
        for (JsonNode item : value) {
            if (!item.isString() || !JsonNodes.asText(item).matches(pattern)) {
                throw new AwsException("ValidationException", field + " contains an invalid identifier", 400);
            }
        }
    }

    private String deleteReplayKey(BedrockAgentCoreResourceType family, String region, String id, String clientToken) {
        if (clientToken == null || clientToken.isBlank()) {
            return null;
        }
        return "delete-replay:" + family.stem() + ":" + regionResolver.getAccountId() + ":"
                + region + ":" + id + ":" + clientToken;
    }

    private static String requiredText(ObjectNode request, String field) {
        String value = optionalText(request, field);
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationException", field + " is required", 400);
        }
        return value;
    }

    private static String optionalText(JsonNode request, String field) {
        JsonNode value = request.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }


    private static String key(BedrockAgentCoreResourceType family, String region, String id) {
        return prefix(family, region) + id;
    }

    private static String prefix(BedrockAgentCoreResourceType family, String region) {
        return family.stem() + ":" + region + ":";
    }
}
