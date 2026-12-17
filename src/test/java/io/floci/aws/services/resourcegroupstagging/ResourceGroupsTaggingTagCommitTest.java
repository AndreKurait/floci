package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tags applied through the tagging store are the tags IAM reads for every service that keeps them there (Glue's jobs,
 * crawlers, triggers, workflows, connections, databases and rulesets among them): a store that refuses a write must leave
 * the stored tags as they were, for every ARN of the call.
 */
class ResourceGroupsTaggingTagCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String FIRST = "arn:aws:glue:us-east-1:000000000000:job/first";
    private static final String SECOND = "arn:aws:glue:us-east-1:000000000000:job/second";
    private static final Map<String, String> TAGS = Map.of("owner", "platform", "env", "prod");

    private final AtomicBoolean refuse = new AtomicBoolean();
    private final AtomicBoolean refuseSecondOnly = new AtomicBoolean();

    private ResourceGroupsTaggingService service() {
        StorageFactory factory = new StorageFactory(null, null) {
            @Override
            @SuppressWarnings("unchecked")
            public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                             TypeReference<Map<String, V>> typeReference) {
                return new AccountAwareStorageBackend<>(new InMemoryStorage<String, V>() {
                    @Override
                    public synchronized void put(String key, V value) {
                        if (refuse.get() || refuseSecondOnly.get() && key.endsWith(SECOND)) {
                            throw new IllegalStateException("the store refused the write");
                        }
                        super.put(key, value);
                    }
                }, null, ACCOUNT);
            }
        };
        ResourceGroupsTaggingService service = new ResourceGroupsTaggingService(factory, List.of(), List.of(),
                new RegionResolver(REGION, ACCOUNT));
        service.initializeStorage();
        return service;
    }

    @Test
    void aRefusedTagWriteLeavesTheTagsOfTheResource() {
        ResourceGroupsTaggingService service = service();
        service.tagResources(List.of(FIRST), TAGS, REGION);
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagResources(List.of(FIRST), Map.of("env", "dev", "extra", "x"), REGION));
        assertEquals(TAGS, service.storedTags(ACCOUNT, REGION, FIRST));
        assertEquals(TAGS, service.getTagsForResource(REGION, FIRST));
        assertThrows(IllegalStateException.class,
                () -> service.untagResources(List.of(FIRST), List.of("owner", "env"), REGION));
        assertEquals(TAGS, service.storedTags(ACCOUNT, REGION, FIRST));
        assertEquals(TAGS, service.getTagsForResource(REGION, FIRST));
    }

    @Test
    void aRefusedWriteForALaterArnLeavesTheTagsOfTheEarlierOnesToo() {
        ResourceGroupsTaggingService service = service();
        service.tagResources(List.of(FIRST, SECOND), TAGS, REGION);
        refuseSecondOnly.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagResources(List.of(FIRST, SECOND), Map.of("env", "dev"), REGION));
        assertEquals(TAGS, service.storedTags(ACCOUNT, REGION, FIRST));
        assertEquals(TAGS, service.storedTags(ACCOUNT, REGION, SECOND));
        assertThrows(IllegalStateException.class,
                () -> service.untagResources(List.of(FIRST, SECOND), List.of("owner"), REGION));
        assertEquals(TAGS, service.storedTags(ACCOUNT, REGION, FIRST));
        assertEquals(TAGS, service.storedTags(ACCOUNT, REGION, SECOND));
    }

    @Test
    void aRefusedFirstTagWriteLeavesTheResourceUntagged() {
        ResourceGroupsTaggingService service = service();
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.tagResources(List.of(FIRST), TAGS, REGION));
        assertEquals(Map.of(), service.storedTags(ACCOUNT, REGION, FIRST));
        assertEquals(Map.of(), service.getTagsForResource(REGION, FIRST));
    }
}
