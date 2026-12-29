package io.floci.aws.services.efs;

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
import software.amazon.awssdk.services.efs.EfsClient;
import software.amazon.awssdk.services.efs.model.DestinationToCreate;
import software.amazon.awssdk.services.efs.model.EfsException;
import software.amazon.awssdk.services.efs.model.FileSystemDescription;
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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Amazon EFS makes its AWS KMS requests for a new file system, or the new destination of a replication, "using the
 * caller's credentials" (https://docs.aws.amazon.com/efs/latest/ug/encryption-at-rest.html). With IAM enforcement on,
 * the caller needs the permissions for them on the customer managed key the request names, and a request refused for
 * them makes nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class EfsFileSystemKeyIamIntegrationTest {

    private static final List<String> NEEDED =
            List.of("kms:DescribeKey", "kms:GenerateDataKeyWithoutPlaintext", "kms:CreateGrant");

    /** The requests that make a file system under a key, and the Region they make it in. */
    enum Request {
        CREATE(Region.US_EAST_1) {
            @Override
            void send(EfsClient efs, String source, String key) {
                efs.createFileSystem(request -> request.encrypted(true).kmsKeyId(key));
            }
        },
        REPLICATE(Region.EU_WEST_1) {
            @Override
            void send(EfsClient efs, String source, String key) {
                efs.createReplicationConfiguration(request -> request.sourceFileSystemId(source).destinations(
                        DestinationToCreate.builder().region("eu-west-1").kmsKeyId(key).build()));
            }
        };

        final Region region;

        Request(Region region) {
            this.region = region;
        }

        abstract void send(EfsClient efs, String source, String key);
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(770000000000L, 779999999999L));
    private final String user = uniqueName("efs-");
    private EfsClient root;
    private EfsClient caller;
    private String source;

    @BeforeEach
    void open() {
        root = AwsTestClients.create(EfsClient.builder(), account, Region.US_EAST_1);
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user);
        caller = AwsTestClients.create(EfsClient.builder(), credentials.accessKeyId(), credentials.secretAccessKey(),
                Region.US_EAST_1);
        source = root.createFileSystem(request -> request.encrypted(false)).fileSystemId();
    }

    @AfterEach
    void close() {
        root.close();
        caller.close();
    }

    // Catches: a permission EFS's requests need that is not asked for, one asked for in the wrong Region, or a file
    // system or a replication that a refused request leaves.
    @ParameterizedTest
    @EnumSource
    void aFileSystemUnderAKeyNeedsThePermissionsOfItsRequests(Request request) {
        String key = key(request.region);
        for (String missing : NEEDED) {
            allow(statement("Allow", NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key));
            assertRefused(request, key, missing);
        }
        String all = statement("Allow", NEEDED, key);
        allow(all, unless("kms:ViaService", "elasticfilesystem.us-west-2.amazonaws.com"));
        assertRefused(request, key, NEEDED.getFirst());

        allow(all, unless("kms:ViaService", "elasticfilesystem." + request.region + ".amazonaws.com"));
        request.send(caller, source, "alias/files");
        assertEquals(List.of(key), keys(request.region));
    }

    // Catches: the encryption context the user guide gives not read, or another key's value taken for it.
    @Test
    void aPolicyMayNameTheFileSystemOfTheEncryptionContext() {
        String key = key(Region.US_EAST_1);
        String context = "kms:EncryptionContext:aws:elasticfilesystem:filesystem:id";
        String others = statement("Allow", List.of("kms:DescribeKey", "kms:CreateGrant"), key);
        allow(others, onlyWith("kms:GenerateDataKeyWithoutPlaintext", context, "arn:*"));
        assertRefused(Request.CREATE, key, "kms:GenerateDataKeyWithoutPlaintext");
        allow(others, onlyWith("kms:GenerateDataKeyWithoutPlaintext", context, "fs-*"));
        Request.CREATE.send(caller, source, key);
        assertEquals(List.of(key), keys(Region.US_EAST_1));
    }

    // Catches: a condition on what the guide doesn't say of the grant taken as met.
    @Test
    void aConditionOnWhatNoPageSaysOfTheGrantRefuses() {
        String key = key(Region.US_EAST_1);
        allow(statement("Allow", NEEDED.subList(0, 2), key), onlyWith("kms:CreateGrant", "kms:GranteePrincipal", "*"));
        assertRefused(Request.CREATE, key, "kms:CreateGrant");
    }

    // Catches: a permission asked for on the AWS managed key of EFS, or for a file system whose request names no key.
    @Test
    void theAwsManagedKeyAndAFileSystemWithoutAKeyNeedNoPermission() {
        allow();
        caller.createFileSystem(request -> request.encrypted(true));
        assertEquals(List.of(), keys(Region.US_EAST_1));
        Request.CREATE.send(caller, source, "alias/aws/elasticfilesystem");
        try (KmsClient kms = kms(Region.US_EAST_1)) {
            assertEquals(List.of(kms.describeKey(request -> request.keyId("alias/aws/elasticfilesystem")).keyMetadata()
                    .arn()), keys(Region.US_EAST_1));
        }
    }

    // Catches: a file system under a key that isn't there, is disabled, is asymmetric or is one of another Region.
    @ParameterizedTest
    @EnumSource
    void aKeyThatCannotEncryptAFileSystemIsRefused(Request request) {
        String elsewhere = key(Region.US_WEST_2);
        try (KmsClient kms = kms(request.region)) {
            String disabled = key(request.region);
            kms.disableKey(disable -> disable.keyId(disabled));
            String asymmetric = kms.createKey(create -> create.keyUsage(KeyUsageType.ENCRYPT_DECRYPT)
                    .keySpec(KeySpec.RSA_2048)).keyMetadata().arn();
            allow(statement("Allow", "kms:*", "*"));
            for (String key : List.of("alias/none", disabled, asymmetric, elsewhere)) {
                EfsException refused = assertThrows(EfsException.class, () -> request.send(caller, source, key), key);
                assertEquals(List.of("BadRequest", 400),
                        List.of(refused.awsErrorDetails().errorCode(), refused.statusCode()), key);
            }
        }
        assertNothingMade(request);
    }

    private void assertRefused(Request request, String key, String action) {
        EfsException refused = assertThrows(EfsException.class, () -> request.send(caller, source, key), action);
        assertEquals(List.of("AccessDeniedException", 403),
                List.of(refused.awsErrorDetails().errorCode(), refused.statusCode()), action);
        assertThat(refused.awsErrorDetails().errorMessage(),
                containsString("user/" + user + " is not authorized to perform: " + action + " on resource: " + key));
        assertNothingMade(request);
    }

    private void assertNothingMade(Request request) {
        assertEquals(List.of(), keys(request.region));
        assertEquals(List.of(source), root.describeFileSystems().fileSystems().stream()
                .map(FileSystemDescription::fileSystemId).toList());
        assertEquals(List.of(), root.describeReplicationConfigurations(all -> { }).replications());
    }

    /** The keys of the account's file systems that have one. */
    private List<String> keys(Region region) {
        try (EfsClient efs = AwsTestClients.create(EfsClient.builder(), account, region)) {
            return efs.describeFileSystems().fileSystems().stream().map(FileSystemDescription::kmsKeyId)
                    .filter(key -> key != null).toList();
        }
    }

    /** A new key of the account, under the alias {@code alias/files}. */
    private String key(Region region) {
        try (KmsClient kms = kms(region)) {
            String key = kms.createKey().keyMetadata().arn();
            kms.createAlias(request -> request.aliasName("alias/files").targetKeyId(key));
            return key;
        }
    }

    private KmsClient kms(Region region) {
        return AwsTestClients.create(KmsClient.builder(), account, region);
    }

    private static String unless(String conditionKey, String value) {
        return """
                {"Effect":"Deny","Action":"kms:*","Resource":"*","Condition":{"StringNotEquals":{"%s":"%s"}}}"""
                .formatted(conditionKey, value);
    }

    private static String onlyWith(String action, String conditionKey, String value) {
        return """
                {"Effect":"Allow","Action":"%s","Resource":"*","Condition":{"StringLike":{"%s":"%s"}}}"""
                .formatted(action, conditionKey, value);
    }

    /** Gives the calling user EFS's own permissions and {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        String own = statement("Allow", "elasticfilesystem:*", "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "efs",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }
}
