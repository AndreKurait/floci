package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.common.TaggingStoreTags;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.eventbridge.EventBridgeResourceType;
import io.floci.aws.services.resourcegroupstagging.model.ResourceTagMapping;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackedMap;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@ApplicationScoped
public class ResourceGroupsTaggingService implements Resettable, TaggingStoreTags {

    private static final Logger LOG = Logger.getLogger(ResourceGroupsTaggingService.class);
    private static final Pattern TYPE_DELIMITER = Pattern.compile("[/:]");
    private static final String WILDCARD_SUFFIX = ":*";
    private static final String GLOBAL_REGION = "global";
    /** The size the AWS model gives {@code ResourceARNList} for both writes. */
    private static final int MAX_TAGGED_RESOURCES = 20;
    /** The size the AWS model gives the {@code Tags} map and the {@code TagKeys} list for both writes. */
    private static final int MAX_TAG_ENTRIES = 50;
    /** The length the AWS model gives a {@code TagKey}, the shape of {@code GetTagValues}' {@code Key}. */
    private static final int MAX_TAG_KEY_LENGTH = 128;

    private final StorageFactory storageFactory;
    private final Iterable<ResourceProvider> providers;
    private final Iterable<TagHandler> tagHandlers;
    private final RegionResolver regionResolver;

    // region::arn → ResourceTagMapping
    private Map<String, ResourceTagMapping> store = new ConcurrentHashMap<>();
    /** The backend of {@link #store}, read in another account than the caller's. */
    private StorageBackend<String, ResourceTagMapping> storage;

    @Inject
    public ResourceGroupsTaggingService(StorageFactory storageFactory,
                                        Instance<ResourceProvider> providers,
                                        @Any Instance<TagHandler> tagHandlers,
                                        RegionResolver regionResolver) {
        // The upcasts select the Iterable constructor instead of recursing into this one.
        this(storageFactory, (Iterable<ResourceProvider>) providers, (Iterable<TagHandler>) tagHandlers,
                regionResolver);
    }

    public ResourceGroupsTaggingService(StorageFactory storageFactory) {
        this(storageFactory, null);
    }

