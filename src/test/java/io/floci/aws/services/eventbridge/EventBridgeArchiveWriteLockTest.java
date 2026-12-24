package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.eventbridge.model.Archive;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceRoles;
import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * An archive's writers take the archive lock while they store it: an update in flight holds back a second update, which
 * reads the archive under the lock and so keeps both changes, and a create of the same name, which is then refused.
 */
class EventBridgeArchiveWriteLockTest {
    private static final String REGION = "us-east-1";
    private static final String SOURCE = "arn:aws:events:us-east-1:000000000000:event-bus/default";

    private ParkingStore<Archive> archives;
    private EventBridgeService service;

    @BeforeEach
    void setUp() {
        archives = new ParkingStore<>();
        service = new EventBridgeService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                archives, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"), JacksonConfig.jsonMapper(), null,
                mock(TargetDispatcher.class), mock(ReplayDispatcher.class), new ResourceGroupsTaggingService(null),
                mock(AppSyncTargetValidator.class), allowServiceRoles());
        service.createArchive("guarded", SOURCE, "d", null, 7, REGION);
        archives.parkNextWrite();
    }

    @Test
    void anUpdateWaitsForAnUpdateInFlightAndKeepsBothChanges() throws Exception {
        assertOperationWaitsForParkedStore(archives,
                () -> service.updateArchive("guarded", "described", null, null, REGION),
                () -> service.updateArchive("guarded", null, null, 30, REGION));

        assertEquals("described", service.describeArchive("guarded", REGION).getDescription());
        assertEquals(30, service.describeArchive("guarded", REGION).getRetentionDays());
    }

    @Test
    void aCreateOfTheSameNameWaitsForAnUpdateInFlightAndIsRefused() throws Exception {
        assertOperationWaitsForParkedStore(archives,
                () -> service.updateArchive("guarded", "described", null, null, REGION),
                () -> assertThrows(AwsException.class,
                        () -> service.createArchive("guarded", SOURCE, "other", null, 1, REGION)));

        assertEquals("described", service.describeArchive("guarded", REGION).getDescription());
        assertEquals(7, service.describeArchive("guarded", REGION).getRetentionDays());
    }
}
