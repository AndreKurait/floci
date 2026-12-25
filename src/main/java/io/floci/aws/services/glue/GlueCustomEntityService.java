package io.floci.aws.services.glue;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.glue.model.CustomEntityType;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/** Native custom-pattern configuration, scoped like Glue's other regional definition stores. */
@ApplicationScoped
public class GlueCustomEntityService {
    private static final String INVALID = "InvalidInputException";
    private final AccountAwareStorageBackend<CustomEntityType> store;
    private final RegionResolver regions;
    private final ObjectMapper mapper;
    private final ResourceGroupsTaggingService tagging;
    private final SignedMarkers markers = new SignedMarkers();

    public GlueCustomEntityService(StorageFactory storageFactory, RegionResolver regions, ObjectMapper mapper) {
        this(storageFactory, regions, mapper, null);
    }

    @Inject
    public GlueCustomEntityService(StorageFactory storageFactory, RegionResolver regions, ObjectMapper mapper,
                                   ResourceGroupsTaggingService tagging) {
        this(storageFactory.create("glue", "custom_entity_types.json", new TypeReference<>() {}), regions, mapper, tagging);
    }

    GlueCustomEntityService(AccountAwareStorageBackend<CustomEntityType> store,
                            RegionResolver regions, ObjectMapper mapper) {
        this(store, regions, mapper, null);
    }

    GlueCustomEntityService(AccountAwareStorageBackend<CustomEntityType> store,
                            RegionResolver regions, ObjectMapper mapper, ResourceGroupsTaggingService tagging) {
        this.store = store;
        this.regions = regions;
        this.mapper = mapper;
        this.tagging = tagging;
    }

    public synchronized Map<String, Object> create(JsonNode request, String region) {
        requireObject(request);
        String name = patternString(request.get("Name"), "Name");
        String expression = patternString(request.get("RegexString"), "RegexString");
        List<String> words = optional(request, "ContextWords")
                ? patternStrings(request.get("ContextWords"), "ContextWords", 20) : null;
        Map<String, String> tags = tags(request.get("Tags"));
        String account = regions.getAccountId();
        String key = key(region, name);
        if (store.getForAccount(account, key).isPresent()) {
            throw new AwsException("AlreadyExistsException",
                    "A Custom Entity Type with the same name exist in this account", 400);
        }
        CustomEntityType pattern = new CustomEntityType(name, expression, words, tagging == null ? tags : Map.of());
        if (tagging == null) {
            store.putAllAtomicallyForAccount(account, Map.of(key, pattern));
        } else {
            String arn = arn(region, name);
            Map<String, String> previousTags = tagging.storedTags(account, region, arn);
            tagging.replaceResourceTags(arn, tags, region);
            try {
                store.putAllAtomicallyForAccount(account, Map.of(key, pattern));
            } catch (RuntimeException failure) {
                rollback(failure, () -> tagging.replaceResourceTags(arn, previousTags, region));
                throw failure;
            }
        }
        return Map.of("Name", name);
    }

    public synchronized Map<String, Object> get(JsonNode request, String region) {
        requireObject(request);
        String name = patternString(request.get("Name"), "Name");
        return get(regions.getAccountId(), region, name).response();
    }

    public synchronized Map<String, Object> delete(JsonNode request, String region) {
        requireObject(request);
        String name = patternString(request.get("Name"), "Name");
        String account = regions.getAccountId();
        CustomEntityType definition = get(account, region, name);
        store.deleteAllAtomicallyForAccounts(Map.of(account, Set.of(key(region, name))));
        if (tagging != null) {
            try {
                tagging.replaceResourceTags(arn(region, name), Map.of(), region);
            } catch (RuntimeException failure) {
                rollback(failure, () -> store.putAllAtomicallyForAccount(account, Map.of(key(region, name), definition)));
                throw failure;
            }
        }
        return Map.of("Name", name);
    }

