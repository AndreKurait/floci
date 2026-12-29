package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.backup.BackupClient;
import software.amazon.awssdk.services.backup.model.BackupVaultListMember;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The key of a stack's backup vault is used as who the stack acts as: its service role, or the caller of the operation
 * without one.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationBackupVaultKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String BACKUP = allow("backup:*", "backup-storage:*");
    private static final String AIR_GAPPED = "LogicallyAirGappedBackupVault";

    // Catches: a stack that makes a vault under a key neither its role nor its caller may use.
    @ParameterizedTest
    @CsvSource({"BackupVault, kms:Decrypt", "BackupVault, kms:GenerateDataKey",
            "LogicallyAirGappedBackupVault, kms:CreateGrant", "LogicallyAirGappedBackupVault, kms:DescribeKey"})
    void aStacksVaultUnderAKeyNeedsTheRightToUseTheKey(String type, String missing) {
        String key = key("vaults");
        List<String> needed = AIR_GAPPED.equals(type) ? List.of("kms:CreateGrant", "kms:DescribeKey")
                : List.of("kms:CreateGrant", "kms:GenerateDataKey", "kms:Decrypt", "kms:DescribeKey");
        String template = vault(type, "vaults", "one");
        createAs(caller(STACKS_ONLY, BACKUP, statement("Allow",
                needed.stream().filter(action -> !action.equals(missing)).toList(), key)), template, null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("Insufficient privileges to perform this action."));
        deleteStack(root);
        assertEquals(List.of(), vaults());

        createAs(root, template, serviceRole(EnforcementFixtures.uniqueName("vaults"),
                String.join(",", BACKUP, statement("Allow", needed, key))));
        assertEquals("CREATE_COMPLETE", terminal());
        assertEquals(List.of(key), vaults().stream().map(BackupVaultListMember::encryptionKeyArn).toList());
        deleteStack(root);
    }

    // Catches: a stack that makes a vault for who may not use AWS Backup's storage.
    @Test
    void aStacksVaultNeedsTheActionOfItsStorage() {
        String template = "{\"Resources\": {\"Vault\": {\"Type\": \"AWS::Backup::BackupVault\", \"Properties\": {"
                + "\"BackupVaultName\": \"vault-" + suffix + "\"}}}}";
        String refused = serviceRole(EnforcementFixtures.uniqueName("vaults"), allow("backup:*"));
        createAs(root, template, refused);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("backup-storage:MountCapsule"));
        assertEquals(List.of(), vaults());
        deleteStack(root);

        createAs(root, template, serviceRole(EnforcementFixtures.uniqueName("vaults"),
                allow("backup:*", "backup-storage:MountCapsule")));
        assertEquals("CREATE_COMPLETE", terminal());
        deleteStack(root);
    }

    // Catches: a vault replaced at an update of a stack that names its key by an alias.
    @ParameterizedTest
    @ValueSource(strings = {"BackupVault", AIR_GAPPED})
    void anUpdateThatLeavesTheAliasOfTheKeyKeepsTheVault(String type) {
        String key = key("vaults");
        deploy("CreateStack", root, vault(type, "vaults", "one"), "CREATE_COMPLETE");
        BackupVaultListMember made = vaults().getFirst();
        assertEquals(key, made.encryptionKeyArn());

        deploy("UpdateStack", root, vault(type, "vaults", "two"), "UPDATE_COMPLETE");
        assertEquals(List.of(made), vaults());
        try (BackupClient backup = backup()) {
            assertEquals("two", backup.listTags(request -> request.resourceArn(made.backupVaultArn())).tags()
                    .get("step"));
        }
        deleteStack(root);
    }

    private String vault(String type, String alias, String step) {
        return """
                {"Resources": {"Vault": {"Type": "AWS::Backup::%s", "Properties": {
                  "BackupVaultName": "vault-%s", "EncryptionKeyArn": "alias/%s-%s", "BackupVaultTags": {"step": "%s"}%s
                }}}}""".formatted(type, suffix, alias, suffix, step,
                AIR_GAPPED.equals(type) ? ", \"MinRetentionDays\": 7, \"MaxRetentionDays\": 30" : "");
    }

    private String key(String alias) {
        return EnforcementFixtures.createKmsKeyNamed(port(), auth(account, "kms"), "alias/" + alias + "-" + suffix);
    }

    private List<BackupVaultListMember> vaults() {
        try (BackupClient backup = backup()) {
            return backup.listBackupVaults().backupVaultList();
        }
    }

    private BackupClient backup() {
        return AwsTestClients.create(BackupClient.builder(), account, Region.US_EAST_1);
    }
}
