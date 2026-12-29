package io.floci.aws.services.redshift;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshiftserverless.RedshiftServerlessClient;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.KeyCaller.onlyWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AWS's CloudFormation handlers of a Redshift cluster and of an integration call Redshift as whom the stack acts as and
 * list the AWS KMS permissions a customer managed key needs. With IAM enforcement on, whoever gives a cluster, an
 * integration or a Redshift Serverless namespace such a key needs them on it, by a request or by a stack, and one
 * refused for them makes and changes nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RedshiftKeyIamIntegrationTest extends RedshiftKeyTestSupport {

    private static final String THROUGH_REDSHIFT = "redshift.us-east-1.amazonaws.com";

    /** What a stack makes under a key, with what an update changes beside the key. */
    enum Stacked {
        CLUSTER(Request.CREATE_CLUSTER, """
                "Type": "AWS::Redshift::Cluster", "Properties": {"ClusterIdentifier": "%1$s", "NodeType": "ra3.large",
                "DBName": "dev", "ClusterType": "single-node", "MasterUsername": "admin", "Encrypted": true,
                "MasterUserPassword": "Original123", "AutomatedSnapshotRetentionPeriod": %3$d, "KmsKeyId": "%2$s\""""),
        INTEGRATION(Request.CREATE_INTEGRATION, """
                "Type": "AWS::Redshift::Integration", "Properties": {"IntegrationName": "%1$s-%3$d",
                "SourceArn": "arn:aws:s3:::%1$s", "TargetArn": "%4$s", "KMSKeyId": "%2$s\""""),
        NAMESPACE(Request.CREATE_NAMESPACE, """
                "Type": "AWS::RedshiftServerless::Namespace", "Properties": {"NamespaceName": "%1$s",
                "DefaultIamRoleArn": "arn:aws:iam::%5$s:role/loads-%3$d",
                "IamRoles": ["arn:aws:iam::%5$s:role/loads-%3$d"], "KmsKeyId": "%2$s\"""");

        private final Request request;
        private final String resource;

        Stacked(Request request, String resource) {
            this.request = request;
            this.resource = resource;
        }
    }

    private Sender caller;
    private String key;

    @BeforeEach
    void open() {
        caller = new Sender(user.client(RedshiftClient.builder()), user.client(RedshiftServerlessClient.builder()));
        key = user.key();
    }

    // Catches: something encrypted for a caller who may not use the key, or one of the permissions not asked for.
    @ParameterizedTest
    @EnumSource
    void whoeverNamesAKeyNeedsWhatAwssHandlersNeedOnIt(Request request) {
        prepare(request);
        for (String missing : request.needed()) {
            user.allow(statement("Allow", request.needed().stream().filter(action -> !action.equals(missing)).toList(),
                    key));
            assertNotAllowed(request, missing);
        }
        user.allow(statement("Allow", request.needed(), key));
        send(request, caller, key);
        assertEquals(key, keyOf(request));
    }

    // Catches: a condition on the service the key is used through not held against a cluster or an integration.
    @ParameterizedTest
    @EnumSource(names = {"CREATE_CLUSTER", "RESTORE_CLUSTER", "MODIFY_CLUSTER", "CREATE_INTEGRATION"})
    void theKeyIsUsedThroughRedshiftInTheRegion(Request request) {
        prepare(request);
        user.allow(onlyWith("kms:*", "kms:ViaService", "redshift.us-west-2.amazonaws.com"));
        assertNotAllowed(request, request.needed().getFirst());

        user.allow(onlyWith("kms:*", "kms:ViaService", THROUGH_REDSHIFT));
        send(request, caller, key);
        assertEquals(key, keyOf(request));
    }

    // Catches: the encryption context the AWS KMS guide gives a cluster's requests not held against them, or the time
    // in it, which no page gives, taken for one a policy allows.
    @ParameterizedTest
    @EnumSource(names = {"CREATE_CLUSTER", "RESTORE_CLUSTER", "MODIFY_CLUSTER"})
    void aClustersRequestsCarryItsArn(Request request) {
        prepare(request);
        String others = statement("Allow", List.of("kms:CreateGrant", "kms:DescribeKey"), key);
        String arn = "arn:aws:redshift:us-east-1:" + user.account() + ":cluster:" + name;
        user.allow(others, onlyWith("kms:*", "kms:EncryptionContext:aws:redshift:arn", arn + "-other"));
        assertNotAllowed(request, "kms:GenerateDataKey");
        user.allow(others, onlyWith("kms:*", "kms:EncryptionContext:aws:redshift:createtime", "20150206T1832Z"));
        assertNotAllowed(request, "kms:GenerateDataKey");

        user.allow(others, onlyWith("kms:*", "kms:EncryptionContext:aws:redshift:arn", arn));
        send(request, caller, key);
        assertEquals(key, keyOf(request));
    }

    // Catches: a namespace's key taken for one used through Redshift itself or in another Region, a policy that allows
    // it through Redshift Serverless refused, or a condition that no page lets anybody decide taken for one it meets.
    @ParameterizedTest
    @EnumSource(names = {"CREATE_NAMESPACE", "UPDATE_NAMESPACE"})
    void aNamespacesKeyIsUsedThroughRedshiftServerlessInTheRegion(Request request) {
        prepare(request);
        for (String other : List.of(THROUGH_REDSHIFT, "redshift-serverless.us-west-2.amazonaws.com")) {
            user.allow(onlyWith("kms:*", "kms:ViaService", other));
            assertNotAllowed(request, "kms:GenerateDataKey");
        }
        user.allow(statement("Allow", List.of("kms:CreateGrant", "kms:DescribeKey"), key),
                onlyWith("kms:*", "kms:EncryptionContext:aws:redshift:arn", "*"));
        assertNotAllowed(request, "kms:GenerateDataKey");

        user.allow(onlyWith("kms:*", "kms:ViaService", "redshift-serverless.us-east-1.amazonaws.com"));
        send(request, caller, key);
        assertEquals(key, keyOf(request));
    }

    // Catches: a key that isn't there, is one of another Region, is asymmetric or is disabled taken for a caller
    // allowed everything.
    @ParameterizedTest
    @EnumSource
    void aKeyRedshiftCannotUseIsRefused(Request request) {
        prepare(request);
        user.allow(statement("Allow", "kms:*", "*"));
        for (String unusable : user.unusableKeys(Region.US_EAST_1)) {
            AwsServiceException refused = refusal(request, caller, unusable);
            assertEquals(request.unusable(), refused.awsErrorDetails().errorCode());
            assertTrue(refused.awsErrorDetails().errorMessage().endsWith("The key '" + unusable
                    + "' is inaccessible."), refused.getMessage());
            assertNull(keyOf(request));
        }
    }

    // Catches: the permissions asked for where nothing is encrypted with a customer managed key.
    @ParameterizedTest
    @EnumSource
    void theKeyOfRedshiftItselfNeedsNoPermission(Request request) {
        prepare(request);
        user.allow();
        send(request, caller, "alias/aws/redshift");
        assertEquals("alias/aws/redshift", keyOf(request));
    }

    // Catches: a stack that gives something a key its caller may not use, at the create or by an update, or the
    // permissions asked for again by an update that leaves the key.
    @ParameterizedTest
    @EnumSource
    void aStackNeedsThemOfItsCaller(Stacked stacked) {
        String target = stacked == Stacked.INTEGRATION ? prepareIntegration() : "";
        String stacks = user.rootAuth("cloudformation");
        List<String> needed = stacked.request.needed();
        user.allow(statement("Allow", needed.subList(1, needed.size()), key));
        stack("CreateStack", stacked, key, 2, target);
        assertEquals("ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(name, stacks).status());
        assertReason(needed.getFirst(), key);
        assertNull(keyOf(stacked.request));
        CfnStackWaits.deleteStack(name, stacks);

        user.allow(statement("Allow", needed, key));
        stack("CreateStack", stacked, key, 2, target);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(name, stacks).status());
        assertEquals(key, keyOf(stacked.request));

        user.allow();
        stack("UpdateStack", stacked, key, 3, target);
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(name, stacks).status());
        String other = user.key();
        stack("UpdateStack", stacked, other, 4, target);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(name, stacks).status());
        assertReason(needed.getFirst(), other);
        assertEquals(key, keyOf(stacked.request));
        CfnStackWaits.deleteStack(name, stacks);
    }

    // Catches: a permission asked for that AWS's handler of a snapshot copy grant does not list.
    @Test
    void aSnapshotCopyGrantNeedsNoneOfItsCaller() {
        user.allow();
        assertEquals(key, caller.redshift().createSnapshotCopyGrant(create -> create.snapshotCopyGrantName(name)
                .kmsKeyId(key)).snapshotCopyGrant().kmsKeyId());
        root.redshift().deleteSnapshotCopyGrant(delete -> delete.snapshotCopyGrantName(name));
    }

    private void stack(String action, Stacked stacked, String named, int number, String target) {
        EnforcementFixtures.query(RestAssured.port, user.auth("cloudformation"), action, "StackName", name,
                "TemplateBody", "{\"Resources\": {\"Made\": {"
                        + stacked.resource.formatted(name, named, number, target, user.account()) + "}}}}")
                .statusCode(200);
    }

    private void assertReason(String action, String named) {
        String reason = CfnStackWaits.failedResourceReason(name, user.rootAuth("cloudformation"));
        assertTrue(reason.contains(user.refusal(action, named)), reason);
    }

    private void assertNotAllowed(Request request, String action) {
        AwsServiceException refused = refusal(request, caller, key);
        assertEquals(request.denied(), refused.awsErrorDetails().errorCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(user.refusal(action, key)), refused.getMessage());
        assertNull(keyOf(request));
    }
}