    /** Without providers or tag handlers: the store alone. */
    public ResourceGroupsTaggingService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory, List.of(), List.of(), regionResolver);
    }

    ResourceGroupsTaggingService(StorageFactory storageFactory,
                                 Iterable<ResourceProvider> providers,
                                 Iterable<TagHandler> tagHandlers,
                                 RegionResolver regionResolver) {
        this.storageFactory = storageFactory;
        this.providers = providers;
        this.tagHandlers = tagHandlers;
        this.regionResolver = regionResolver;
    }

    @PostConstruct
    void initializeStorage() {
        if (storageFactory == null) {
            return; // keeps non-CDI unit tests working
        }
        this.storage = storageFactory.create("tagging",
                "tagging-resource-mappings.json", new TypeReference<Map<String, ResourceTagMapping>>() {});
        this.store = new StorageBackedMap<>(storage);
        try {
            removeArchiveMappings();
        } catch (RuntimeException e) {
            // Reads hide archives, so the entries left in place do no harm; a store that cannot be cleaned still serves.
            LOG.warnv(e, "Could not remove the central tagging entries of EventBridge archives; they stay, hidden");
        }
    }

    /**
     * Whether {@code arn} names an EventBridge archive. AWS does not tag archives, so the store never returns one.
     */
    private static boolean isArchiveArn(String arn) {
        return arn != null && AwsArnUtils.isArnFor(arn, "events")
                && AwsArnUtils.parse(arn).resource().startsWith(EventBridgeResourceType.ARCHIVE.prefix());
    }

    /** Whether a store key, {@code region::arn}, names an archive's ARN. */
    private static boolean isArchiveKey(String key) {
        int separator = key.indexOf("::");
        return separator >= 0 && isArchiveArn(key.substring(separator + 2));
    }

    /**
     * Drops the entries an earlier Floci wrote for archives, which stayed until the archive was deleted: they are this
     * store's own, and the same removal run again finds none. The count is logged.
     */
    private void removeArchiveMappings() {
        int removed;
        if (storage instanceof AccountAwareStorageBackend<ResourceTagMapping> aware) {
            // By the stored key itself: an entry written before account keys has none, and is not found by
            // an account and a relative key. The store's region-and-ARN form is the same after any prefix.
            Set<String> rawKeys = new LinkedHashSet<>();
            aware.scanRaw(rawKey -> {
                if (isArchiveKey(rawKey)) {
                    rawKeys.add(rawKey);
                }
                return false;
            });
            rawKeys.forEach(aware::deleteRaw);
            removed = rawKeys.size();
        } else {
            Set<String> keys = new HashSet<>();
            for (String key : storage.keys()) {
                if (isArchiveKey(key)) {
                    keys.add(key);
                }
            }
            removed = keys.size();
            if (removed > 0) {
                storage.deleteAllAtomically(keys);
            }
        }
        if (removed > 0) {
            LOG.infov("Removed {0} central tagging entries of EventBridge archives, which AWS does not tag", removed);
        }
    }

    private String key(String region, String arn) {
        return region + "::" + arn;
    }

    /**
     * Returns the tags for a single resource, or an empty map if no tags have been applied.
     */
    public Map<String, String> getTagsForResource(String region, String arn) {
        if (isArchiveArn(arn)) {
            return Map.of();
        }
        ResourceTagMapping mapping = store.get(key(region, arn));
        return mapping != null ? Collections.unmodifiableMap(mapping.getTags()) : Map.of();
    }

    /**
     * A copy of the tags applied to the resource {@code arn} names, stored in {@code accountId} and {@code region},
     * read in place, a pre-multi-account mapping of the default account included; empty when none were applied.
     */
    @Override
    public Map<String, String> storedTags(String accountId, String region, String arn) {
        if (isArchiveArn(arn)) {
            return Map.of();
        }
        String storeKey = key(region, arn);
        Optional<ResourceTagMapping> mapping = storage == null ? Optional.ofNullable(store.get(storeKey))
                : AccountAwareStorageBackend.readInAccount(storage, accountId, storeKey);
        return mapping.<Map<String, String>>map(stored -> new LinkedHashMap<>(stored.getTags())).orElse(Map.of());
    }

    // ─── TagResources ──────────────────────────────────────────────────────────

    // Mutators are synchronized: StorageBackedMap has no atomic computeIfAbsent, so
    // the get-mutate-put sequence would otherwise lose updates under concurrent calls.
    public synchronized void tagResources(List<String> resourceArns, Map<String, String> tags, String region) {
        commitMappings(resourceArns, region, (arn, current) -> {
            Map<String, String> next = new LinkedHashMap<>(current == null ? Map.of() : current.getTags());
            next.putAll(tags);
            return mappingOf(arn, next);
        });
    }

    // ─── UntagResources ────────────────────────────────────────────────────────

    public synchronized void untagResources(List<String> resourceArns, List<String> tagKeys, String region) {
        commitMappings(resourceArns, region, (arn, current) -> {
            if (current == null) {
                return null;
            }
            Map<String, String> next = new LinkedHashMap<>(current.getTags());
            tagKeys.forEach(next::remove);
            return mappingOf(arn, next);
        });
    }

    private static ResourceTagMapping mappingOf(String arn, Map<String, String> tags) {
        ResourceTagMapping mapping = new ResourceTagMapping(arn);
        mapping.setTags(tags);
        return mapping;
    }

    /**
     * Stores, for each ARN, the mapping {@code change} gives from the one stored (null when none, and null back to leave
     * the ARN as it is). A stored mapping is never changed: a new one replaces it, so a store that refuses a write leaves
     * the old tags, and the ARNs already written by the call are given their old mappings back before the failure is
     * rethrown. Called under the service monitor.
     */
    private void commitMappings(List<String> resourceArns, String region,
                                BiFunction<String, ResourceTagMapping, ResourceTagMapping> change) {
        Map<String, ResourceTagMapping> written = new LinkedHashMap<>();
        try {
            for (String arn : resourceArns) {
                String storeKey = key(region, arn);
                ResourceTagMapping current = store.get(storeKey);
                ResourceTagMapping next = change.apply(arn, current);
                if (next != null) {
                    store.put(storeKey, next);
                    if (!written.containsKey(storeKey)) {
                        written.put(storeKey, current);
                    }
                }
            }
        } catch (RuntimeException failure) {
            written.forEach((storeKey, previous) -> {
                try {
                    if (previous == null) {
                        store.remove(storeKey);
                    } else {
                        store.put(storeKey, previous);
                    }
                } catch (RuntimeException restoreFailure) {
                    failure.addSuppressed(restoreFailure);
                }
            });
            throw failure;
        }
    }

    public synchronized void deleteResources(List<String> resourceArns, String region) {
        for (String arn : resourceArns) {
            store.remove(key(region, arn));
        }
    }

    /** Moves {@code oldArn}'s tags onto {@code newArn} in one step, so a concurrent tag write is not lost. */
    public synchronized void moveResourceTags(String oldArn, String newArn, String region) {
        Map<String, String> tags = getTagsForResource(region, oldArn);
        if (!tags.isEmpty()) {
            tagResources(List.of(newArn), new LinkedHashMap<>(tags), region);
            deleteResources(List.of(oldArn), region);
        }
    }

    /** Replaces the owner's complete tag mapping, or removes it when empty. A failed commit leaves the old mapping intact. */
    public synchronized void replaceResourceTags(String arn, Map<String, String> tags, String region) {
        String storeKey = key(region, arn);
        if (tags.isEmpty()) {
            if (storage == null) {
                store.remove(storeKey);
            } else if (store.containsKey(storeKey)) {
                storage.deleteAllAtomically(Set.of(storeKey));
            }
            return;
        }
        ResourceTagMapping replacement = new ResourceTagMapping(arn);
        replacement.setTags(new LinkedHashMap<>(tags));
        if (storage == null) {
            store.put(storeKey, replacement);
        } else {
            storage.putAllAtomically(Map.of(storeKey, replacement));
        }
    }

    public void clear() {
        store.clear();
    }

    // ─── Write-through for the tagging API ────────────────────────────────────

    /**
     * Why IAM refuses the caller of a tagging API write the tags of one resource it names, as the handler decides it:
     * the tagging permission of the service that owns the resource ({@link ResourceGroupsTaggingAuthorizer}). Empty when
     * the caller may write them.
     */
    @FunctionalInterface
    public interface ArnAuthorizer {

        /** Refuses nothing, as with IAM enforcement off. */
        ArnAuthorizer NONE = arn -> Optional.empty();

        Optional<AwsException> refusal(String arn);
    }

    /**
     * TagResources from the tagging API. An ARN that a {@link ResourceProvider} currently lists,
     * visible to the request's region and account as on the read path, goes to its owning
     * service's {@link TagHandler} only, so the owner holds the one copy, and so does every ARN of a
     * service that {@linkplain TagHandler#answersForEveryArn() answers for all of them}; any other
     * ARN goes to the tagging store. {@link #tagResources} stays store-only for services that dual-write, so
     * they can never recurse through their own handler. An ARN of another account is refused first, then each other ARN
     * is checked by {@code authorizer} before anything reads or writes it, its owner's own validation included, so a
     * caller IAM refuses learns nothing from it; an ARN refused there is written nowhere.
     *
     * @return the owning service's rejection per ARN, empty when every ARN was tagged; an ARN whose
     *         owner could not be read is reported as {@code InternalServiceException}, one from
     *         another account as {@code AccessDeniedException}, an EventBridge archive, which AWS does not tag, as
     *         {@code UnknownOperationException}, as EventBridge answers, and one {@code authorizer} refuses with its
     *         refusal
     * @throws AwsException {@code ValidationException} when a member is outside the sizes the AWS model
     *                      declares, or {@code InvalidParameterException} when an ARN names another region;
     *                      nothing is tagged then
     */
    public Map<String, AwsException> applyTags(List<String> resourceArns, Map<String, String> tags, String region,
                                               ArnAuthorizer authorizer) {
        rejectUnsupportedTagSizes(resourceArns, tags);
        rejectOtherRegion(resourceArns, region, "TagResources");
        Map<String, AwsException> failures = new LinkedHashMap<>();
        reportArchives(resourceArns, failures);
        rejectOtherAccounts(resourceArns, failures);
        authorize(resourceArns, authorizer, failures);
        Map<String, TagHandler> owners = listedOwners(resourceArns, region, failures);
        for (String arn : resourceArns) {
            if (failures.containsKey(arn)) {
                continue;
            }
            TagHandler owner = owners.get(arn);
            if (owner == null) {
                tagResources(List.of(arn), tags, region);
                continue;
            }
            try {
                owner.tagResource(region, arn, tags);
            } catch (AwsException e) {
                failures.put(arn, e);
            }
        }
        return failures;
    }

    /**
     * UntagResources from the tagging API, routed and checked as {@link #applyTags} routes and checks. The keys
     * also leave the tagging store for every ARN except one reported as unresolved, from another account or refused
     * by {@code authorizer}, still including one its owning service rejected, so a copy stored earlier can always be
     * cleared by a caller allowed to.
     *
     * @return the owning service's rejection per ARN, empty when every ARN was untagged; an ARN whose
     *         owner could not be read is reported as {@code InternalServiceException}, one from
     *         another account as {@code AccessDeniedException}, an EventBridge archive, which AWS does not tag, as
     *         {@code UnknownOperationException}, as EventBridge answers, and one {@code authorizer} refuses with its
     *         refusal
     * @throws AwsException {@code ValidationException} when a member is outside the sizes the AWS model
     *                      declares, or {@code InvalidParameterException} when an ARN names another region;
     *                      nothing is untagged then
     */
    public Map<String, AwsException> removeTags(List<String> resourceArns, List<String> tagKeys, String region,
                                                ArnAuthorizer authorizer) {
        rejectUnsupportedUntagSizes(resourceArns, tagKeys);
        rejectOtherRegion(resourceArns, region, "UntagResources");
        Map<String, AwsException> failures = new LinkedHashMap<>();
        reportArchives(resourceArns, failures);
        rejectOtherAccounts(resourceArns, failures);
        authorize(resourceArns, authorizer, failures);
        Map<String, TagHandler> owners = listedOwners(resourceArns, region, failures);
        List<String> resolved = resourceArns.stream().filter(arn -> !failures.containsKey(arn)).toList();
        for (String arn : resolved) {
            TagHandler owner = owners.get(arn);
            if (owner != null) {
                try {
                    owner.untagResource(region, arn, tagKeys);
                } catch (AwsException e) {
                    failures.put(arn, e);
                }
            }
        }
        untagResources(resolved, tagKeys, region);
        return failures;
    }

    // ponytail: AWS returns the owner's own error code per ARN; Floci uses AccessDeniedException 403 for all.
    private void rejectOtherAccounts(List<String> resourceArns, Map<String, AwsException> failures) {
        String accountId = regionResolver != null ? regionResolver.getAccountId() : null;
        if (accountId == null) {
            return;
        }
        for (String arn : resourceArns) {
            // An archive is answered as EventBridge answers it, whatever its account.
            if (!failures.containsKey(arn) && !AwsArnUtils.accountOrDefault(arn, accountId).equals(accountId)) {
                failures.put(arn, new AwsException("AccessDeniedException",
                        "The resource belongs to another account.", 403));
            }
        }
    }

    private static void authorize(List<String> resourceArns, ArnAuthorizer authorizer,
                                  Map<String, AwsException> failures) {
        for (String arn : resourceArns) {
            if (!failures.containsKey(arn)) {
                authorizer.refusal(arn).ifPresent(refusal -> failures.put(arn, refusal));
            }
        }
    }

    /**
     * AWS does not tag EventBridge archives, and the tagging API reports an ARN it cannot tag in the failed map, as
     * EventBridge's own tag operations answer for one, while the other ARNs of the request are still written.
     */
    private static void reportArchives(List<String> resourceArns, Map<String, AwsException> failures) {
        for (String arn : resourceArns) {
            if (isArchiveArn(arn)) {
                failures.put(arn, new AwsException("UnknownOperationException",
                        "Operation is disabled in this region.", 400));
            }
        }
    }

    /**
     * Both writes declare their members as required collections the AWS model bounds in size: 1 to 20 ARNs,
     * and 1 to 50 tags or tag keys. AWS answers outside those bounds from Smithy's validation layer rather
     * than with the {@code InvalidParameterException} the operations declare. A null collection is how the
     * handler reports a member the body did not carry, which takes the not-null violation.
     *
     * <p>The tags map is quoted inside its violation, the form a recorded 51-tag refusal carries, while a list
     * is answered without echoing its members, as this repo answers its other bounded lists.
     */
    private static void rejectUnsupportedTagSizes(List<String> resourceArns, Map<String, String> tags) {
        List<String> violations = new ArrayList<>();
        addArnListViolation(violations, resourceArns);
        if (tags == null) {
            violations.add(SmithyValidationErrors.notNull("tags"));
        } else {
            addIfPresent(violations, SmithyValidationErrors.Violations.QUOTED
                    .sizeOutOfRange("tags", tags.toString(), tags.size(), 1, MAX_TAG_ENTRIES));
        }
        throwIfAny(violations);
    }

    /** The TagResources counterpart of {@link #rejectUnsupportedTagSizes}, with the keys as its second member. */
    private static void rejectUnsupportedUntagSizes(List<String> resourceArns, List<String> tagKeys) {
        List<String> violations = new ArrayList<>();
        addArnListViolation(violations, resourceArns);
        if (tagKeys == null) {
            violations.add(SmithyValidationErrors.notNull("tagKeys"));
        } else {
            addIfPresent(violations, SmithyValidationErrors
                    .sizeOutOfRange("tagKeys", tagKeys.size(), 1, MAX_TAG_ENTRIES));
        }
        throwIfAny(violations);
    }

    private static void addArnListViolation(List<String> violations, List<String> resourceArns) {
        if (resourceArns == null) {
            violations.add(SmithyValidationErrors.notNull("resourceARNList"));
        } else {
            addIfPresent(violations, SmithyValidationErrors
                    .sizeOutOfRange("resourceARNList", resourceArns.size(), 1, MAX_TAGGED_RESOURCES));
        }
    }

    private static void addIfPresent(List<String> violations, String violation) {
        if (violation != null) {
            violations.add(violation);
        }
    }

    private static void throwIfAny(List<String> violations) {
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    private static void rejectOtherRegion(List<String> resourceArns, String region, String operation) {
        for (String arn : resourceArns) {
            if (!AwsArnUtils.isArn(arn)) {
                throw new AwsException("InvalidParameterException",
                        arn + " is not a valid AmazonResourceName (ARN)", 400);
            }
            String arnRegion = AwsArnUtils.regionOrDefault(arn, "");
            if (!arnRegion.isEmpty() && !arnRegion.equals(region)) {
                throw new AwsException("InvalidParameterException", "Region in the ARN " + arn
                        + " does not match with the region in which " + operation + " API is invoked", 400);
            }
        }
    }

    // Providers are only read when some ARN has a handler, so a store-only request stays cheap. When the
    // provider of an ARN's service failed, an unlisted ARN with a handler may be one it lists, so it fails.
    private Map<String, TagHandler> listedOwners(List<String> resourceArns, String region,
                                                 Map<String, AwsException> failures) {
        Map<String, TagHandler> owners = new HashMap<>();
        String accountId = regionResolver != null ? regionResolver.getAccountId() : null;
        Set<String> listed = null;
        Set<String> unreadServices = Set.of();
        for (String arn : resourceArns) {
            if (failures.containsKey(arn)) {
                continue;
            }
            TagHandler handler = ownerHandler(arn);
            if (handler == null) {
                continue;
            }
            if (handler.answersForEveryArn()) {
                owners.put(arn, handler);
                continue;
            }
            if (listed == null) {
                listed = new HashSet<>();
                ProviderScan scan = providerResources();
                unreadServices = scan.unreadServices();
                for (ExplorerResource resource : scan.resources()) {
                    String listedArn = withoutWildcard(resource.arn());
                    String resourceRegion = providerRegion(listedArn, resource.region());
                    if (resourceRegion != null && resourceRegion.equals(region)
                            && isVisible(listedArn, region, accountId)) {
                        listed.add(listedArn);
                    }
                }
            }
            // A wildcard ARN always reaches its handler, which rejects it as AWS does, listed or not.
            if (arn.endsWith(WILDCARD_SUFFIX) || listed.contains(arn)) {
                owners.put(arn, handler);
            } else if (unreadServices.contains(handler.serviceKey())) {
                failures.put(arn, new AwsException("InternalServiceException",
                        "An owning service could not be read. Retry the request.", 500));
            }
        }
        return owners;
    }

    private TagHandler ownerHandler(String arn) {
        if (!AwsArnUtils.isArn(arn)) {
            return null;
        }
        String service = AwsArnUtils.parse(arn).service();
        for (TagHandler handler : tagHandlers) {
            if (handler.serviceKey().equals(service)) {
                return handler;
            }
        }
        return null;
    }

    private static String withoutWildcard(String arn) {
        return arn.endsWith(WILDCARD_SUFFIX) ? arn.substring(0, arn.length() - WILDCARD_SUFFIX.length()) : arn;
    }

    // ─── GetResources ──────────────────────────────────────────────────────────

    public record TagFilter(String key, List<String> values) {}

    public record PageResult(List<ResourceTagMapping> items, String nextPaginationToken) {}

    /** A tagged resource, or one that was, in its Region, with the types its ARN and its owning service give it. */
    public record TaggedResource(String arn, String service, String region, Set<String> types,
                                 Map<String, String> tags) {
    }

    public PageResult getResources(List<String> resourceArnList,
                                   List<TagFilter> tagFilters,
                                   List<String> resourceTypeFilters,
                                   String paginationToken,
                                   int resourcesPerPage,
                                   String region) {
        return getResources(resourceArnList, tagFilters, resourceTypeFilters, paginationToken, resourcesPerPage,
                region, resource -> true);
    }

    /** As above, of the resources {@code included} takes too. */
    PageResult getResources(List<String> resourceArnList, List<TagFilter> tagFilters,
                            List<String> resourceTypeFilters, String paginationToken, int resourcesPerPage,
                            String region, Predicate<TaggedResource> included) {
        List<ResourceTagMapping> all = visibleEntries(region).stream()
                .filter(e -> resourceArnList == null || resourceArnList.isEmpty()
                        || resourceArnList.contains(e.mapping().getResourceArn()))
                .filter(e -> matchesTagFilters(e.mapping(), tagFilters))
                .filter(e -> matchesResourceTypeFilters(e, resourceTypeFilters))
                .filter(e -> included.test(e.resource(region)))
                .map(ViewEntry::mapping)
                .collect(Collectors.toList());

        int offset = Math.min(decodePaginationToken(paginationToken), all.size());
        int pageSize = (resourcesPerPage > 0) ? resourcesPerPage : 100;
        int end = Math.min(offset + pageSize, all.size());
        List<ResourceTagMapping> page = all.subList(offset, end);
        String nextToken = (end < all.size()) ? encodePaginationToken(end) : null;
        return new PageResult(page, nextToken);
    }

    /** The tag keys the resources of the caller's account carry, in every Region. */
    public Set<String> tagKeysInEveryRegion() {
        Set<String> keys = new TreeSet<>();
        taggedResources(List.of()).forEach(resource -> keys.addAll(resource.tags().keySet()));
        return keys;
    }

    /** The resources of the types in every Region of the caller's account, each in one Region only. */
    List<TaggedResource> taggedResources(List<String> resourceTypeFilters) {
        ProviderScan scan = providerResources();
        Set<String> regions = new TreeSet<>();
        Set<String> stored = new HashSet<>();
        synchronized (this) {
            stored.addAll(store.keySet());
        }
        stored.forEach(storeKey -> regions.add(storeKey.split("::", 2)[0]));
        for (ExplorerResource resource : scan.resources()) {
            String resourceRegion = providerRegion(withoutWildcard(resource.arn()), resource.region());
            if (resourceRegion != null) {
                regions.add(resourceRegion);
            }
        }
        List<TaggedResource> resources = new ArrayList<>();
        for (String region : regions) {
            for (ViewEntry entry : visibleEntries(region, scan)) {
                String arn = entry.mapping().getResourceArn();
                // An ARN without a region that only the store holds is visible in every region.
                boolean inRegion = !AwsArnUtils.regionOrDefault(arn, "").isEmpty() || !entry.declaredTypes().isEmpty()
                        || stored.contains(key(region, arn));
                if (inRegion && matchesResourceTypeFilters(entry, resourceTypeFilters)) {
                    resources.add(entry.resource(region));
                }
            }
        }
        return resources;
    }

    private boolean matchesTagFilters(ResourceTagMapping m, List<TagFilter> tagFilters) {
        if (tagFilters == null || tagFilters.isEmpty()) return true;
        Map<String, String> tags = m.getTags();
        for (TagFilter filter : tagFilters) {
            String tagValue = tags.get(filter.key());
            if (tagValue == null) return false;
            if (!filter.values().isEmpty() && !filter.values().contains(tagValue)) return false;
        }
        return true;
    }

    private boolean matchesResourceTypeFilters(ViewEntry entry, List<String> resourceTypeFilters) {
        if (resourceTypeFilters == null || resourceTypeFilters.isEmpty()) {
            return true;
        }
        String resourceArn = entry.mapping().getResourceArn();
        if (!AwsArnUtils.isArn(resourceArn)) {
            return false;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
        String resourceType = parsedType(arn.resource());
        // filter format is "service[:resourceType]" (e.g. "ec2:instance", "apigateway:restapis/stages")
        for (String filter : resourceTypeFilters) {
            String[] filterParts = filter.split(":", 2);
            if (!filterParts[0].equalsIgnoreCase(arn.service())) {
                continue;
            }
            if (filterParts.length == 1) {
                return true;
            }
            String filterType = filterParts[1];
            if (filterType.equalsIgnoreCase(resourceType)
                    || entry.declaredTypes().stream().anyMatch(filterType::equalsIgnoreCase)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The type segment of an ARN resource part: one leading {@code /} dropped, then cut at the
     * first {@code /} or {@code :}, so {@code function:f}, {@code instance/i-1} and
     * {@code /apikeys/k} yield {@code function}, {@code instance} and {@code apikeys}.
     */
    static String parsedType(String resource) {
        return TYPE_DELIMITER.split(stripLeadingSlash(resource), 2)[0];
    }

    private static String stripLeadingSlash(String value) {
        return value.startsWith("/") ? value.substring(1) : value;
    }

    private static String typeSuffix(String resourceType) {
        return resourceType.substring(resourceType.indexOf(':') + 1);
    }

    // ─── Merged view ───────────────────────────────────────────────────────────

    private record ViewEntry(ResourceTagMapping mapping, Set<String> declaredTypes) {

        static ViewEntry of(String arn) {
            return new ViewEntry(new ResourceTagMapping(arn), new TreeSet<>());
        }

        TaggedResource resource(String region) {
            String arn = mapping.getResourceArn();
            if (!AwsArnUtils.isArn(arn)) {
                return new TaggedResource(arn, "", region, Set.of(), mapping.getTags());
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            Set<String> types = new LinkedHashSet<>(declaredTypes);
            // The resource part of an ARN such as a queue's is its name alone, which is no type.
            if (TYPE_DELIMITER.matcher(stripLeadingSlash(parsed.resource())).find()) {
                types.add(parsedType(parsed.resource()));
            }
            return new TaggedResource(arn, parsed.service(), region,
                    types.stream().map(type -> parsed.service() + ":" + type)
                            .collect(Collectors.toCollection(LinkedHashSet::new)), mapping.getTags());
        }
    }

    /**
     * Store mappings plus every provider resource that has tags or is already in the store,
     * visible to the request's region and account. The owning service's tags win on the same
     * key. Entries are copies, so the stored mappings are never mutated.
     */
    private List<ViewEntry> visibleEntries(String region) {
        return visibleEntries(region, providerResources());
    }

    private List<ViewEntry> visibleEntries(String region, ProviderScan scan) {
        String accountId = regionResolver != null ? regionResolver.getAccountId() : null;
        // TreeMap keeps the ARN order offset pagination depends on
        Map<String, ViewEntry> byArn = new TreeMap<>();
        synchronized (this) {
            for (ResourceTagMapping stored : store.values()) {
                String arn = stored.getResourceArn();
                // ponytail: IAM is the only global service with store-only ARNs handled here; another would need adding.
                if (isVisible(arn, region, accountId) && !AwsArnUtils.isArnFor(arn, "iam") && !isArchiveArn(arn)) {
                    byArn.computeIfAbsent(arn, ViewEntry::of).mapping().getTags().putAll(stored.getTags());
                }
            }
        }
        for (ExplorerResource resource : scan.resources()) {
            String arn = withoutWildcard(resource.arn());
            String resourceRegion = providerRegion(arn, resource.region());
            // A global resource, or one owned in another region, hides any store copy of its ARN too.
            if (resourceRegion == null || !resourceRegion.equals(region) || !isVisible(arn, region, accountId)
                    || isArchiveArn(arn)) {
                byArn.remove(arn);
                continue;
            }
            ViewEntry entry = byArn.get(arn);
            if (entry == null) {
                if (resource.tags().isEmpty()) {
                    continue;
                }
                entry = ViewEntry.of(arn);
                byArn.put(arn, entry);
            }
            entry.mapping().getTags().putAll(resource.tags());
            entry.declaredTypes().add(typeSuffix(resource.resourceType()));
        }
        return new ArrayList<>(byArn.values());
    }

    private record ProviderScan(List<ExplorerResource> resources, Set<String> unreadServices) {}

    // Tags are copied inside the try so a live tag map that changes mid-copy skips only its provider,
    // and the services it declares are then unread.
    private ProviderScan providerResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        Set<String> unreadServices = new HashSet<>();
        for (ResourceProvider provider : providers) {
            try {
                List<ExplorerResource> copies = new ArrayList<>();
                for (ExplorerResource resource : provider.getResources()) {
                    copies.add(new ExplorerResource(resource.arn(), resource.resourceType(), resource.service(),
                            resource.region(), resource.owningAccountId(), resource.lastReportedAt(),
                            new HashMap<>(resource.tags())));
                }
                resources.addAll(copies);
            } catch (RuntimeException e) {
                LOG.warnv(e, "ResourceProvider {0} failed to supply resources; excluding it from tag discovery",
                        provider.getClass().getSimpleName());
                for (SupportedResourceType type : provider.getSupportedResourceTypes()) {
                    unreadServices.add(type.service());
                }
            }
        }
        return new ProviderScan(resources, unreadServices);
    }

    // Region and account come from the ARN (arn:<partition>:svc:region:acct:resource), and a string
    // that is not an ARN, or an ARN without a region, stays visible as it always has.
    private static boolean isVisible(String arn, String region, String accountId) {
        if (!AwsArnUtils.isArn(arn)) {
            return true;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.region().isEmpty() && !parsed.region().equals(region)) {
            return false;
        }
        return accountId == null || parsed.accountId().isEmpty() || parsed.accountId().equals(accountId);
    }

    // A provider resource's region is its ARN's, else the owner's region for it. Null means it has none,
    // like the IAM resources reported as "global": the tagging API never lists or routes those.
    private static String providerRegion(String arn, String ownerRegion) {
        String resourceRegion = AwsArnUtils.regionOrDefault(arn, ownerRegion);
        return resourceRegion == null || resourceRegion.isEmpty() || resourceRegion.equals(GLOBAL_REGION)
                ? null
                : resourceRegion;
    }

    // ─── GetTagKeys ────────────────────────────────────────────────────────────

    public PageResult getTagKeys(String paginationToken, int maxResults, String region) {
        List<String> keys = visibleEntries(region).stream()
                .flatMap(e -> e.mapping().getTags().keySet().stream())
                .distinct()
                .sorted()
                .collect(Collectors.toList());

        int offset = Math.min(decodePaginationToken(paginationToken), keys.size());
        int pageSize = (maxResults > 0) ? maxResults : 100;
        int end = Math.min(offset + pageSize, keys.size());
        // Return as ResourceTagMapping with just the key in the ARN field (repurposed for keys)
        List<ResourceTagMapping> page = keys.subList(offset, end).stream()
                .map(k -> new ResourceTagMapping(k))
                .collect(Collectors.toList());
        String nextToken = (end < keys.size()) ? encodePaginationToken(end) : null;
        return new PageResult(page, nextToken);
    }

    // ─── GetTagValues ──────────────────────────────────────────────────────────

    /**
     * @throws AwsException {@code ValidationException} when {@code tagKey} is unset or outside the 1 to 128
     *                      characters the AWS model declares for it, answered from Smithy's validation layer
     *                      as the writes' size bounds are
     */
    public PageResult getTagValues(String tagKey, String paginationToken, int maxResults, String region) {
        List<String> violations = new ArrayList<>();
        if (tagKey == null) {
            violations.add(SmithyValidationErrors.notNull("key"));
        } else {
            addIfPresent(violations, SmithyValidationErrors.lengthOutOfRange("key", tagKey, 1, MAX_TAG_KEY_LENGTH));
        }
        throwIfAny(violations);
        List<String> values = visibleEntries(region).stream()
                .map(e -> e.mapping().getTags().get(tagKey))
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .collect(Collectors.toList());

        int offset = Math.min(decodePaginationToken(paginationToken), values.size());
        int pageSize = (maxResults > 0) ? maxResults : 100;
        int end = Math.min(offset + pageSize, values.size());
        List<ResourceTagMapping> page = values.subList(offset, end).stream()
                .map(v -> new ResourceTagMapping(v))
                .collect(Collectors.toList());
        String nextToken = (end < values.size()) ? encodePaginationToken(end) : null;
        return new PageResult(page, nextToken);
    }

    // ─── Pagination helpers ────────────────────────────────────────────────────

    private static String encodePaginationToken(int offset) {
        return Base64.getEncoder().encodeToString(String.valueOf(offset).getBytes(StandardCharsets.UTF_8));
    }

    private static int decodePaginationToken(String token) {
        if (token == null || token.isBlank()) return 0;
        try {
            return Math.max(0, Integer.parseInt(new String(Base64.getDecoder().decode(token), StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return 0;
        }
    }
}
