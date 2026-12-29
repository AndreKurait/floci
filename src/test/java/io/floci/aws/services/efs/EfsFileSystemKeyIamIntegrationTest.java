package io.floci.aws.services.efs;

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
import software.amazon.awssdk.services.efs.EfsClient;
import software.amazon.awssdk.services.efs.model.DestinationToCreate;
import software.amazon.awssdk.services.efs.model.FileSystemDescription;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.Objects;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.KeyCaller.onlyWith;
import static io.floci.aws.testing.KeyCaller.unless;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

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
    final KeyCaller user = new KeyCaller("elasticfilesystem:*");

    private EfsClient root;
    private EfsClient caller;
    private String source;

    @BeforeEach
    void open() {
        root = user.admin(EfsClient.builder());
        caller = user.client(EfsClient.builder());
        source = root.createFileSystem(request -> request.encrypted(false)).fileSystemId();
    }

    // Catches: a permission EFS's requests need that is not asked for, one asked for in the wrong Region, or a file
    // system or a replication that a refused request leaves.
    @ParameterizedTest
    @EnumSource
    void aFileSystemUnderAKeyNeedsThePermissionsOfItsRequests(Request request) {
        String key = user.key(request.region, "alias/files");
        for (String missing : NEEDED) {
            user.allow(statement("Allow", NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key));
            assertRefused(request, key, missing);
        }
        String all = statement("Allow", NEEDED, key);
        user.allow(all, unless("kms:ViaService", "elasticfilesystem.us-west-2.amazonaws.com"));
        assertRefused(request, key, NEEDED.getFirst());

        user.allow(all, unless("kms:ViaService", "elasticfilesystem." + request.region + ".amazonaws.com"));
        request.send(caller, source, "alias/files");
        assertEquals(List.of(key), keys(request.region));
    }

    // Catches: the encryption context the user guide gives not read, or another key's value taken for it.
    @Test
    void aPolicyMayNameTheFileSystemOfTheEncryptionContext() {
        String key = user.key(Region.US_EAST_1);
        String context = "kms:EncryptionContext:aws:elasticfilesystem:filesystem:id";
        String others = statement("Allow", List.of("kms:DescribeKey", "kms:CreateGrant"), key);
        user.allow(others, onlyWith("kms:GenerateDataKeyWithoutPlaintext", context, "arn:*"));
        assertRefused(Request.CREATE, key, "kms:GenerateDataKeyWithoutPlaintext");
        user.allow(others, onlyWith("kms:GenerateDataKeyWithoutPlaintext", context, "fs-*"));
        Request.CREATE.send(caller, source, key);
        assertEquals(List.of(key), keys(Region.US_EAST_1));
    }

    // Catches: a condition on what the guide doesn't say of the grant taken as met.
    @Test
    void aConditionOnWhatNoPageSaysOfTheGrantRefuses() {
        String key = user.key(Region.US_EAST_1);
        user.allow(statement("Allow", NEEDED.subList(0, 2), key),
                onlyWith("kms:CreateGrant", "kms:GranteePrincipal", "*"));
        assertRefused(Request.CREATE, key, "kms:CreateGrant");
    }

    // Catches: a permission asked for on the AWS managed key of EFS, or for a file system whose request names no key.
    @Test
    void theAwsManagedKeyAndAFileSystemWithoutAKeyNeedNoPermission() {
        user.allow();
        caller.createFileSystem(request -> request.encrypted(true));
        assertEquals(List.of(), keys(Region.US_EAST_1));
        Request.CREATE.send(caller, source, "alias/aws/elasticfilesystem");
        assertEquals(List.of(user.admin(KmsClient.builder())
                .describeKey(request -> request.keyId("alias/aws/elasticfilesystem")).keyMetadata().arn()),
                keys(Region.US_EAST_1));
    }

    // Catches: a file system under a key that isn't there, is disabled, is asymmetric or is one of another Region.
    @ParameterizedTest
    @EnumSource
    void aKeyThatCannotEncryptAFileSystemIsRefused(Request request) {
        user.allow(statement("Allow", "kms:*", "*"));
        for (String key : user.unusableKeys(request.region)) {
            AwsSdkErrors.assertAwsError("BadRequest", 400, () -> request.send(caller, source, key));
        }
        assertNothingMade(request);
    }

    private void assertRefused(Request request, String key, String action) {
        assertThat(AwsSdkErrors.assertAwsError("AccessDeniedException", 403, () -> request.send(caller, source, key))
                .awsErrorDetails().errorMessage(), containsString(user.refusal(action, key)));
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
        return user.admin(EfsClient.builder(), region).describeFileSystems().fileSystems().stream()
                .map(FileSystemDescription::kmsKeyId).filter(Objects::nonNull).toList();
    }

}
