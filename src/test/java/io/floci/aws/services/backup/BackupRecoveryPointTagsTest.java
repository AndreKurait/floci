package io.floci.aws.services.backup;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.backup.model.BackupJob;
import io.floci.aws.services.backup.model.RecoveryPoint;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.TestTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * A recovery point has the tags of its resource and those its job was given, which {@code aws:ResourceTag} reads, and
 * its own are changed by its ARN (https://docs.aws.amazon.com/aws-backup/latest/devguide/tagging-recovery-points.html
 * and tags-on-backups.html).
 */
class BackupRecoveryPointTagsTest {
    private static final String ACCOUNT = "741677900014";
    private static final String REGION = "eu-west-2";
    private static final String VAULT = "tagged";
    private static final String RESOURCE = "arn:aws:s3:::tagged-bucket";
    private static final int COMPLETION_DELAY_SECONDS = 3;

    private final TestTime time = TestTime.create();
    private final AccountAwareStorageBackend<RecoveryPoint> recoveryPoints =
            spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
    private final BackupSourceTags sourceTags = mock(BackupSourceTags.class);
    private BackupService service;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().backup().jobCompletionDelaySeconds()).thenReturn(COMPLETION_DELAY_SECONDS);
        service = new BackupService(
                new InMemoryStorageFactory(ACCOUNT).withStore("backup-recovery-points.json", recoveryPoints), config,
                new RegionResolver(REGION, ACCOUNT), JacksonConfig.jsonMapper(), mock(SnsService.class),
                allowing(BackupTopicAccess.class), mock(BackupVaultKeys.class),
                sourceTags, time.clock(), time.newScheduler());
        service.createBackupVault(VAULT, null, null, Map.of("env", "vault"), REGION);
    }

    @Test
    void aRecoveryPointHasTheTagsItsJobWasGiven() {
        String arn = recoveryPoint(Map.of("env", "prod", "team", "blue"));

        assertEquals(Map.of("env", "prod", "team", "blue"), service.listTags(arn));
        assertEquals(Map.of("env", "prod", "team", "blue"), service.storedTags(arn));
        assertEquals(Map.of(), service.listTags(recoveryPoint(Map.of())));
    }

    @Test
    void aRecoveryPointHasTheTagsOfItsResourceToo() {
        when(sourceTags.of(RESOURCE)).thenReturn(Map.of("env", "source", "owner", "platform"));

        String arn = recoveryPoint(Map.of("env", "prod", "team", "blue"));
        when(sourceTags.of(RESOURCE)).thenReturn(Map.of());

        assertEquals(Map.of("env", "prod", "team", "blue", "owner", "platform"), service.storedTags(arn));
    }

    @Test
    void aJobFailsWhoseRecoveryPointWouldHaveMoreThanFiftyTags() {
        Map<String, String> fifty = new HashMap<>();
        for (int i = 0; i < 50; i++) {
            fifty.put("key" + i, "source");
        }
        when(sourceTags.of(RESOURCE)).thenReturn(fifty);

        assertEquals(50, service.storedTags(recoveryPoint(Map.of("key0", "job"))).size());
        BackupJob failed = finishedJob(Map.of("one", "more"));

        assertEquals("FAILED", failed.getState());
        assertEquals("The recovery point would have more than 50 tags with those of the resource: 51",
                failed.getStatusMessage());
        assertEquals(time.now().getEpochSecond(), failed.getCompletionDate());
        assertNull(failed.getRecoveryPointArn());
        assertEquals(1, service.listRecoveryPointsByBackupVault(VAULT, REGION).size());
        assertEquals(1, service.describeBackupVault(VAULT, REGION).getNumberOfRecoveryPoints());
    }

    @Test
    void aRecoveryPointsTagsAreChangedByItsArn() {
        String arn = recoveryPoint(Map.of("env", "prod", "team", "blue"));

        service.tagResource(arn, Map.of("env", "dev", "owner", "platform"));
        service.untagResource(arn, List.of("team", "none"));

        assertEquals(Map.of("env", "dev", "owner", "platform"), service.storedTags(arn));
        assertEquals("COMPLETED", service.describeRecoveryPoint(VAULT, arn, REGION).getStatus());
    }

    @Test
    void aRecoveryPointStoredBeforeItHadTagsTakesSome() {
        String arn = recoveryPoint(Map.of("env", "prod"));
        service.describeRecoveryPoint(VAULT, arn, REGION).setTags(null);
        assertEquals(Map.of(), service.listTags(arn));
        service.untagResource(arn, List.of("env"));

        service.tagResource(arn, Map.of("team", "blue"));

        assertEquals(Map.of("team", "blue"), service.storedTags(arn));
    }

    @Test
    void aRefusedWriteLeavesTheStoredTags() {
        String arn = recoveryPoint(Map.of("env", "prod"));
        doThrow(new IllegalStateException("the store refused the write")).when(recoveryPoints).put(any(), any());

        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev")));
        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("env")));

        assertEquals(Map.of("env", "prod"), service.storedTags(arn));
    }

    @Test
    void aRecoveryPointThatIsGoneOrOfAnotherRegionHasNoTags() {
        String arn = recoveryPoint(Map.of("env", "prod"));
        assertNotFound(arn.replace(REGION, "eu-west-1"));
        service.deleteRecoveryPoint(VAULT, arn, REGION);

        assertNotFound(arn);
    }

    private void assertNotFound(String arn) {
        for (AwsException refused : List.of(assertThrows(AwsException.class, () -> service.listTags(arn)),
                assertThrows(AwsException.class, () -> service.tagResource(arn, Map.of("env", "dev"))),
                assertThrows(AwsException.class, () -> service.untagResource(arn, List.of("env"))))) {
            assertEquals("ResourceNotFoundException", refused.getErrorCode());
            assertEquals("Resource not found: " + arn, refused.getMessage());
            assertEquals(400, refused.getHttpStatus());
        }
        assertEquals(Map.of(), service.storedTags(arn));
    }

    private String recoveryPoint(Map<String, String> tags) {
        return finishedJob(tags).getRecoveryPointArn();
    }

    private BackupJob finishedJob(Map<String, String> tags) {
        BackupJob job = service.startBackupJob(VAULT, RESOURCE, "role", null, tags, REGION);
        time.advance(Duration.ofSeconds(COMPLETION_DELAY_SECONDS));
        return service.describeBackupJob(job.getBackupJobId());
    }
}
