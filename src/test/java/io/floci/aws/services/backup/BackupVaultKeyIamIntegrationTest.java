package io.floci.aws.services.backup;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.KeyCaller;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.backup.BackupClient;
import software.amazon.awssdk.services.backup.model.BackupVaultListMember;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.Objects;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.KeyCaller.onlyWith;
import static io.floci.aws.testing.KeyCaller.unless;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Who creates a backup vault needs the AWS KMS permissions the developer guide lists on the key the vault is encrypted
 * with (https://docs.aws.amazon.com/aws-backup/latest/devguide/access-control.html#backup-api-permissions-ref and
 * logicallyairgappedvault.html#key-policy-lag-vault-creation), and the action of AWS Backup's storage the first lists.
 * A request refused for them makes no vault.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class BackupVaultKeyIamIntegrationTest {

    /** The two requests that make a vault, and what each needs on the key: kms:RetireGrant isn't among it. */
    enum Request {
        VAULT("kms:CreateGrant", "kms:GenerateDataKey", "kms:Decrypt", "kms:DescribeKey") {
            @Override
            void send(BackupClient backup, String name, String key) {
                backup.createBackupVault(request -> request.backupVaultName(name).encryptionKeyArn(key));
            }
        },
        AIR_GAPPED_VAULT("kms:CreateGrant", "kms:DescribeKey") {
            @Override
            void send(BackupClient backup, String name, String key) {
                backup.createLogicallyAirGappedBackupVault(request -> request.backupVaultName(name)
                        .encryptionKeyArn(key).minRetentionDays(7L).maxRetentionDays(30L));
            }
        };

        final List<String> needed;

        Request(String... needed) {
            this.needed = List.of(needed);
        }

        abstract void send(BackupClient backup, String name, String key);
    }

    @RegisterExtension
    final KeyCaller user = new KeyCaller("backup:*", "backup-storage:*");

    private BackupClient root;
    private BackupClient caller;
    private KmsClient kms;

    @BeforeEach
    void open() {
        root = user.admin(BackupClient.builder());
        kms = user.admin(KmsClient.builder());
        caller = user.client(BackupClient.builder());
    }

    // Catches: a permission of the guide's not asked for, one asked for with another kms:ViaService, or a vault that a
    // refused request leaves.
    @ParameterizedTest
    @EnumSource
    void aVaultUnderAKeyNeedsThePermissionsTheGuideListsOnIt(Request request) {
        String key = user.key(Region.US_EAST_1, "alias/vaults");
        for (String missing : request.needed) {
            user.allow(statement("Allow", request.needed.stream().filter(action -> !action.equals(missing)).toList(),
                    key));
            assertRefused(request, key, missing);
        }
        String all = statement("Allow", request.needed, key);
        user.allow(all, unless("kms:ViaService", "backup.us-west-2.amazonaws.com"));
        assertRefused(request, key, "another ViaService");

        user.allow(all, unless("kms:ViaService", "backup.us-east-1.amazonaws.com"));
        request.send(caller, "vault", "alias/vaults");
        assertEquals(List.of(key), keys());
        assertEquals(key, root.describeBackupVault(vault -> vault.backupVaultName("vault")).encryptionKeyArn());
    }

    // Catches: the grant refused to a caller who has it with the condition of AWS's managed policy and the guide's
    // example key policy, or given to one whose policy names another service's encryption context.
    @ParameterizedTest
    @EnumSource
    void theGrantHasTheKeyOfTheEncryptionContextAwssPoliciesName(Request request) {
        String key = user.key(Region.US_EAST_1, "alias/vaults");
        String others = statement("Allow", request.needed.subList(1, request.needed.size()), key);
        user.allow(others, grantWith("StringEquals", "kms:EncryptionContextKeys", "aws:ebs:id"));
        assertRefused(request, key, "another key of the context");
        user.allow(others, grantWith("StringLike", "kms:EncryptionContext:aws:backup:backup-vault", "*"));
        assertRefused(request, key, "what the context holds");

        user.allow(others, grantWith("StringEquals", "kms:EncryptionContextKeys", "aws:backup:backup-vault"));
        request.send(caller, "vault", key);
        assertEquals(List.of(key), keys());
    }

    // Catches: a permission AWS's managed policy gives a vault's creator refused, or the kms:Decrypt it lacks not
    // asked.
    @Test
    void awsBackupFullAccessCreatesAVaultUnderAKeyWithDecryptBesideIt() {
        String key = user.key(Region.US_EAST_1, "alias/vaults");
        user.allow();
        user.admin(IamClient.builder()).attachUserPolicy(attach -> attach.userName(user.userName())
                .policyArn("arn:aws:iam::aws:policy/AWSBackupFullAccess"));
        assertRefused(Request.VAULT, key, "kms:Decrypt");
        Request.AIR_GAPPED_VAULT.send(caller, "air-gapped", key);
        user.allow(statement("Allow", "kms:Decrypt", key));
        Request.VAULT.send(caller, "vault", key);
        assertEquals(List.of(key, key), keys());
    }

    // Catches: a vault made by who may not use AWS Backup's storage, or that asked for a logically air-gapped one, of
    // which the guide doesn't say it.
    @Test
    void aVaultNeedsTheActionOfItsStorageWhateverItsKey() {
        String key = user.key(Region.US_EAST_1, "alias/vaults");
        user.allowAlone(statement("Allow", List.of("backup:*", "kms:*"), "*"));
        for (String named : new String[]{null, key}) {
            assertThat(AwsSdkErrors.assertAwsError("AccessDeniedException", 403,
                    () -> Request.VAULT.send(caller, "vault", named)).awsErrorDetails().errorMessage(),
                    containsString("backup-storage:MountCapsule"));
        }
        assertEquals(List.of(), root.listBackupVaults().backupVaultList());
        Request.AIR_GAPPED_VAULT.send(caller, "air-gapped", key);

        user.allowAlone(statement("Allow", List.of("backup:CreateBackupVault", "backup-storage:MountCapsule"), "*"));
        Request.VAULT.send(caller, "vault", null);
        assertEquals(2, keys().size());
    }

    // Catches: a condition on what the guide doesn't say of the requests taken as met.
    @ParameterizedTest
    @EnumSource
    void aConditionOnWhatNoPageSaysOfTheGrantRefuses(Request request) {
        String key = user.key(Region.US_EAST_1, "alias/vaults");
        user.allow(statement("Allow", request.needed.subList(1, request.needed.size()), key),
                onlyWith("kms:CreateGrant", "kms:GranteePrincipal", "*"));
        assertRefused(request, key, "a grant for some principal");
    }

    // Catches: a permission asked for on the AWS managed key of AWS Backup, a vault that doesn't report that key, or
    // one asked for a logically air-gapped vault whose request names no key.
    @Test
    void theAwsManagedKeyNeedsNoPermission() {
        user.allow();
        Request.VAULT.send(caller, "without", null);
        Request.VAULT.send(caller, "named", "alias/aws/backup");
        String managed = kms.describeKey(request -> request.keyId("alias/aws/backup")).keyMetadata().arn();
        assertEquals(List.of(managed, managed), keys());
        Request.AIR_GAPPED_VAULT.send(caller, "air-gapped", null);
        assertEquals(List.of(managed, managed), keys());
    }

    // Catches: a vault under a key that isn't there, is disabled, is asymmetric or is one of another Region.
    @ParameterizedTest
    @EnumSource
    void aKeyThatCannotEncryptAVaultIsRefused(Request request) {
        user.allow(statement("Allow", "kms:*", "*"));
        String disabled = user.disabledKey(Region.US_EAST_1);
        assertInvalid(request, disabled, disabled + " is disabled.");
        String asymmetric = user.asymmetricKey(Region.US_EAST_1);
        assertInvalid(request, asymmetric, "CustomerMasterKeySpec of type RSA_2048 is not supported. "
                + "Please use type of SYMMETRIC_DEFAULT.");
        assertInvalid(request, "alias/none", "");
        assertInvalid(request, user.key(Region.US_WEST_2), "");
        assertEquals(List.of(), root.listBackupVaults().backupVaultList());
    }

    private void assertInvalid(Request request, String key, String reason) {
        assertThat(AwsSdkErrors.assertAwsError("InvalidParameterValueException", 400,
                () -> request.send(caller, "vault", key)).awsErrorDetails().errorMessage(),
                startsWith("Invalid Key provided by the user. " + reason));
    }

    private void assertRefused(Request request, String key, String why) {
        AwsSdkErrors.assertAwsError("AccessDeniedException", 403, "Insufficient privileges to perform this action.",
                () -> request.send(caller, "vault", key));
        assertEquals(List.of(), root.listBackupVaults().backupVaultList(), why);
    }

    /** The keys of the account's vaults that have one. */
    private List<String> keys() {
        return root.listBackupVaults().backupVaultList().stream().map(BackupVaultListMember::encryptionKeyArn)
                .filter(Objects::nonNull).toList();
    }

    /** The statement of AWS's policies on the grant, with {@code operator} on {@code conditionKey} for its context. */
    private static String grantWith(String operator, String conditionKey, String value) {
        return """
                {"Effect":"Allow","Action":"kms:CreateGrant","Resource":"*","Condition":{
                 "ForAnyValue:%s":{"%s":"%s"},"Bool":{"kms:GrantIsForAWSResource":true},
                 "StringLike":{"kms:ViaService":"backup.*.amazonaws.com"}}}""".formatted(operator, conditionKey, value);
    }
}
