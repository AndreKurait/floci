package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.TableBucketSummary;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The customer managed key of a stack's table bucket is one that whoever the stack acts as may describe, and a stack's
 * table is made only under a key that S3 Tables may maintain it with.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationS3TablesKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String OWN = allow("s3tables:*");

    private final KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
    private final S3TablesClient tables = AwsTestClients.create(S3TablesClient.builder(), account, Region.US_EAST_1);
    private final String first = kms.createKey().keyMetadata().arn();
    private final String second = kms.createKey().keyMetadata().arn();

    // Catches: a stack whose table bucket takes a key that neither its role nor its caller may describe, by its create or
    // an update, or that asks for the key again to delete the table bucket.
    @Test
    void aStacksTableBucketNeedsItsKeyOfWhoTheStackActsAs() {
        createAs(caller(STACKS_ONLY, OWN), template(first, ""), null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(reason(), containsString("is not authorized to perform: kms:DescribeKey on this resource"));
        assertEquals(List.of(), buckets());
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, OWN, describing(first)), template(first, ""), "CREATE_COMPLETE");
        assertEquals(first, key());
        deploy("UpdateStack", caller(STACKS_ONLY, OWN), template(second, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: kms:DescribeKey on this resource"));
        assertEquals(first, key());
        deploy("UpdateStack", caller(STACKS_ONLY, OWN, describing(second)), template(second, ""), "UPDATE_COMPLETE");
        assertEquals(second, key());
        deleteStack(caller(STACKS_ONLY, OWN));
        assertEquals(List.of(), buckets());
    }

    // Catches: a rollback that leaves the table bucket with the key of the update that failed, or refuses the former key
    // because it has been disabled since.
    @Test
    void aRollbackPutsTheKeyBack() {
        deploy("CreateStack", root, template(first, ""), "CREATE_COMPLETE");
        kms.disableKey(disable -> disable.keyId(first));
        deploy("UpdateStack", root, template(second, failingResourceAfter("Bucket")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(first, key());
        deleteStack(root);
    }

    // Catches: a stack's table made under a key of its table bucket that S3 Tables may not maintain it with.
    @Test
    void aStacksTableNeedsAKeyS3TablesMayMaintainItWith() {
        String withTable = template(first, """
                ,
                  "Space": {"Type": "AWS::S3Tables::Namespace", "Properties": {
                    "TableBucketARN": {"Fn::GetAtt": ["Bucket", "TableBucketARN"]}, "Namespace": "sales"}},
                  "Table": {"Type": "AWS::S3Tables::Table", "DependsOn": "Space", "Properties": {
                    "TableBucketARN": {"Fn::GetAtt": ["Bucket", "TableBucketARN"]}, "Namespace": "sales",
                    "TableName": "orders", "OpenTableFormat": "ICEBERG"}}""");
        createAs(root, withTable, null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(reason(), containsString("maintenance.s3tables.amazonaws.com cannot use the KMS key " + first));
        assertEquals(List.of(), buckets());
        deleteStack(root);

        kms.putKeyPolicy(put -> put.keyId(first).policyName("default").policy("""
                {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::%s:root"}, "Action": "kms:*",
                   "Resource": "*"},
                  {"Effect": "Allow", "Principal": {"Service": "maintenance.s3tables.amazonaws.com"},
                   "Action": ["kms:GenerateDataKey", "kms:Decrypt"], "Resource": "*"}]}""".formatted(account)));
        deploy("CreateStack", root, withTable, "CREATE_COMPLETE");
        assertEquals(first, tables.getTableEncryption(get -> get.tableBucketARN(buckets().getFirst()).namespace("sales")
                .name("orders")).encryptionConfiguration().kmsKeyArn());
        deleteStack(root);
    }

    private static String describing(String key) {
        return statement("Allow", "kms:DescribeKey", key);
    }

    private String reason() {
        return CfnStackWaits.failedResourceReason(stack, root.get("Authorization"));
    }

    private List<String> buckets() {
        return tables.listTableBuckets(request -> { }).tableBuckets().stream().map(TableBucketSummary::arn).toList();
    }

    /** The key of the stack's table bucket. */
    private String key() {
        return tables.getTableBucketEncryption(get -> get.tableBucketARN(buckets().getFirst()))
                .encryptionConfiguration().kmsKeyArn();
    }

    private String template(String key, String more) {
        return """
                {"Resources": {
                  "Bucket": {"Type": "AWS::S3Tables::TableBucket", "Properties": {"TableBucketName": "%s",
                    "EncryptionConfiguration": {"SSEAlgorithm": "aws:kms", "KMSKeyArn": "%s"}}}%s}}"""
                .formatted(stack, key, more);
    }
}
