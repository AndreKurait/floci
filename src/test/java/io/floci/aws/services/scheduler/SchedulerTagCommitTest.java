package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.ScheduleGroup;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.ParkingStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.refusals;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.spy;

/**
 * The tags of a schedule group are an authorization input IAM reads from the stored group: a store that refuses a tag
 * write must leave the tags it reads unchanged, and the group's writers take turns, so a tag write is never stored
 * over a group a delete has removed.
 */
class SchedulerTagCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @Test
    void aRefusedTagOrUntagWriteLeavesTheTagsIamReads() {
        AccountAwareStorageBackend<ScheduleGroup> groups = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        SchedulerService service = new SchedulerService(groups, AccountAwareStorageBackend.<Schedule>inMemory(ACCOUNT),
                new RegionResolver(REGION, ACCOUNT), AllowingAuthorizers.allowSchedulerRoles());
        String arn = service.createScheduleGroup("guarded", tags(), REGION).getArn();

        assertRefusedWritesLeaveTags(refusals(groups), tags -> service.tagScheduleGroup("guarded", REGION, tags),
                keys -> service.untagScheduleGroup("guarded", REGION, keys), () -> service.storedTags(arn));
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:scheduler:us-west-2:000000000000:", "arn:aws:scheduler:us-east-1:111111111111:",
            "arn:aws-cn:scheduler:us-east-1:000000000000:"})
    void aTagCallDoesNotReachTheGroupOfThatNameInAnotherRegionOrAccount(String owner) {
        SchedulerService service = new SchedulerService(AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.<Schedule>inMemory(ACCOUNT), new RegionResolver(REGION, ACCOUNT),
                AllowingAuthorizers.allowSchedulerRoles());
        SchedulerTagHandler handler = new SchedulerTagHandler(service);
        String here = service.createScheduleGroup("guarded", tags(), REGION).getArn();
        String elsewhere = owner + "schedule-group/guarded";

        for (Executable call : List.<Executable>of(() -> handler.listTags(REGION, elsewhere),
                () -> handler.tagResource(REGION, elsewhere, Map.of("env", "dev")),
                () -> handler.untagResource(REGION, elsewhere, List.of("owner")))) {
            assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, call).getErrorCode());
        }
        assertEquals(tags(), handler.listTags(REGION, here));
    }

    @Test
    void aGroupDeleteWaitsForATagWriteInFlightSoItIsNotPutBack() throws Exception {
        ParkingStore<ScheduleGroup> parking = new ParkingStore<>();
        SchedulerService service = new SchedulerService(new AccountAwareStorageBackend<>(parking, null, ACCOUNT),
                AccountAwareStorageBackend.<Schedule>inMemory(ACCOUNT), new RegionResolver(REGION, ACCOUNT),
                AllowingAuthorizers.allowSchedulerRoles());
        String arn = service.createScheduleGroup("guarded", tags(), REGION).getArn();
        parking.parkNextWrite();

        assertOperationWaitsForParkedStore(parking,
                () -> service.tagScheduleGroup("guarded", REGION, Map.of("env", "dev")),
                () -> service.deleteScheduleGroup("guarded", REGION));

        assertEquals(Map.of(), service.storedTags(arn));
    }

    @Test
    void anUntagWaitsForATagWriteInFlight() throws Exception {
        ParkingStore<ScheduleGroup> parking = new ParkingStore<>();
        SchedulerService service = new SchedulerService(new AccountAwareStorageBackend<>(parking, null, ACCOUNT),
                AccountAwareStorageBackend.<Schedule>inMemory(ACCOUNT), new RegionResolver(REGION, ACCOUNT),
                AllowingAuthorizers.allowSchedulerRoles());
        String arn = service.createScheduleGroup("guarded", tags(), REGION).getArn();
        parking.parkNextWrite();

        assertOperationWaitsForParkedStore(parking,
                () -> service.tagScheduleGroup("guarded", REGION, Map.of("env", "dev")),
                () -> service.untagScheduleGroup("guarded", REGION, List.of("owner")));

        assertEquals(Map.of("env", "dev"), service.storedTags(arn));
    }
}
