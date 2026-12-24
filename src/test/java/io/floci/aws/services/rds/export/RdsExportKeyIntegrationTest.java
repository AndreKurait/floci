package io.floci.aws.services.rds.export;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.RdsException;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A snapshot export is started only with a key that exists, is enabled and that its caller may have RDS describe and be
 * granted, as the API reference asks of StartExportTask's KmsKeyId.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class RdsExportKeyIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final List<String> KEY_ACTIONS = List.of("kms:DescribeKey", "kms:CreateGrant");

    @Inject
    KmsService kms;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String id = uniqueName("export");
    private RdsClient root;
    private RdsClient caller;
    private String key;
    private String role;
    private String snapshot;

    @BeforeEach
    void setUp() {
        root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), id);
        caller = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        EnforcementFixtures.createBucket(cleanup, RestAssured.port, auth(ACCOUNT, "s3"), id);
        key = RequestScopes.callAs(ACCOUNT, REGION, () -> kms.createKey(id, REGION).getArn());
        role = EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/", id, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Principal":{"Service":"export.rds.amazonaws.com"},"Action":"sts:AssumeRole"}]}""",
                policyOf(statement("Allow", "s3:PutObject", "*")));
        root.createDBCluster(request -> request.dbClusterIdentifier(id).engine("aurora-postgresql")
                .masterUsername("dbadmin").masterUserPassword("the-first-password"));
        snapshot = root.createDBClusterSnapshot(request -> request.dbClusterIdentifier(id)
                .dbClusterSnapshotIdentifier(id)).dbClusterSnapshot().dbClusterSnapshotArn();
    }

    @AfterEach
    void tearDown() {
        root.deleteDBClusterSnapshot(request -> request.dbClusterSnapshotIdentifier(id));
        root.deleteDBCluster(request -> request.dbClusterIdentifier(id).skipFinalSnapshot(true));
        root.close();
        caller.close();
    }

    @Test
    void anExportIsStartedOnlyByACallerWhoMayGiveRdsItsKey() {
        for (String action : KEY_ACTIONS) {
            allow(statement("Allow", "kms:*", "*"), statement("Deny", action, key));
            assertKeyRefused(caller, key);
        }

        allow(KEY_ACTIONS.stream().map(action -> statement("Allow", action, key)).toArray(String[]::new));
        assertEquals(key, start(caller, key));
    }

    @Test
    void anExportIsStartedOnlyWithAnEnabledKey() {
        String keyId = key.substring(key.lastIndexOf('/') + 1);
        assertKeyRefused(root, "alias/" + id);
        RequestScopes.runAs(ACCOUNT, REGION, () -> kms.disableKey(keyId, REGION));
        assertKeyRefused(root, key);

        RequestScopes.runAs(ACCOUNT, REGION, () -> kms.enableKey(keyId, REGION));
        // The key is reported as the request names it.
        assertEquals(keyId, start(root, keyId));
    }

    @Test
    void anotherAccountsKeyNeedsItsPolicyAndTheCallersOwn() {
        String keyOfOther = RequestScopes.callAs(OTHER_ACCOUNT, REGION, () -> kms.createKey(id, REGION).getArn());
        allow(statement("Allow", "kms:*", "*"));
        assertKeyRefused(caller, keyOfOther);

        RequestScopes.runAs(OTHER_ACCOUNT, REGION, () -> kms.putKeyPolicy(keyOfOther, """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"},
                 {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},
                  "Action":["kms:DescribeKey","kms:CreateGrant"],"Resource":"*"}]}"""
                .formatted(OTHER_ACCOUNT, ACCOUNT), REGION));
        allow();
        assertKeyRefused(caller, keyOfOther);

        allow(KEY_ACTIONS.stream().map(action -> statement("Allow", action, keyOfOther)).toArray(String[]::new));
        assertEquals(keyOfOther, start(caller, keyOfOther));
    }

    private String start(RdsClient client, String kmsKeyId) {
        return client.startExportTask(request -> request.exportTaskIdentifier(id).sourceArn(snapshot).s3BucketName(id)
                .iamRoleArn(role).kmsKeyId(kmsKeyId)).kmsKeyId();
    }

    private void assertKeyRefused(RdsClient client, String kmsKeyId) {
        RdsException refused = assertThrows(RdsException.class, () -> start(client, kmsKeyId));
        assertEquals("KMSKeyNotAccessibleFault", refused.awsErrorDetails().errorCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(kmsKeyId), refused.getMessage());
        assertTrue(root.describeExportTasks(request -> request.sourceArn(snapshot)).exportTasks().isEmpty());
    }

    /** Gives the calling user RDS's own permissions, the export's role to pass and {@code statements}. */
    private void allow(String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), id, "rds",
                policyOf(Stream.concat(
                        Stream.of(statement("Allow", "rds:*", "*"), statement("Allow", "iam:PassRole", role)),
                        Stream.of(statements)).collect(Collectors.joining(","))));
    }
}
