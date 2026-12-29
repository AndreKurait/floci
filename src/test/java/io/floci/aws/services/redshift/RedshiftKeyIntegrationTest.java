package io.floci.aws.services.redshift;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.redshift.model.SnapshotCopyGrant;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which keys Amazon Redshift takes whoever asks. AWS's answers to a cluster and to a snapshot copy grant that name a
 * key AWS KMS does not hold are recorded, by a request and by a stack
 * (https://github.com/aws/aws-emulator-evaluation-suite).
 */
@QuarkusTest
class RedshiftKeyIntegrationTest extends RedshiftKeyTestSupport {

    private static final String MISSING = "00000000-0000-0000-0000-000000000000";

    // Catches: a cluster or a grant made under a key that is not there.
    @Test
    void aKeyThatIsNotThereIsRefusedForAClusterAndAGrant() {
        assertRefusal("InvalidParameterValue", "Unable to create encrypted cluster. The key '" + MISSING
                + "' is inaccessible.", refusal(Request.CREATE_CLUSTER, root, MISSING));
        assertNull(keyOf(Request.CREATE_CLUSTER));

        String arn = "arn:aws:kms:us-east-1:" + account + ":key/" + MISSING;
        for (String key : List.of(arn, asymmetricKey())) {
            assertRefusal("InvalidParameterValue", "Unable to create snapshot copy grant. The KMS key '" + key
                    + "' does not exist or is inaccessible.",
                    assertThrows(AwsServiceException.class, () -> grant(key)));
        }
        assertEquals(List.of(), grants());
        String key = key(Region.US_EAST_1);
        grant(key);
        assertEquals(List.of(key), grants().stream().map(SnapshotCopyGrant::kmsKeyId).toList());
    }

    // Catches: a stack that makes either under a key that is not there.
    @Test
    void aStackIsRefusedAKeyThatIsNotThere() {
        String template = """
                {"Resources": {"Made": {"Type": "AWS::Redshift::%s", "Properties": {%s, "KmsKeyId": "%s"}}}}""";
        String cluster = """
                "ClusterIdentifier": "%s", "NodeType": "ra3.large", "DBName": "dev", "ClusterType": "single-node",
                "MasterUsername": "admin", "MasterUserPassword": "Original123", "Encrypted": true""".formatted(name);
        assertRolledBack(template.formatted("Cluster", cluster, MISSING),
                "Unable to create encrypted cluster. The key '" + MISSING + "' is inaccessible.");
        assertRolledBack(template.formatted("SnapshotCopyGrant", "\"SnapshotCopyGrantName\": \"" + name + "\"",
                MISSING), "Unable to create snapshot copy grant. The KMS key '" + MISSING
                + "' does not exist or is inaccessible.");
        assertNull(keyOf(Request.CREATE_CLUSTER));
        assertEquals(List.of(), grants());
    }

    // Catches: a key that encrypts nothing symmetrically taken, or one refused that no AWS source says is.
    @ParameterizedTest
    @EnumSource
    void anAsymmetricKeyIsRefusedAndOneNoSourceSpeaksOfIsTaken(Request request) {
        prepare(request);
        String asymmetric = asymmetricKey();
        AwsServiceException refused = refusal(request, root, asymmetric);
        assertEquals(request.unusable(), refused.awsErrorDetails().errorCode());
        assertTrue(refused.awsErrorDetails().errorMessage().endsWith("The key '" + asymmetric + "' is inaccessible."),
                refused.getMessage());
        assertNull(keyOf(request));

        String taken = request == Request.CREATE_CLUSTER ? disabledKey() : MISSING;
        send(request, root, taken);
        assertEquals(taken, keyOf(request));
    }

    private void grant(String key) {
        root.redshift().createSnapshotCopyGrant(create -> create.snapshotCopyGrantName(name).kmsKeyId(key));
    }

    private List<SnapshotCopyGrant> grants() {
        return root.redshift().describeSnapshotCopyGrants(all -> { }).snapshotCopyGrants();
    }

    private void assertRolledBack(String template, String reason) {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), account,
                Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, name, template, "ROLLBACK_COMPLETE");
            String failed = CfnStackWaits.failedResourceReason(name, auth(account, "cloudformation"));
            assertTrue(failed.contains(reason), failed);
            CfnStackWaits.deleteStack(cfn, name);
        }
    }
}
