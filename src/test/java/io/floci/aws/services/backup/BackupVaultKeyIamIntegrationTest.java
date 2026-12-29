package io.floci.aws.services.backup;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.backup.BackupClient;
import software.amazon.awssdk.services.backup.model.BackupException;
import software.amazon.awssdk.services.backup.model.BackupVaultListMember;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Who creates a backup vault needs the AWS KMS permissions the developer guide lists on the key the vault is encrypted
 * with (https://docs.aws.amazon.com/aws-backup/latest/devguide/access-control.html#backup-api-permissions-ref and
 * logicallyairgappedvault.html#key-policy-lag-vault-creation), and the action of AWS Backup's storage the first lists.
 * A request refused for them makes no vault.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class BackupVaultKeyIamIntegrationTest {

    private static final Region REGION = Region.US_EAST_1;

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
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(780000000000L, 789999999999L));
    private final String user = uniqueName("backup-");
    private BackupClient root;
    private BackupClient caller;
    private KmsClient kms;

    @BeforeEach
    void open() {
        root = AwsTestClients.create(BackupClient.builder(), account, REGION);
        kms = AwsTestClients.create(KmsClient.builder(), account, REGION);
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user);
        caller = AwsTestClients.create(BackupClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), REGION);
    }

    @AfterEach
    void close() {
        root.close();
        caller.close();
        kms.close();
    }

    // Catches: a permission of the guide's not asked for, one asked for with another kms:ViaService, or a vault that a
    // refused request leaves.
    @ParameterizedTest
    @EnumSource
    void aVaultUnderAKeyNeedsThePermissionsTheGuideListsOnIt(Request request) {
        String key = key();
        for (String missing : request.needed) {
            allow(statement("Allow", request.needed.stream().filter(action -> !action.equals(missing)).toList(), key));
            assertRefused(request, key, missing);
        }
        String all = statement("Allow", request.needed, key);
        allow(all, unlessThrough("backup.us-west-2.amazonaws.com"));
        assertRefused(request, key, "another ViaService");

        allow(all, unlessThrough("backup.us-east-1.amazonaws.com"));
        request.send(caller, "vault", "alias/vaults");
        assertEquals(List.of(key), keys());
        assertEquals(key, root.describeBackupVault(vault -> vault.backupVaultName("vault")).encryptionKeyArn());
    }

    // Catches: the grant refused to a caller who has it with the condition of AWS's managed policy and the guide's
    // example key policy, or given to one whose policy names another service's encryption context.
    @ParameterizedTest
    @EnumSource
    void theGrantHasTheKeyOfTheEncryptionContextAwssPoliciesName(Request request) {
        String key = key();
        String others = statement("Allow", request.needed.subList(1, request.needed.size()), key);
        allow(others, grantWith("StringEquals", "kms:EncryptionContextKeys", "aws:ebs:id"));
        assertRefused(request, key, "another key of the context");
        allow(others, grantWith("StringLike", "kms:EncryptionContext:aws:backup:backup-vault", "*"));
        assertRefused(request, key, "what the context holds");

        allow(others, grantWith("StringEquals", "kms:EncryptionContextKeys", "aws:backup:backup-vault"));
        request.send(caller, "vault", key);
        assertEquals(List.of(key), keys());
    }

    // Catches: a permission AWS's managed policy gives a vault's creator refused, or the kms:Decrypt it lacks not
    // asked.
    @Test
    void awsBackupFullAccessCreatesAVaultUnderAKeyWithDecryptBesideIt() {
        String key = key();
        allow();
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), account, REGION)) {
            iam.attachUserPolicy(attach -> attach.userName(user)
                    .policyArn("arn:aws:iam::aws:policy/AWSBackupFullAccess"));
        }
        assertRefused(Request.VAULT, key, "kms:Decrypt");
        Request.AIR_GAPPED_VAULT.send(caller, "air-gapped", key);
        allow(statement("Allow", "kms:Decrypt", key));
        Request.VAULT.send(caller, "vault", key);
        assertEquals(List.of(key, key), keys());
    }

    // Catches: a vault made by who may not use AWS Backup's storage, or that asked for a logically air-gapped one, of
    // which the guide doesn't say it.
    @Test
    void aVaultNeedsTheActionOfItsStorageWhateverItsKey() {
        String key = key();
        policy(statement("Allow", List.of("backup:*", "kms:*"), "*"));
        for (String named : new String[]{null, key}) {
            BackupException refused = assertThrows(BackupException.class,
                    () -> Request.VAULT.send(caller, "vault", named));
            assertEquals(List.of("AccessDeniedException", 403),
                    List.of(refused.awsErrorDetails().errorCode(), refused.statusCode()));
            assertThat(refused.awsErrorDetails().errorMessage(), containsString("backup-storage:MountCapsule"));
        }
        assertEquals(List.of(), root.listBackupVaults().backupVaultList());
        Request.AIR_GAPPED_VAULT.send(caller, "air-gapped", key);

        policy(statement("Allow", List.of("backup:CreateBackupVault", "backup-storage:MountCapsule"), "*"));
        Request.VAULT.send(caller, "vault", null);
        assertEquals(2, keys().size());
    }

    // Catches: a condition on what the guide doesn't say of the requests taken as met.
    @ParameterizedTest
    @EnumSource
    void aConditionOnWhatNoPageSaysOfTheGrantRefuses(Request request) {
        String key = key();
        allow(statement("Allow", request.needed.subList(1, request.needed.size()), key), """
                {"Effect":"Allow","Action":"kms:CreateGrant","Resource":"*",
                 "Condition":{"StringLike":{"kms:GranteePrincipal":"*"}}}""");
        assertRefused(request, key, "a grant for some principal");
    }

    // Catches: a permission asked for on the AWS managed key of AWS Backup, a vault that doesn't report that key, or
    // one asked for a logically air-gapped vault whose request names no key.
    @Test
    void theAwsManagedKeyNeedsNoPermission() {
        allow();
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
        allow(statement("Allow", "kms:*", "*"));
        String disabled = key();
        kms.disableKey(disable -> disable.keyId(disabled));
        assertInvalid(request, disabled, disabled + " is disabled.");
        String asymmetric = kms.createKey(create -> create.keyUsage(KeyUsageType.ENCRYPT_DECRYPT)
                .keySpec(KeySpec.RSA_2048)).keyMetadata().arn();
        assertInvalid(request, asymmetric, "CustomerMasterKeySpec of type RSA_2048 is not supported. "
                + "Please use type of SYMMETRIC_DEFAULT.");
        assertInvalid(request, "alias/none", "");
        try (KmsClient west = AwsTestClients.create(KmsClient.builder(), account, Region.US_WEST_2)) {
            assertInvalid(request, west.createKey().keyMetadata().arn(), "");
        }
        assertEquals(List.of(), root.listBackupVaults().backupVaultList());
    }

    private void assertInvalid(Request request, String key, String reason) {
        BackupException refused = assertThrows(BackupException.class, () -> request.send(caller, "vault", key), key);
        assertEquals(List.of("InvalidParameterValueException", 400),
                List.of(refused.awsErrorDetails().errorCode(), refused.statusCode()), key);
        assertThat(refused.awsErrorDetails().errorMessage(),
                startsWith("Invalid Key provided by the user. " + reason));
    }

    private void assertRefused(Request request, String key, String why) {
        BackupException refused = assertThrows(BackupException.class, () -> request.send(caller, "vault", key), why);
        assertEquals(List.of("AccessDeniedException", 403, "Insufficient privileges to perform this action."),
                List.of(refused.awsErrorDetails().errorCode(), refused.statusCode(),
                        refused.awsErrorDetails().errorMessage()), why);
        assertEquals(List.of(), root.listBackupVaults().backupVaultList(), why);
    }

    /** The keys of the account's vaults that have one. */
    private List<String> keys() {
        return root.listBackupVaults().backupVaultList().stream().map(BackupVaultListMember::encryptionKeyArn)
                .filter(key -> key != null).toList();
    }

    /** A new key of the account, under the alias {@code alias/vaults}. */
    private String key() {
        return EnforcementFixtures.createKmsKeyNamed(RestAssured.port, auth(account, "kms"), "alias/vaults");
    }

    /** The statement of AWS's policies on the grant, with {@code operator} on {@code conditionKey} for its context. */
    private static String grantWith(String operator, String conditionKey, String value) {
        return """
                {"Effect":"Allow","Action":"kms:CreateGrant","Resource":"*","Condition":{
                 "ForAnyValue:%s":{"%s":"%s"},"Bool":{"kms:GrantIsForAWSResource":true},
                 "StringLike":{"kms:ViaService":"backup.*.amazonaws.com"}}}""".formatted(operator, conditionKey, value);
    }

    private static String unlessThrough(String service) {
        return """
                {"Effect":"Deny","Action":"kms:*","Resource":"*",
                 "Condition":{"StringNotEquals":{"kms:ViaService":"%s"}}}""".formatted(service);
    }

    /** Gives the calling user AWS Backup's own permissions and {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        String own = statement("Allow", List.of("backup:*", "backup-storage:*"), "*");
        policy(statements.length == 0 ? own : own + "," + String.join(",", statements));
    }

    private void policy(String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "backup",
                policyOf(statements));
    }
}
