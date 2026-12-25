package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJsonTimestamp;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.services.sagemaker.model.SageMakerNamedEntities.NamedResource;
import io.floci.core.storage.StorageBackend;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.deleteInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.getInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.putInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.scanInAccount;

/**
 * The resources of one SageMaker type, kept by the name each has in its account and Region, with their tags and the
 * list a List call gives of them. A method naming no account is about the caller's.
 */
final class SageMakerNamedResources<T extends NamedResource> {

    private static final int DEFAULT_PAGE = 10;
    private static final int MAX_TAGS = 50;

    private final StorageBackend<String, T> store;
    private final SageMakerResourceType type;
    private final Class<T> form;
    private final RegionResolver regions;
    private final ObjectMapper mapper;
    private final Clock clock;

    SageMakerNamedResources(StorageBackend<String, T> store, SageMakerResourceType type, Class<T> form,
                            RegionResolver regions, ObjectMapper mapper, Clock clock) {
        this.store = store;
        this.type = type;
        this.form = form;
        this.regions = regions;
        this.mapper = mapper;
        this.clock = clock;
    }

    String arn(String region, String name) {
        return AwsArnUtils.Arn.of("sagemaker", region, regions.getAccountId(), type.resource(name)).toString();
    }

    /** Whether the ARN is one of this type's: its resource part starts as the type's ARNs do. */
    boolean holds(AwsArnUtils.Arn arn) {
        return arn.resource().startsWith(type.prefix()) && arn.resource().length() > type.prefix().length();
    }

    Optional<T> find(String region, String name) {
        return getInAccount(store, regions.getAccountId(), key(region, name));
    }

    Optional<T> find(AwsArnUtils.Arn arn) {
        return AwsRegions.partitionFor(arn.region()).equals(arn.partition())
                ? getInAccount(store, arn.accountId(), key(arn)) : Optional.empty();
    }

    /** {@code resource}, new and not kept yet, with the name {@code member} and the tags the request gives it. */
    T named(T resource, JsonNode request, String member, String region) {
        resource.name = SageMakerService.required(request, member);
        resource.arn = arn(region, resource.name);
        resource.creationTime = clock.millis();
        resource.lastModifiedTime = resource.creationTime;
        resource.tags = SageMakerService.tagsFromList(request.path("Tags"));
        return resource;
    }

