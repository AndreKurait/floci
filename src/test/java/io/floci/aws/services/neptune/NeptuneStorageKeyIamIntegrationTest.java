package io.floci.aws.services.neptune;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.KeyCaller;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.neptune.NeptuneClient;
import software.amazon.awssdk.services.neptune.model.DBCluster;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.KeyCaller.unless;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * With IAM enforcement on, who makes a Neptune DB cluster under a customer managed key, one the request names or its
 * snapshot's, needs the permissions the Neptune user guide lists on that key
 * (https://docs.aws.amazon.com/neptune/latest/userguide/encrypt.html#encrypt-key-permissions), and a request refused
 * for them makes nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class NeptuneStorageKeyIamIntegrationTest {

    private static final List<String> NEEDED = List.of("kms:Encrypt", "kms:Decrypt", "kms:GenerateDataKey",
            "kms:ReEncryptTo", "kms:GenerateDataKeyWithoutPlaintext", "kms:CreateGrant", "kms:ReEncryptFrom",
            "kms:DescribeKey");

    /** The requests that make the cluster {@code made} under a key. */
    enum Request {
        CREATE {
            @Override
            DBCluster send(NeptuneClient neptune, String key) {
                return neptune.createDBCluster(request -> request.dbClusterIdentifier("made").engine("neptune")
                        .storageEncrypted(true).kmsKeyId(key)).dbCluster();
            }
        },
        /** Of a snapshot that has the key. */
        RESTORE {
            @Override
            DBCluster send(NeptuneClient neptune, String key) {
                return neptune.restoreDBClusterFromSnapshot(request -> request.dbClusterIdentifier("made")
                        .engine("neptune").snapshotIdentifier("encrypted")).dbCluster();
            }
        },
        /** Of a snapshot that is not encrypted. */
        RESTORE_ENCRYPTED {
            @Override
            DBCluster send(NeptuneClient neptune, String key) {
                return neptune.restoreDBClusterFromSnapshot(request -> request.dbClusterIdentifier("made")
                        .engine("neptune").snapshotIdentifier("plain").kmsKeyId(key)).dbCluster();
            }
        };

        abstract DBCluster send(NeptuneClient neptune, String key);
    }

    @RegisterExtension
    final KeyCaller user = new KeyCaller("rds:*");

    private NeptuneClient root;
    private NeptuneClient caller;
    private KmsClient kms;
    private String key;

    @BeforeEach
    void open() {
        root = user.admin(NeptuneClient.builder());
        kms = user.admin(KmsClient.builder());
        caller = user.client(NeptuneClient.builder());
        key = user.key();
        root.createDBCluster(request -> request.dbClusterIdentifier("encrypted").engine("neptune")
                .storageEncrypted(true).kmsKeyId(key));
        root.createDBCluster(request -> request.dbClusterIdentifier("plain").engine("neptune"));
        for (String source : List.of("encrypted", "plain")) {
            root.createDBClusterSnapshot(request -> request.dbClusterIdentifier(source)
                    .dbClusterSnapshotIdentifier(source));
        }
    }

    @AfterEach
    void close() {
        root.describeDBClusters().dbClusters().forEach(cluster -> root.deleteDBCluster(request -> request
                .dbClusterIdentifier(cluster.dbClusterIdentifier()).skipFinalSnapshot(true)));
        root.describeDBClusterSnapshots().dbClusterSnapshots().forEach(snapshot -> root.deleteDBClusterSnapshot(
                request -> request.dbClusterSnapshotIdentifier(snapshot.dbClusterSnapshotIdentifier())));
    }

    // Catches: a permission the guide lists that is not asked for, or a restore that asks for none on the key it takes
    // from its snapshot, or that names a key and leaves the cluster unencrypted.
    @ParameterizedTest
    @EnumSource
    void aClusterUnderAKeyNeedsEveryPermissionTheGuideLists(Request request) {
        user.allow();
        refused(request);
        for (String missing : NEEDED) {
            user.allow(statement("Allow", NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key));
            refused(request);
        }
        user.allow(statement("Allow", NEEDED, key));
        assertMade(key, request.send(caller, key));
    }

    // Catches: the key policy the guide gives as its example refused, or its part on the service not read.
    @Test
    void theKeyPolicyOfTheGuideLetsItsPrincipalIn() {
        user.allow();
        guidesPolicy("rds.us-west-2.amazonaws.com");
        refused(Request.CREATE);
        guidesPolicy("rds.us-east-1.amazonaws.com");
        assertMade(key, Request.CREATE.send(caller, key));
    }

    // Catches: a condition on what the guide doesn't say of a request taken as met, or as not there.
    @Test
    void aConditionOnWhatNoPageSaysOfTheRequestsRefuses() {
        String all = statement("Allow", NEEDED, key);
        for (String condition : List.of("\"kms:EncryptionContext:any\":\"x\"", "\"kms:EncryptionAlgorithm\":\"x\"")) {
            user.allow(all, """
                    {"Effect":"Deny","Action":"kms:Encrypt","Resource":"*","Condition":{"StringEquals":{%s}}}"""
                    .formatted(condition));
            refused(Request.CREATE);
        }
        user.allow(all, unless("kms:ViaService", "rds.us-east-1.amazonaws.com"));
        assertMade(key, Request.CREATE.send(caller, key));
    }

    // Catches: a permission asked for on the AWS managed key of RDS, Neptune's default, or a cluster that keeps the
    // name its request gives the key.
    @Test
    void theAwsManagedKeyNeedsNoPermission() {
        user.allow();
        String managed = kms.describeKey(request -> request.keyId("alias/aws/rds")).keyMetadata().arn();
        assertMade(managed, Request.CREATE.send(caller, "alias/aws/rds"));
    }

    private void assertMade(String key, DBCluster made) {
        assertEquals(List.of("made", true, key),
                List.of(made.dbClusterIdentifier(), made.storageEncrypted(), made.kmsKeyId()));
    }

    private void refused(Request request) {
        AwsSdkErrors.assertAwsError("KMSKeyNotAccessibleFault", 400, "The specified KMS key [" + key + "] does not "
                + "exist, is not enabled or you do not have permissions to access it.",
                () -> request.send(caller, key));
        assertEquals(List.of("encrypted", "plain"), root.describeDBClusters().dbClusters().stream()
                .map(DBCluster::dbClusterIdentifier).sorted().toList());
    }

    /** Gives the key the guide's example of a key policy, for the calling user and the service at {@code endpoint}. */
    private void guidesPolicy(String endpoint) {
        user.setKeyPolicy(key, """
                {"Effect":"Allow","Principal":{"AWS":"%1$s"},"Action":["%2$s"],"Resource":"*",
                 "Condition":{"StringEquals":{"kms:ViaService":"%3$s"}}},
                {"Effect":"Deny","Principal":{"AWS":"%1$s"},"Action":["kms:*"],"Resource":"*",
                 "Condition":{"StringNotEquals":{"kms:ViaService":"%3$s"}}}"""
                .formatted(user.userArn(), String.join("\",\"", NEEDED), endpoint));
    }
}
