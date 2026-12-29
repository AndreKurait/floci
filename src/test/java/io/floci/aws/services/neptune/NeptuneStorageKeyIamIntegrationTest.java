package io.floci.aws.services.neptune;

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
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.neptune.NeptuneClient;
import software.amazon.awssdk.services.neptune.model.DBCluster;
import software.amazon.awssdk.services.neptune.model.NeptuneException;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(760000000000L, 769999999999L));
    private final String user = uniqueName("neptune-");
    private NeptuneClient root;
    private NeptuneClient caller;
    private KmsClient kms;
    private String key;

    @BeforeEach
    void open() {
        root = AwsTestClients.create(NeptuneClient.builder(), account, Region.US_EAST_1);
        kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user);
        caller = AwsTestClients.create(NeptuneClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        key = kms.createKey().keyMetadata().arn();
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
        root.close();
        caller.close();
        kms.close();
    }

    // Catches: a permission the guide lists that is not asked for, or a restore that asks for none on the key it takes
    // from its snapshot, or that names a key and leaves the cluster unencrypted.
    @ParameterizedTest
    @EnumSource
    void aClusterUnderAKeyNeedsEveryPermissionTheGuideLists(Request request) {
        allow();
        refused(request);
        for (String missing : NEEDED) {
            allow(statement("Allow", NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key));
            refused(request);
        }
        allow(statement("Allow", NEEDED, key));
        assertMade(key, request.send(caller, key));
    }

    // Catches: the key policy the guide gives as its example refused, or its part on the service not read.
    @Test
    void theKeyPolicyOfTheGuideLetsItsPrincipalIn() {
        allow();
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
            allow(all, """
                    {"Effect":"Deny","Action":"kms:Encrypt","Resource":"*","Condition":{"StringEquals":{%s}}}"""
                    .formatted(condition));
            refused(Request.CREATE);
        }
        allow(all, """
                {"Effect":"Deny","Action":"kms:Encrypt","Resource":"*","Condition":{"StringNotEquals":
                 {"kms:ViaService":"rds.us-east-1.amazonaws.com"}}}""");
        assertMade(key, Request.CREATE.send(caller, key));
    }

    // Catches: a permission asked for on the AWS managed key of RDS, Neptune's default, or a cluster that keeps the
    // name its request gives the key.
    @Test
    void theAwsManagedKeyNeedsNoPermission() {
        allow();
        String managed = kms.describeKey(request -> request.keyId("alias/aws/rds")).keyMetadata().arn();
        assertMade(managed, Request.CREATE.send(caller, "alias/aws/rds"));
    }

    private void assertMade(String key, DBCluster made) {
        assertEquals(List.of("made", true, key),
                List.of(made.dbClusterIdentifier(), made.storageEncrypted(), made.kmsKeyId()));
    }

    private void refused(Request request) {
        NeptuneException refused = assertThrows(NeptuneException.class, () -> request.send(caller, key));
        assertEquals(List.of("KMSKeyNotAccessibleFault", 400, "The specified KMS key [" + key + "] does not exist, is "
                        + "not enabled or you do not have permissions to access it."),
                List.of(refused.awsErrorDetails().errorCode(), refused.statusCode(),
                        refused.awsErrorDetails().errorMessage()));
        assertEquals(List.of("encrypted", "plain"), root.describeDBClusters().dbClusters().stream()
                .map(DBCluster::dbClusterIdentifier).sorted().toList());
    }

    /** Gives the calling user Neptune's own permissions and {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        String own = statement("Allow", "rds:*", "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "neptune",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }

    /** Gives the key the guide's example of a key policy, for the calling user and the service at {@code endpoint}. */
    private void guidesPolicy(String endpoint) {
        String principal = "\"Principal\":{\"AWS\":\"arn:aws:iam::" + account + ":user/" + user + "\"}";
        kms.putKeyPolicy(request -> request.keyId(key).policy("""
                {"Version":"2012-10-17","Id":"key-consolepolicy-3","Statement":[
                 {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"},
                 {"Effect":"Allow",%s,"Action":["%s"],"Resource":"*",
                  "Condition":{"StringEquals":{"kms:ViaService":"%s"}}},
                 {"Effect":"Deny",%s,"Action":["kms:*"],"Resource":"*",
                  "Condition":{"StringNotEquals":{"kms:ViaService":"%s"}}}]}"""
                .formatted(account, principal, String.join("\",\"", NEEDED), endpoint, principal, endpoint)));
    }
}
