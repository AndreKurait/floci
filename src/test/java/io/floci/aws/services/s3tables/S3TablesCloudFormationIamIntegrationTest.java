package io.floci.aws.services.s3tables;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.NotFoundException;
import software.amazon.awssdk.services.s3tables.model.OpenTableFormat;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** With IAM enforcement on, a stack asks who runs it for what the direct calls on a table and its policies need. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class S3TablesCloudFormationIamIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aTableAndThePoliciesNeedTheRightsOfTheDirectCalls() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (S3TablesClient tables = AwsTestClients.create(S3TablesClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String bucket = tables.createTableBucket(request -> request.name(uniqueName("tables-"))).arn();
            tables.createNamespace(request -> request.tableBucketARN(bucket).namespace("raw"));
            for (String action : List.of("CreateTable", "PutTableMaintenanceConfiguration", "PutTablePolicy",
                    "PutTableBucketPolicy")) {
                allowAllBut(iam, user, "s3tables:" + action);
                String stack = uniqueName("refused-");
                CfnStackWaits.createStack(caller, stack, template(bucket, "one", 128, "GetTableData"),
                        "ROLLBACK_COMPLETE");
                assertReason(stack, "s3tables:" + action);
                CfnStackWaits.deleteStack(owner, stack);
                assertEquals(List.of(), tables.listTables(request -> request.tableBucketARN(bucket)).tables());
                assertThrows(NotFoundException.class,
                        () -> tables.getTableBucketPolicy(request -> request.tableBucketARN(bucket)));
            }

            String stack = uniqueName("s3tables-");
            allowAllBut(iam, user, "ec2:RunInstances");
            CfnStackWaits.createStack(caller, stack, template(bucket, "one", 128, "GetTableData"), "CREATE_COMPLETE");
            assertUpdateRefused(iam, user, caller, stack, template(bucket, "two", 128, "GetTableData"), "RenameTable");
            assertUpdateRefused(iam, user, caller, stack, template(bucket, "one", 256, "GetTableData"),
                    "PutTableMaintenanceConfiguration");
            assertUpdateRefused(iam, user, caller, stack, template(bucket, "one", 128, "*"), "PutTablePolicy");
            assertUpdateRefused(iam, user, caller, stack, template(bucket, "one", 128, "*"), "PutTableBucketPolicy");
            assertThat(tables.getTableBucketPolicy(request -> request.tableBucketARN(bucket)).resourcePolicy(),
                    containsString("GetTableData"));
            assertThat(tables.getTablePolicy(request -> request.tableBucketARN(bucket).namespace("raw").name("one"))
                    .resourcePolicy(), containsString("GetTableData"));

            assertDeleteRefused(iam, user, owner, caller, stack, "DeleteTable");
            allowAllBut(iam, user, "ec2:RunInstances");
            CfnStackWaits.deleteStack(caller, stack);
            assertEquals(List.of(), tables.listTables(request -> request.tableBucketARN(bucket)).tables());
        }
    }

    @Test
    void aPolicyIsDeletedOnlyWithTheRightTo() {
        String iam = auth(ACCOUNT, "iam");
        String user = uniqueName("cfn-");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port, iam, user);
        try (S3TablesClient tables = AwsTestClients.create(S3TablesClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient owner =
                        AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
                CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(),
                        credentials.accessKeyId(), credentials.secretAccessKey(), Region.US_EAST_1)) {
            String bucket = tables.createTableBucket(request -> request.name(uniqueName("tables-"))).arn();
            tables.createNamespace(request -> request.tableBucketARN(bucket).namespace("raw"));
            String table = tables.createTable(request -> request.tableBucketARN(bucket).namespace("raw").name("one")
                    .format(OpenTableFormat.ICEBERG)).tableARN();
            for (String target : List.of("Table", "TableBucket")) {
                String stack = uniqueName("s3tables-");
                allowAllBut(iam, user, "ec2:RunInstances");
                CfnStackWaits.createStack(caller, stack, """
                        {"Resources": {"Policy": {"Type": "AWS::S3Tables::%1$sPolicy", "Properties": {
                          "%1$sARN": "%2$s", "ResourcePolicy": %3$s}}}}""".formatted(target,
                        "Table".equals(target) ? table : bucket, policy("GetTableData")), "CREATE_COMPLETE");

                assertDeleteRefused(iam, user, owner, caller, stack, "Delete" + target + "Policy");
                assertThat("Table".equals(target)
                        ? tables.getTablePolicy(request -> request.tableBucketARN(bucket).namespace("raw").name("one"))
                                .resourcePolicy()
                        : tables.getTableBucketPolicy(request -> request.tableBucketARN(bucket)).resourcePolicy(),
                        containsString("GetTableData"));
                allowAllBut(iam, user, "ec2:RunInstances");
                CfnStackWaits.deleteStack(caller, stack);
            }
        }
    }

    private static void assertUpdateRefused(String iam, String user, CloudFormationClient caller, String stack,
                                            String template, String action) {
        allowAllBut(iam, user, "s3tables:" + action);
        CfnStackWaits.updateStack(caller, stack, template, "UPDATE_ROLLBACK_COMPLETE");
        assertReason(stack, "s3tables:" + action);
    }

    private static void assertDeleteRefused(String iam, String user, CloudFormationClient owner,
                                            CloudFormationClient caller, String stack, String action) {
        allowAllBut(iam, user, "s3tables:" + action);
        caller.deleteStack(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(owner, stack, "DELETE_FAILED");
        assertThat(owner.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .filter(event -> "DELETE_FAILED".equals(event.resourceStatusAsString()))
                .map(StackEvent::resourceStatusReason).toList().toString(), containsString("s3tables:" + action));
    }

    private static String template(String bucket, String name, int megabytes, String action) {
        return """
                {"Resources": {
                  "BucketPolicy": {"Type": "AWS::S3Tables::TableBucketPolicy", "DependsOn": "TablePolicy",
                    "Properties": {"TableBucketARN": "%1$s", "ResourcePolicy": %4$s}},
                  "TablePolicy": {"Type": "AWS::S3Tables::TablePolicy", "Properties": {
                    "TableARN": {"Fn::GetAtt": ["Table", "TableARN"]}, "ResourcePolicy": %4$s}},
                  "Table": {"Type": "AWS::S3Tables::Table", "Properties": {
                    "TableBucketARN": "%1$s", "Namespace": "raw", "TableName": "%2$s", "OpenTableFormat": "ICEBERG",
                    "WithoutMetadata": "Yes", "Compaction": {"Status": "enabled", "TargetFileSizeMB": %3$d}}}}}"""
                .formatted(bucket, name, megabytes, policy(action));
    }

    private static String policy(String action) {
        return """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"AWS": "111122223333"},
                  "Action": "s3tables:%s", "Resource": "*"}]}""".formatted(action);
    }

    private static void allowAllBut(String iam, String user, String denied) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, iam, user, "stacks",
                policyOf(statement("Allow", "*", "*") + "," + statement("Deny", denied, "*")));
    }

    private static void assertReason(String stack, String action) {
        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, "cloudformation")),
                containsString(action));
    }
}