    public synchronized Map<String, Object> batchGet(JsonNode request, String region) {
        requireObject(request);
        List<String> names = patternStrings(request.get("Names"), "Names", 50);
        String account = regions.getAccountId();
        List<Map<String, Object>> found = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String name : names) {
            store.getForAccount(account, key(region, name))
                    .ifPresentOrElse(pattern -> found.add(pattern.response()), () -> missing.add(name));
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("CustomEntityTypes", found);
        if (!missing.isEmpty()) {
            response.put("CustomEntityTypesNotFound", missing);
        }
        return response;
    }

    public synchronized Map<String, Object> list(JsonNode request, String region) {
        requireObject(request);
        int limit = 1000;
        if (optional(request, "MaxResults")) {
            JsonNode maximum = request.get("MaxResults");
            if (!maximum.isIntegralNumber() || !maximum.canConvertToInt()
                    || maximum.intValue() < 1 || maximum.intValue() > 1000) {
                throw GlueErrors.invalidInput("MaxResults must be an integer between 1 and 1000.");
            }
            limit = maximum.intValue();
        }
        String token = null;
        if (optional(request, "NextToken")) {
            JsonNode value = request.get("NextToken");
            if (!value.isTextual()) {
                throw GlueErrors.invalidInput("NextToken must be a string.");
            }
            token = value.textValue();
        }
        Map<String, String> filter = tags(request.get("Tags"));
        String account = regions.getAccountId();
        List<CustomEntityType> all = store.scanForAccount(account, key -> key.startsWith(region + "/"))
                .stream()
                .filter(pattern -> filter.isEmpty() || tagsFor(pattern, region).entrySet().containsAll(filter.entrySet()))
                .toList();
        String scope;
        try {
            scope = mapper.writeValueAsString(List.of(account, region, new TreeMap<>(filter)));
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot encode a custom-pattern listing scope.", e);
        }
        PaginatedResult<CustomEntityType> page = Pagination.slice(
                all, CustomEntityType::name, limit, token, markers, scope,
                ignored -> GlueErrors.invalidInput("Invalid NextToken."));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("CustomEntityTypes", page.items().stream().map(CustomEntityType::response).toList());
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return response;
    }

    private static void rollback(RuntimeException failure, Runnable restorePreviousState) {
        try {
            restorePreviousState.run();
        } catch (RuntimeException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
        }
    }

    static boolean ownsArn(String arn) {
        return AwsArnUtils.isArnFor(arn, "glue")
                && AwsArnUtils.parse(arn).resource().startsWith(GlueResourceType.CUSTOM_ENTITY_TYPE.prefix());
    }

    synchronized void tagResource(String arn, Map<String, String> tags, String region) {
        CustomEntityType definition = requireTaggable(arn, region);
        Map<String, String> current = tagsFor(definition, region);
        if (tagging == null) {
            Map<String, String> updated = new LinkedHashMap<>(current);
            updated.putAll(tags);
            store.putAllAtomicallyForAccount(regions.getAccountId(), Map.of(key(region, definition.name()),
                    new CustomEntityType(definition.name(), definition.regexString(), definition.contextWords(), updated)));
        } else {
            tagging.tagResources(List.of(arn), tags, region);
        }
    }

    synchronized void untagResource(String arn, List<String> keys, String region) {
        CustomEntityType definition = requireTaggable(arn, region);
        Map<String, String> current = tagsFor(definition, region);
        if (tagging == null) {
            Map<String, String> updated = new LinkedHashMap<>(current);
            keys.forEach(updated::remove);
            store.putAllAtomicallyForAccount(regions.getAccountId(), Map.of(key(region, definition.name()),
                    new CustomEntityType(definition.name(), definition.regexString(), definition.contextWords(), updated)));
        } else {
            tagging.untagResources(List.of(arn), keys, region);
        }
    }

    synchronized Map<String, String> getTags(String arn, String region) {
        return tagsFor(requireTaggable(arn, region), region);
    }

    private CustomEntityType requireTaggable(String arn, String region) {
        if (!ownsArn(arn)) {
            throw new AwsException("EntityNotFoundException", "No custom entity type with ARN " + arn + ".", 400);
        }
        String name = AwsArnUtils.parse(arn).resource().substring(GlueResourceType.CUSTOM_ENTITY_TYPE.prefix().length());
        if (!arn.equals(arn(region, name))) {
            throw new AwsException("EntityNotFoundException", "No custom entity type with ARN " + arn + ".", 400);
        }
        return get(regions.getAccountId(), region, name);
    }

