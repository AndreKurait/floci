package io.floci.aws.services.ecr;

import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EcrRegistryMocks;
import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.EcrException;
import software.amazon.awssdk.services.ecr.model.EncryptionType;
import software.amazon.awssdk.services.ecr.model.KmsException;
import software.amazon.awssdk.services.ecr.model.Repository;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GrantConstraints;
import software.amazon.awssdk.services.kms.model.GrantListEntry;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A repository's AWS KMS key, whoever asks: the grants ECR holds on it, and the keys it refuses. */
@QuarkusTest
class EcrRepositoryKeyIntegrationTest {

    private static final Region REGION = Region.US_EAST_1;
    private static final String NAME = "keyed";

    @InjectMock
    EcrRegistryManager registry;

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(770000000000L, 779999999999L));
    private EcrClient ecr;
    private KmsClient kms;

    @BeforeEach
    void open() {
        EcrRegistryMocks.namesRepositories(registry);
        ecr = AwsTestClients.create(EcrClient.builder(), account, REGION);
        kms = AwsTestClients.create(KmsClient.builder(), account, REGION);
    }

    @AfterEach
    void close() {
        ecr.close();
        kms.close();
    }

    // Catches: a repository whose key holds no grants, ones for more than the repository or ones that outlive it, and a
    // repository that follows an alias to another key.
    @Test
    void aRepositoryHoldsItsGrantsOnTheKeyItsAliasNamedUntilItIsDeleted() {
        String first = key();
        String second = key();
        String alias = "alias/" + EnforcementFixtures.uniqueName("repository");
        kms.createAlias(request -> request.aliasName(alias).targetKeyId(first));

        assertEquals(first, create(NAME, alias).encryptionConfiguration().kmsKey());
        List<GrantListEntry> grants = grants(first);
        assertEquals(2, grants.size(), String.valueOf(grants));
        String service = "ecr.us-east-1.amazonaws.com";
        for (GrantListEntry grant : grants) {
            assertEquals(List.of(service, service), List.of(grant.granteePrincipal(), grant.retiringPrincipal()));
            assertEquals(Set.of("Decrypt", "GenerateDataKey"), Set.copyOf(grant.operationsAsStrings()));
            assertEquals(GrantConstraints.builder().encryptionContextSubset(Map.of("aws:ecr:arn",
                    "arn:aws:ecr:us-east-1:" + account + ":repository/" + NAME)).build(), grant.constraints());
        }

        kms.updateAlias(request -> request.aliasName(alias).targetKeyId(second));
        assertEquals(second, create("other", alias).encryptionConfiguration().kmsKey());
        assertEquals(List.of(first, second), List.of(described(NAME), described("other")));
        assertEquals(List.of(2, 2), List.of(grants(first).size(), grants(second).size()));

        ecr.deleteRepository(request -> request.repositoryName(NAME));
        assertEquals(List.of(0, 2), List.of(grants(first).size(), grants(second).size()));
    }

    // Catches: a refused repository that keeps its name or a grant, and a key ECR could not encrypt with taken.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "RSA | InvalidKeyUsageException | You cannot generate a data key with an asymmetric CMK",
            "missing | NotFoundException | Key 'arn:aws:kms:us-east-1:%s:key/%s' does not exist",
            "another Region | NotFoundException | Invalid arn eu-west-1",
            "disabled | DisabledException | arn:aws:kms:us-east-1:%s:key/%s is disabled.",
            "deleted | KMSInvalidStateException | arn:aws:kms:us-east-1:%s:key/%s is pending deletion."})
    void aKeyThatCannotEncryptTheRepositoryIsRefused(String kind, String code, String message) {
        String usable = key();
        String key = switch (kind) {
            case "RSA" -> kms.createKey(request -> request.keySpec(KeySpec.RSA_2048)
                    .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn();
            case "missing" -> usable.substring(0, usable.lastIndexOf('/') + 1) + "11111111-2222-3333-4444-555555555555";
            case "another Region" -> usable.replace(":us-east-1:", ":eu-west-1:");
            default -> key();
        };
        if ("disabled".equals(kind)) {
            kms.disableKey(request -> request.keyId(key));
        } else if ("deleted".equals(kind)) {
            kms.scheduleKeyDeletion(request -> request.keyId(key).pendingWindowInDays(7));
        }

        KmsException refused = assertThrows(KmsException.class, () -> create(NAME, key));
        assertEquals(List.of("KmsException", 400, code), List.of(refused.awsErrorDetails().errorCode(),
                refused.statusCode(), refused.kmsError()));
        String text = message.formatted(account, key.substring(key.lastIndexOf('/') + 1));
        String said = refused.awsErrorDetails().errorMessage();
        assertTrue(Pattern.matches(Pattern.quote("The Amazon ECR action failed due to a KMS exception: " + text
                + " (Service: AWSKMS; Status Code: 400; Error Code: " + code + "; Request ID: ")
                + "[0-9a-f-]{36}; Proxy: null\\)", said), said);
        assertEquals(List.of(), ecr.describeRepositories().repositories());

        assertEquals(usable, create(NAME, usable.substring(usable.lastIndexOf('/') + 1)).encryptionConfiguration()
                .kmsKey());
    }

    // Catches: a repository under the AWS managed key that names none, and one ECR's own encryption keeps a key for.
    @Test
    void aRepositoryWithoutAKeyOfItsOwnReportsTheAwsManagedOneAndOneWithoutAwsKmsTakesNone() {
        String managed = kms.describeKey(request -> request.keyId("alias/aws/ecr")).keyMetadata().arn();
        assertEquals(managed, create(NAME, null).encryptionConfiguration().kmsKey());
        assertEquals(managed, described(NAME));
        ecr.deleteRepository(request -> request.repositoryName(NAME));

        String key = key();
        EcrException refused = assertThrows(EcrException.class, () -> ecr.createRepository(request -> request
                .repositoryName(NAME).encryptionConfiguration(encryption -> encryption
                        .encryptionType(EncryptionType.AES256).kmsKey(key))));
        assertEquals(List.of("InvalidParameterException", "Invalid parameter at 'encryptionConfiguration' failed to "
                        + "satisfy constraint: 'Invalid encryption configuration: Encryption key should not be set for "
                        + "AES256 encryption.'"),
                List.of(refused.awsErrorDetails().errorCode(), refused.awsErrorDetails().errorMessage()));
        Repository plain = ecr.createRepository(request -> request.repositoryName(NAME)).repository();
        assertEquals(EncryptionType.AES256, plain.encryptionConfiguration().encryptionType());
        assertEquals(0, grants(key).size());
    }

    private String key() {
        return kms.createKey().keyMetadata().arn();
    }

    private Repository create(String name, String key) {
        return ecr.createRepository(request -> request.repositoryName(name).encryptionConfiguration(encryption ->
                encryption.encryptionType(EncryptionType.KMS).kmsKey(key))).repository();
    }

    private String described(String name) {
        return ecr.describeRepositories(request -> request.repositoryNames(name)).repositories().getFirst()
                .encryptionConfiguration().kmsKey();
    }

    private List<GrantListEntry> grants(String key) {
        return kms.listGrants(request -> request.keyId(key)).grants();
    }
}
