package io.floci.aws.services.backup;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.backup.BackupClient;
import software.amazon.awssdk.services.backup.model.BackupPlan;
import software.amazon.awssdk.services.backup.model.BackupPlanInput;
import software.amazon.awssdk.services.backup.model.BackupRule;
import software.amazon.awssdk.services.backup.model.BackupRuleInput;
import software.amazon.awssdk.services.backup.model.BackupSelection;
import software.amazon.awssdk.services.backup.model.ConditionType;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A plan and a selection are read back with every setting they were given. */
@QuarkusTest
class BackupPlanSettingsIntegrationTest {

    @Test
    void aPlanAndASelectionKeepTheirSettings() {
        try (BackupClient backup = AwsTestClients.create(BackupClient.builder(), "741677900002", Region.EU_WEST_2)) {
            BackupRuleInput rule = BackupRuleInput.builder().ruleName("daily").targetBackupVaultName("vault")
                    .indexActions(action -> action.resourceTypes("S3"))
                    .lifecycle(lifecycle -> lifecycle.deleteAfterDays(400L).moveToColdStorageAfterDays(30L)
                            .optInToArchiveForSupportedResources(true)).build();
            String id = backup.createBackupPlan(request -> request.backupPlan(plan -> plan.backupPlanName("plan")
                    .rules(rule).advancedBackupSettings(setting -> setting.resourceType("EC2")
                            .backupOptions(Map.of("WindowsVSS", "enabled"))))).backupPlanId();
            BackupPlan held = backup.getBackupPlan(request -> request.backupPlanId(id)).backupPlan();
            assertEquals(Map.of("WindowsVSS", "enabled"), held.advancedBackupSettings().getFirst().backupOptions());
            BackupRule stored = held.rules().getFirst();
            assertEquals("S3", stored.indexActions().getFirst().resourceTypes().getFirst());
            assertTrue(stored.lifecycle().optInToArchiveForSupportedResources());

            BackupPlanInput plain = BackupPlanInput.builder().backupPlanName("plan").rules(rule).build();
            backup.updateBackupPlan(request -> request.backupPlanId(id).backupPlan(plain));
            assertFalse(backup.getBackupPlan(request -> request.backupPlanId(id)).backupPlan()
                    .hasAdvancedBackupSettings());

            String selection = backup.createBackupSelection(request -> request.backupPlanId(id)
                    .backupSelection(selected -> selected.selectionName("selection")
                            .iamRoleArn("arn:aws:iam::741677900002:role/backup")
                            .listOfTags(tag -> tag.conditionType(ConditionType.STRINGEQUALS).conditionKey("env")
                                    .conditionValue("prod"))
                            .conditions(conditions -> conditions.stringNotLike(condition -> condition
                                    .conditionKey("aws:ResourceTag/env").conditionValue("test*")))))
                    .selectionId();
            BackupSelection read = backup.getBackupSelection(request -> request.backupPlanId(id)
                    .selectionId(selection)).backupSelection();
            assertEquals("prod", read.listOfTags().getFirst().conditionValue());
            assertEquals("test*", read.conditions().stringNotLike().getFirst().conditionValue());

            backup.deleteBackupSelection(request -> request.backupPlanId(id).selectionId(selection));
            backup.deleteBackupPlan(request -> request.backupPlanId(id));
        }
    }
}
