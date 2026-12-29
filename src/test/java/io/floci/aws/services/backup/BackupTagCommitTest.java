package io.floci.aws.services.backup;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.backup.model.BackupPlan;
import io.floci.aws.services.backup.model.BackupVault;
import io.floci.aws.services.sns.SnsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags. */
class BackupTagCommitTest {
    private static final String ACCOUNT = "741677900013";
    private static final String REGION = "eu-west-2";

    private AccountAwareStorageBackend<BackupVault> vaults;
    private AccountAwareStorageBackend<BackupPlan> plans;
    private BackupService service;

    @BeforeEach
    void setUp() {
        vaults = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        plans = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().backup().jobCompletionDelaySeconds()).thenReturn(3600);
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(eq("backup"), anyString(), any())).thenAnswer(call -> switch ((String) call.getArgument(1)) {
            case "backup-vaults.json" -> vaults;
            case "backup-plans.json" -> plans;
            default -> AccountAwareStorageBackend.inMemory(ACCOUNT);
        });
        service = new BackupService(storage, config, new RegionResolver(REGION, ACCOUNT), JacksonConfig.jsonMapper(),
                mock(SnsService.class), allowing(BackupTopicAccess.class), mock(BackupVaultKeys.class),
                mock(BackupSourceTags.class));
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    @Test
    void aRefusedVaultTagWriteLeavesTheStoredTags() {
        String arn = service.createBackupVault("tagged", null, null, tags(), REGION).getBackupVaultArn();
        refuseVaultWrites();

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x")));

        assertEquals(tags(), service.listTags(arn));
    }

    @Test
    void aRefusedVaultUntagLeavesTheTagInPlaceForTheNextAuthorization() {
        String arn = service.createBackupVault("tagged", null, null, tags(), REGION).getBackupVaultArn();
        refuseVaultWrites();

        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner", "env")));

        assertEquals(tags(), service.listTags(arn));
    }

    @Test
    void aVaultWriteAfterARefusedOneStartsFromTheStoredTags() {
        String arn = service.createBackupVault("tagged", null, null, tags(), REGION).getBackupVaultArn();
        refuseVaultWrites();
        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev")));
        doCallRealMethod().when(vaults).put(any(), any());

        service.untagResource(arn, List.of("owner"));

        assertEquals(Map.of("env", "prod"), service.listTags(arn));
    }

    @Test
    void aRefusedPlanTagWriteLeavesTheStoredTags() {
        String arn = service.createBackupPlan("tagged", List.of(), null, tags(), REGION).getBackupPlanArn();
        refusePlanWrites();

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x")));

        assertEquals(tags(), service.listTags(arn));
    }

    @Test
    void aRefusedPlanUntagLeavesTheTagInPlaceForTheNextAuthorization() {
        String arn = service.createBackupPlan("tagged", List.of(), null, tags(), REGION).getBackupPlanArn();
        refusePlanWrites();

        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner", "env")));

        assertEquals(tags(), service.listTags(arn));
    }

    @Test
    void aPlanWriteAfterARefusedOneStartsFromTheStoredTags() {
        String arn = service.createBackupPlan("tagged", List.of(), null, tags(), REGION).getBackupPlanArn();
        refusePlanWrites();
        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev")));
        doCallRealMethod().when(plans).put(any(), any());

        service.untagResource(arn, List.of("owner"));

        assertEquals(Map.of("env", "prod"), service.listTags(arn));
    }

    private void refuseVaultWrites() {
        doThrow(new IllegalStateException("the vault store refused the write")).when(vaults).put(any(), any());
    }

    private void refusePlanWrites() {
        doThrow(new IllegalStateException("the plan store refused the write")).when(plans).put(any(), any());
    }

    private static Map<String, String> tags() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        return tags;
    }
}
