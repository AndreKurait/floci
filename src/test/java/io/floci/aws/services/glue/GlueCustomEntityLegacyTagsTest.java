package io.floci.aws.services.glue;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.glue.model.CustomEntityType;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

class GlueCustomEntityLegacyTagsTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String TARGET = "arn:aws:glue:us-east-1:111111111111:customEntityType/legacy";
    private static final String KEY = REGION + "/legacy";

    @Test
    void legacyTagsMigrateOnceAndDoNotReturnAfterRemovalOrAnEmptyTagStore() {
        AccountAwareStorageBackend<CustomEntityType> store = AccountAwareStorageBackend.inMemory(ACCOUNT);
        store.putAllAtomicallyForAccount(ACCOUNT, Map.of(KEY,
                new CustomEntityType("legacy", "pattern", null, Map.of("owner", "original"))));
        ResourceGroupsTaggingService tagging = new ResourceGroupsTaggingService(null);
        GlueCustomEntityService service = service(store, tagging);

        assertEquals(Map.of("owner", "original"), service.getTags(TARGET, REGION));
        assertTrue(store.getForAccount(ACCOUNT, KEY).orElseThrow().tags().isEmpty());
        service.untagResource(TARGET, List.of("owner"), REGION);
        assertTrue(service(store, tagging).getTags(TARGET, REGION).isEmpty());
        assertTrue(service(store, new ResourceGroupsTaggingService(null)).getTags(TARGET, REGION).isEmpty());
    }

    @Test
    void failedDefinitionWriteRestoresSharedTagsAndRetainsTheLegacyRecord() {
        AccountAwareStorageBackend<CustomEntityType> store = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        CustomEntityType legacy = new CustomEntityType("legacy", "pattern", null, Map.of("owner", "original"));
        store.putAllAtomicallyForAccount(ACCOUNT, Map.of(KEY, legacy));
        ResourceGroupsTaggingService tagging = new ResourceGroupsTaggingService(null);
        tagging.replaceResourceTags(TARGET, Map.of("existing", "kept"), REGION);
        RuntimeException failure = new IllegalStateException("definition write failed");
        doThrow(failure).when(store).putAllAtomicallyForAccount(eq(ACCOUNT), anyMap());

        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> service(store, tagging).getTags(TARGET, REGION)));
        assertEquals(legacy, store.getForAccount(ACCOUNT, KEY).orElseThrow());
        assertEquals(Map.of("existing", "kept"), tagging.storedTags(ACCOUNT, REGION, TARGET));
    }

    private static GlueCustomEntityService service(AccountAwareStorageBackend<CustomEntityType> store,
                                                   ResourceGroupsTaggingService tagging) {
        return new GlueCustomEntityService(store, new RegionResolver(REGION, ACCOUNT), JacksonConfig.jsonMapper(), tagging);
    }
}