    private String arn(String region, String name) {
        return regions.buildArn("glue", region, GlueResourceType.CUSTOM_ENTITY_TYPE.resource(name));
    }

    /** Moves legacy inline tags once; subsequent writes and restart behavior use the shared tag store. */
    private Map<String, String> tagsFor(CustomEntityType definition, String region) {
        if (tagging == null) {
            return definition.tags();
        }
        String arn = arn(region, definition.name());
        if (definition.tags().isEmpty()) {
            return tagging.getTagsForResource(region, arn);
        }
        String account = regions.getAccountId();
        Map<String, String> previous = tagging.storedTags(account, region, arn);
        Map<String, String> migrated = new LinkedHashMap<>(definition.tags());
        migrated.putAll(previous);
        tagging.replaceResourceTags(arn, migrated, region);
        try {
            store.putAllAtomicallyForAccount(account, Map.of(key(region, definition.name()),
                    new CustomEntityType(definition.name(), definition.regexString(), definition.contextWords())));
        } catch (RuntimeException failure) {
            rollback(failure, () -> tagging.replaceResourceTags(arn, previous, region));
            throw failure;
        }
        return migrated;
    }

    private CustomEntityType get(String account, String region, String name) {
        return store.getForAccount(account, key(region, name)).orElseThrow(() ->
                new AwsException("EntityNotFoundException",
                        "An existing Custom Entity Type: " + name + " cannot be found for Account Id " + account, 400));
    }

    private static String key(String region, String name) {
        return region + "/" + name;
    }

    private static void requireObject(JsonNode request) {
        if (request == null || !request.isObject()) {
            throw GlueErrors.invalidInput("The request must be an object.");
        }
    }

    private static boolean optional(JsonNode request, String member) {
        return request.hasNonNull(member);
    }

    private static String patternString(JsonNode value, String member) {
        String text = string(value, member, 1, 255);
        if (!text.codePoints().allMatch(point -> point == '\t'
                || point >= 0x20 && point <= 0xD7FF
                || point >= 0xE000 && point <= 0xFFFD
                || point >= 0x10000 && point <= 0x10FFFF)) {
            throw GlueErrors.invalidInput(member + " contains a character outside its supported pattern.");
        }
        return text;
    }

    private static String string(JsonNode value, String member, int minimum, int maximum) {
        if (value == null || !value.isString()) {
            throw GlueErrors.invalidInput(member + " must be a string.");
        }
        String text = value.stringValue(null);
        int length = text.codePointCount(0, text.length());
        if (length < minimum || length > maximum) {
            throw GlueErrors.invalidInput(member + " must contain between " + minimum + " and " + maximum + " characters.");
        }
        return text;
    }

    private static List<String> patternStrings(JsonNode value, String member, int maximum) {
        if (value == null || !value.isArray() || value.isEmpty() || value.size() > maximum) {
            throw GlueErrors.invalidInput(member + " must contain between 1 and " + maximum + " strings.");
        }
        List<String> result = new ArrayList<>();
        for (JsonNode element : value) {
            result.add(patternString(element, member + "[]"));
        }
        return List.copyOf(result);
    }

    private static Map<String, String> tags(JsonNode value) {
        if (value == null || value.isNull()) {
            return Map.of();
        }
        if (!value.isObject() || SystemTags.counted(value) > 50) {
            throw GlueErrors.invalidInput("Tags must be an object containing at most 50 entries.");
        }
        Map<String, String> tags = new LinkedHashMap<>();
        value.properties().forEach(entry -> {
            String key = entry.getKey();
            int length = key.codePointCount(0, key.length());
            if (length < 1 || length > 128) {
                throw GlueErrors.invalidInput("A tag key must contain between 1 and 128 characters.");
            }
            tags.put(key, string(entry.getValue(), "Tags[" + key + "]", 0, 256));
        });
        return Map.copyOf(tags);
    }
}
