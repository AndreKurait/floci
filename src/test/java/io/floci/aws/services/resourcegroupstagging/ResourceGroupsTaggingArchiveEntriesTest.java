package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService.ArnAuthorizer;
import io.floci.aws.services.resourcegroupstagging.model.ResourceTagMapping;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * AWS does not tag EventBridge archives, but an earlier Floci wrote central tagging entries for them, which stayed until the
 * archive was deleted. The central store never returns an archive ARN, and drops what it holds of them once, at startup;
 * the entries of rules and buses are left as they are.
 */
class ResourceGroupsTaggingArchiveEntriesTest {

    private static final String REGION = "us-east-1";
    private static final String ARCHIVE = "arn:aws:events:us-east-1:000000000000:archive/old";
    private static final String BUS = "arn:aws:events:us-east-1:000000000000:event-bus/orders";
    private static final String RULE = "arn:aws:events:us-east-1:000000000000:rule/orders-rule";

    private final AccountAwareStorageBackend<ResourceTagMapping> backing =
            AccountAwareStorageBackend.inMemory("000000000000");

    @Test
    void anArchiveEntryTheStoreHoldsIsNeitherListedNorReturned() {
        ResourceGroupsTaggingService service = service();
        seed(ARCHIVE, BUS, RULE);

        List<String> listed = service.getResources(List.of(), List.of(), List.of(), null, 0, REGION).items().stream()
                .map(ResourceTagMapping::getResourceArn).toList();

        assertEquals(List.of(BUS, RULE), listed);
        assertEquals(List.of(), service.getResources(List.of(ARCHIVE), List.of(), List.of(), null, 0, REGION).items());
        assertEquals(Map.of(), service.getTagsForResource(REGION, ARCHIVE));
        assertEquals(Map.of(), service.storedTags("000000000000", REGION, ARCHIVE));
        assertEquals(Map.of("owner", "platform"), service.getTagsForResource(REGION, BUS));
    }

    @Test
    void theStartupRemovesTheArchiveEntriesOnceAndLeavesRulesAndBuses() {
        seed(ARCHIVE, BUS, RULE);

        service();

        assertEquals(List.of(), keysHolding(":archive/"));
        assertEquals(1, keysHolding(":event-bus/").size());
        assertEquals(1, keysHolding(":rule/").size());

        // A second start finds nothing to remove and leaves the rest as it was.
        service();

        assertEquals(1, keysHolding(":event-bus/").size());
        assertEquals(1, keysHolding(":rule/").size());
    }

    @Test
    void anArchiveEntryOfAnotherAccountIsRemovedToo() {
        backing.putForAccount("111111111111", REGION + "::" + ARCHIVE.replace(":000000000000:", ":111111111111:"),
                mapping(ARCHIVE.replace(":000000000000:", ":111111111111:")));

        service();

        assertEquals(List.of(), keysHolding(":archive/"));
    }

    @Test
    void anUnprefixedEntryOfBeforeAccountKeysIsRemovedByItsOwnKeyAndOnlyOnce() {
        InMemoryStorage<String, ResourceTagMapping> delegate = new InMemoryStorage<>();
        AccountAwareStorageBackend<ResourceTagMapping> legacy =
                new AccountAwareStorageBackend<>(delegate, null, "000000000000");
        delegate.put(REGION + "::" + ARCHIVE, mapping(ARCHIVE));
        delegate.put(REGION + "::" + BUS, mapping(BUS));

        service(legacy);

        assertEquals(Set.of(REGION + "::" + BUS), delegate.keys());

        // The second start finds no archive key, so it removes and logs nothing.
        service(legacy);

        assertEquals(Set.of(REGION + "::" + BUS), delegate.keys());
    }

    @Test
    void aStoreThatFailsDuringTheCleanupStillStartsAndStillHidesArchives() {
        AccountAwareStorageBackend<ResourceTagMapping> failing =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "000000000000") {
                    @Override
                    public List<ResourceTagMapping> scanRaw(Predicate<String> rawKeyFilter) {
                        throw new IllegalStateException("corrupt tagging store");
                    }

                    @Override
                    public List<AccountEntry<ResourceTagMapping>> scanAllAccountEntries(Predicate<String> keyFilter) {
                        throw new IllegalStateException("corrupt tagging store");
                    }
                };
        failing.putForAccount("000000000000", REGION + "::" + ARCHIVE, mapping(ARCHIVE));
        failing.putForAccount("000000000000", REGION + "::" + BUS, mapping(BUS));

        ResourceGroupsTaggingService service = service(failing);

        assertEquals(Map.of(), service.getTagsForResource(REGION, ARCHIVE));
        assertEquals(Map.of("owner", "platform"), service.getTagsForResource(REGION, BUS));
    }

    @Test
    void tagResourcesReportsAnArchiveInTheFailedMapAndStillTagsTheOthers() {
        ResourceGroupsTaggingService service = service();

        Map<String, AwsException> failures =
                service.applyTags(List.of(ARCHIVE, BUS), Map.of("team", "a"), REGION, ArnAuthorizer.NONE);

        assertEquals(Set.of(ARCHIVE), failures.keySet());
        assertEquals("UnknownOperationException", failures.get(ARCHIVE).getErrorCode());
        assertEquals(400, failures.get(ARCHIVE).getHttpStatus());
        assertEquals("Operation is disabled in this region.", failures.get(ARCHIVE).getMessage());
        assertEquals(Map.of("team", "a"), service.getTagsForResource(REGION, BUS));
        assertEquals(List.of(), keysHolding(":archive/"));
    }

    @Test
    void untagResourcesReportsAnArchiveInTheFailedMapAndStillUntagsTheOthers() {
        ResourceGroupsTaggingService service = service();
        service.applyTags(List.of(BUS), Map.of("team", "a", "tier", "b"), REGION, ArnAuthorizer.NONE);

        Map<String, AwsException> failures = service.removeTags(List.of(ARCHIVE, BUS), List.of("team"), REGION,
                ArnAuthorizer.NONE);

        assertEquals(Set.of(ARCHIVE), failures.keySet());
        assertEquals("UnknownOperationException", failures.get(ARCHIVE).getErrorCode());
        assertEquals(Map.of("tier", "b"), service.getTagsForResource(REGION, BUS));
    }

    private ResourceGroupsTaggingService service() {
        return service(backing);
    }

    private ResourceGroupsTaggingService service(AccountAwareStorageBackend<ResourceTagMapping> backing) {
        StorageFactory factory = new StorageFactory(null, null) {
            @Override
            @SuppressWarnings("unchecked")
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                            TypeReference<Map<String, V>> typeReference) {
                return (AccountAwareStorageBackend<V>) (AccountAwareStorageBackend<?>) backing;
            }
        };
        ResourceGroupsTaggingService service = new ResourceGroupsTaggingService(factory, List.of(), List.of(),
                new RegionResolver(REGION, "000000000000"));
        service.initializeStorage();
        return service;
    }

    private void seed(String... arns) {
        for (String arn : arns) {
            backing.putForAccount("000000000000", REGION + "::" + arn, mapping(arn));
        }
    }

    private static ResourceTagMapping mapping(String arn) {
        ResourceTagMapping mapping = new ResourceTagMapping(arn);
        mapping.setTags(new HashMap<>(Map.of("owner", "platform")));
        return mapping;
    }

    private List<String> keysHolding(String part) {
        return backing.scanAllAccountEntries(key -> key.contains(part)).stream().map(entry -> entry.key()).toList();
    }
}