    void put(T resource) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource.arn);
        putInAccount(store, arn.accountId(), key(arn), resource);
    }

    /** Keeps {@code resource} as it was changed now. */
    void changed(T resource) {
        resource.lastModifiedTime = clock.millis();
        put(resource);
    }

    void delete(T resource) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource.arn);
        deleteInAccount(store, arn.accountId(), key(arn));
    }

    /**
     * What a List call answers: {@code itemsField} holding what {@code render} gives of each resource the request's
     * filters keep, those every List call of these types has ({@code NameContains} and those of its times) and
     * {@code filter}, in the order of {@code SortBy}'s values and then of the names.
     */
    ObjectNode list(JsonNode request, String region, String itemsField, String defaultSortBy,
                    Map<String, Function<T, String>> sortedBy, Predicate<T> filter, Function<T, ObjectNode> render) {
        SageMakerService.SortOptions sort = SageMakerService.sortOptions(request, defaultSortBy, "Ascending",
                sortedBy.keySet().toArray(String[]::new));
        Function<T, String> cursor = resource -> sortedBy.get(sort.sortBy()).apply(resource) + ":" + resource.name;
        Comparator<String> order = "Descending".equals(sort.sortOrder())
                ? Comparator.reverseOrder() : Comparator.naturalOrder();
        String nameContains = SageMakerService.text(request, "NameContains");
        List<T> found = scanInAccount(store, regions.getAccountId(), key -> key.startsWith(region + "::")).stream()
                .filter(resource -> nameContains == null || resource.name.contains(nameContains))
                .filter(within(request, "CreationTime", resource -> resource.creationTime))
                .filter(within(request, "LastModifiedTime", resource -> resource.lastModifiedTime))
                .filter(filter).sorted(Comparator.comparing(cursor, order)).toList();
        PaginatedResult<T> page = Pagination.paginate(found, cursor, JsonNodes.asInt(request.path("MaxResults"),
                        DEFAULT_PAGE), SageMakerService.text(request, "NextToken"),
                String.join(":", itemsField, regions.getAccountId(), region, scope(request)),
                ignored -> SageMakerService.validation("Invalid NextToken."), order);
        ObjectNode out = mapper.createObjectNode();
        ArrayNode items = out.putArray(itemsField);
        page.items().forEach(resource -> items.add(render.apply(resource)));
        if (page.nextToken() != null) {
            out.put("NextToken", page.nextToken());
        }
        return out;
    }

    /** What sorts resources by a time, as a list's order compares strings. */
    static String sortable(long millis) {
        return String.format(Locale.ROOT, "%019d", millis);
    }

    static void putTimes(ObjectNode out, NamedResource resource) {
        out.put("CreationTime", EpochSeconds.fromMillis(resource.creationTime));
        out.put("LastModifiedTime", EpochSeconds.fromMillis(resource.lastModifiedTime));
    }

    ObjectNode addTags(JsonNode request, String region) {
        T resource = taggable(request, region);
        Map<String, String> tags = new LinkedHashMap<>(resource.tags);
        tags.putAll(SageMakerService.tagsFromList(request.path("Tags")));
        if (SystemTags.counted(tags) > MAX_TAGS) {
            throw SageMakerService.validation("Resource cannot have more than " + MAX_TAGS + " tags");
        }
        return tags(retagged(resource, tags));
    }

    ObjectNode deleteTags(JsonNode request, String region) {
        T resource = taggable(request, region);
        Map<String, String> tags = new LinkedHashMap<>(resource.tags);
        request.path("TagKeys").forEach(key -> tags.remove(JsonNodes.asText(key)));
        retagged(resource, tags);
        return mapper.createObjectNode();
    }

    ObjectNode listTags(JsonNode request, String region) {
        return tags(taggable(request, region).tags);
    }

    /** Puts {@code former}, a resource as it was kept, in place of what the ARN names, with the tags it has now. */
    void restore(AwsArnUtils.Arn arn, JsonNode former) {
        T resource = mapper.convertValue(former, form);
        resource.tags = find(arn).orElseThrow(() -> notFound(arn)).tags;
        put(resource);
    }

    /** The resource a tag request names by an ARN of the caller's account and the request's Region. */
    private T taggable(JsonNode request, String region) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(SageMakerService.required(request, "ResourceArn"));
        return find(arn).filter(resource -> regions.getAccountId().equals(arn.accountId())
                && region.equals(arn.region())).orElseThrow(() -> notFound(arn));
    }

    private Map<String, String> retagged(T resource, Map<String, String> tags) {
        resource.tags = tags;
        put(resource);
        return tags;
    }

    private ObjectNode tags(Map<String, String> tags) {
        ObjectNode out = mapper.createObjectNode();
        out.set("Tags", SageMakerService.tagsArray(mapper, tags));
        return out;
    }

    private static AwsException notFound(AwsArnUtils.Arn arn) {
        return new AwsException("ResourceNotFound", "SageMaker resource " + arn + " not found", 400);
    }

    private Predicate<T> within(JsonNode request, String time, ToLongFunction<T> of) {
        Instant after = AwsJsonTimestamp.epochSeconds(request, time + "After", "SerializationException");
        Instant before = AwsJsonTimestamp.epochSeconds(request, time + "Before", "SerializationException");
        return resource -> (after == null || of.applyAsLong(resource) > after.toEpochMilli())
                && (before == null || of.applyAsLong(resource) < before.toEpochMilli());
    }

    /** The filters and order of a List request, which its next page's request has to repeat. */
    private static String scope(JsonNode request) {
        Map<String, String> asked = new TreeMap<>();
        request.properties().forEach(member -> asked.put(member.getKey(), member.getValue().toString()));
        asked.keySet().removeAll(List.of("NextToken", "MaxResults"));
        return Base64Url.encode(asked.toString());
    }

    private String key(AwsArnUtils.Arn arn) {
        return key(arn.region(), arn.resource().substring(type.prefix().length()));
    }

    private static String key(String region, String name) {
        return region + "::" + name;
    }
}
