package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.logs.model.LogGroup;
import io.floci.aws.services.cloudwatch.logs.model.LogStream;
import io.floci.aws.testing.ParkingStore;
import io.floci.aws.testing.RefusingStore;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tags are an authorization input, read by the IAM stored-tag path: a store that refuses a log group tag write must
 * leave readers the stored tags, and no other write of the group may store it while a tag write is in flight.
 */
class CloudWatchLogsGroupTagCommitTest {
    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String GROUP = "/aws/tagged";

    private CloudWatchLogsService service(StorageBackend<String, LogGroup> rawGroups) {
        return new CloudWatchLogsService(new AccountAwareStorageBackend<>(rawGroups, null, ACCOUNT),
                AccountAwareStorageBackend.<LogStream>inMemory(ACCOUNT),
                AccountAwareStorageBackend.<LogEvent>inMemory(ACCOUNT),
                new InMemoryStorage<>(), new InMemoryStorage<>(), 1, new RegionResolver(REGION, ACCOUNT));
    }

    @Test
    void aRefusedTagOrUntagWriteLeavesTheStoredTags() {
        RefusingStore<LogGroup> groups = new RefusingStore<>();
        CloudWatchLogsService service = service(groups);
        service.createLogGroup(GROUP, null, tags(), REGION);

        assertRefusedWritesLeaveTags(groups::refuse, tags -> service.tagLogGroup(GROUP, tags, REGION),
                keys -> service.untagLogGroup(GROUP, keys, REGION),
                () -> service.groupTagsInAccount(ACCOUNT, REGION, GROUP), () -> service.listTagsLogGroup(GROUP, REGION));
    }

    /**
     * A group's other writers store the same group a tag write has just given new tags, so they take the monitor the
     * tag write holds: one that did not could store tags the store has not yet accepted.
     */
    @ParameterizedTest
    @ValueSource(strings = {"putRetentionPolicy", "deleteRetentionPolicy", "putDeletionProtection",
            "putBearerTokenAuthentication", "associateKmsKey", "disassociateKmsKey"})
    void aWriteOfTheGroupWaitsForATagWriteInFlight(String writer) throws Exception {
        ParkingStore<LogGroup> groups = new ParkingStore<>();
        CloudWatchLogsService service = service(groups);
        service.createLogGroup(GROUP, null, tags(), REGION);
        groups.parkNextWrite();
        Runnable other = switch (writer) {
            case "putRetentionPolicy" -> () -> service.putRetentionPolicy(GROUP, 7, REGION);
            case "deleteRetentionPolicy" -> () -> service.deleteRetentionPolicy(GROUP, REGION);
            case "putDeletionProtection" -> () -> service.putLogGroupDeletionProtection(GROUP, true, REGION);
            case "putBearerTokenAuthentication" -> () -> service.putBearerTokenAuthentication(GROUP, true, REGION);
            case "associateKmsKey" -> () -> service.associateKmsKey(GROUP, "arn:aws:kms:us-east-1:" + ACCOUNT
                    + ":key/1234abcd-12ab-34cd-56ef-1234567890ab", REGION);
            default -> () -> service.disassociateKmsKey(GROUP, REGION);
        };

        assertOperationWaitsForParkedStore(groups,
                () -> service.tagLogGroup(GROUP, Map.of("env", "dev"), REGION), other);

        assertEquals(Map.of("owner", "platform", "env", "dev"), service.groupTagsInAccount(ACCOUNT, REGION, GROUP));
    }
}
