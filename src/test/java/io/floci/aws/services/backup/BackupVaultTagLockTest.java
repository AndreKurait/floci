package io.floci.aws.services.backup;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.backup.model.BackupVault;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.ParkingStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A vault's tag write reads the stored vault, changes its tags and stores it, and a failed store gives it its old tags
 * back: it takes the vault's monitor, as the vault's other writes do, so none of them stores the vault meanwhile with
 * tags the store has not yet accepted, and two tag writes never interleave.
 */
class BackupVaultTagLockTest {
    private static final String ACCOUNT = "741677900013";
    private static final String REGION = "eu-west-2";

    private ParkingStore<BackupVault> vaults;
    private BackupService service;

    @BeforeEach
    void setUp() {
        vaults = new ParkingStore<>();
        AccountAwareStorageBackend<BackupVault> vaultStore = new AccountAwareStorageBackend<>(vaults, null, ACCOUNT);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().backup().jobCompletionDelaySeconds()).thenReturn(3600);
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(eq("backup"), anyString(), any())).thenAnswer(call ->
                "backup-vaults.json".equals(call.getArgument(1)) ? vaultStore : AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new BackupService(storage, config, new RegionResolver(REGION, ACCOUNT), JacksonConfig.jsonMapper(),
                mock(SnsService.class), allowing(BackupTopicAccess.class), mock(BackupVaultKeys.class),
                mock(BackupSourceTags.class));
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    @ParameterizedTest
    @ValueSource(strings = {"untag", "putLockConfiguration", "deleteLockConfiguration"})
    void aWriteOfTheVaultWaitsForATagWriteInFlight(String other) throws Exception {
        String arn = service.createBackupVault("tagged", null, null, tags(), REGION).getBackupVaultArn();
        vaults.parkNextWrite();
        Runnable waiting = switch (other) {
            case "untag" -> () -> service.untagResource(arn, List.of("owner"));
            case "putLockConfiguration" -> () -> service.putBackupVaultLockConfiguration("tagged", REGION, 1L, 30L, null);
            default -> () -> service.deleteBackupVaultLockConfiguration("tagged", REGION);
        };

        assertOperationWaitsForParkedStore(vaults, () -> service.tagResource(arn, Map.of("env", "dev")), waiting);

        Map<String, String> expected = "untag".equals(other) ? Map.of("env", "dev")
                : Map.of("owner", "platform", "env", "dev");
        assertEquals(expected, service.listTags(arn));
        if ("putLockConfiguration".equals(other)) {
            assertTrue(service.describeBackupVault("tagged", REGION).isLocked());
        }
    }

    private static Map<String, String> tags() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        return tags;
    }
}
