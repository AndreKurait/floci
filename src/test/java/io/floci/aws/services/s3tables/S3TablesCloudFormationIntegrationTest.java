package io.floci.aws.services.s3tables;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.GetTableResponse;
import software.amazon.awssdk.services.s3tables.model.NotFoundException;
import software.amazon.awssdk.services.s3tables.model.OpenTableFormat;
import software.amazon.awssdk.services.s3tables.model.TableMaintenanceConfigurationValue;
import software.amazon.awssdk.services.s3tables.model.TableMaintenanceType;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@code AWS::S3Tables::Table} and the policies of tables and table buckets. */
@QuarkusTest
class S3TablesCloudFormationIntegrationTest {

    private static final String POLICY = """
            {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"AWS": "111122223333"},
              "Action": "s3tables:%s", "Resource": "*"}]}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-s3tables");

    @Test
    void aTableIsRenamedWithItsDataAndItsArn() {
        S3TablesClient tables = stack.client(S3TablesClient.builder());
        Stack created = stack.create(table("raw", "events", """
                "Compaction": {"Status": "enabled", "TargetFileSizeMB": 256},
                "SnapshotManagement": {"Status": "disabled"}, "Tags": [{"Key": "team", "Value": "a"}]""", ""));
        String arn = output(created, "Arn");
        GetTableResponse made = tables.getTable(request -> request.tableArn(arn));
        assertEquals("events", output(created, "Ref"));
        assertEquals(List.of(made.versionToken(), made.warehouseLocation()),
                List.of(output(created, "Token"), output(created, "Warehouse")));
        assertNotNull(made.metadataLocation());
        String bucket = output(created, "Bucket");
        assertEquals("INTELLIGENT_TIERING", tables.getTableStorageClass(request -> request.tableBucketARN(bucket)
                .namespace("raw").name("events")).storageClassConfiguration().storageClassAsString());
        assertEquals(256, compaction(tables, bucket, "raw", "events"));

        String changed = "\"Compaction\": {\"Status\": \"enabled\", \"TargetFileSizeMB\": 128}, "
                + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"b\"}]";
        stack.update(table("curated", "facts", changed, CfnStackWaits.failingResourceAfter("Table")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of("raw", "events"), place(tables, arn));
        assertEquals(256, compaction(tables, bucket, "raw", "events"));
        assertEquals(Map.of("team", "a"),
                StackTags.others(tables.listTagsForResource(request -> request.resourceArn(arn)).tags()));

        Stack updated = stack.update(table("curated", "facts", changed, ""), "UPDATE_COMPLETE");
        assertEquals(List.of(arn, "facts"), List.of(output(updated, "Arn"), output(updated, "Ref")));
        assertEquals(List.of("curated", "facts"), place(tables, arn));
        assertEquals(made.metadataLocation(), tables.getTable(request -> request.tableArn(arn)).metadataLocation());
        assertEquals(128, compaction(tables, bucket, "curated", "facts"));
        assertEquals("disabled", maintenance(tables, bucket, "curated", "facts")
                .get(TableMaintenanceType.ICEBERG_SNAPSHOT_MANAGEMENT).statusAsString());
        assertEquals(Map.of("team", "b"),
                StackTags.others(tables.listTagsForResource(request -> request.resourceArn(arn)).tags()));

        Stack replaced = stack.update(table("curated", "facts2", "\"Tags\": []", "")
                .replace("INTELLIGENT_TIERING", "STANDARD"), "UPDATE_COMPLETE");
        assertNotEquals(arn, output(replaced, "Arn"));
        assertThrows(NotFoundException.class, () -> tables.getTable(request -> request.tableArn(arn)));
        CfnStackWaits.deleteStack(stack.name());
        assertThrows(NotFoundException.class, () -> tables.getTableBucket(request -> request.tableBucketARN(bucket)));
    }

    @Test
    void aTableIsRefusedUnderATakenNameAndWithAndWithoutMetadata() {
        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        String second = """
                , "Second": {"Type": "AWS::S3Tables::Table", "DependsOn": "Table", "Properties": {
                  "TableBucketARN": {"Ref": "Bucket"}, "Namespace": {"Fn::Select": [1, {"Fn::Split": ["|",
                    {"Ref": "raw"}]}]}, "TableName": "%s", "OpenTableFormat": "ICEBERG"%s}}""";
        assertFails(stacks, table("raw", "events", "\"Tags\": []", second.formatted("events", "")), "already exists");
        assertFails(stacks, table("raw", "events", "\"Tags\": []", second.formatted("other",
                ", \"WithoutMetadata\": \"Yes\", \"IcebergMetadata\": {\"TableProperties\": {\"a\": \"b\"}}")),
                "mutually exclusive");
    }

    @Test
    void policiesChangeWhereTheyAreAndNeverReplaceOneThatIsThere() {
        S3TablesClient tables = stack.client(S3TablesClient.builder());
        String bucket = tables.createTableBucket(request -> request.name(stack.name())).arn();
        tables.createNamespace(request -> request.tableBucketARN(bucket).namespace("raw"));
        String table = tables.createTable(request -> request.tableBucketARN(bucket).namespace("raw").name("events")
                .format(OpenTableFormat.ICEBERG)).tableARN();
        try {
            Stack created = stack.create(policies(bucket, table, "GetTableData", ""));
            assertEquals(List.of(bucket, table, bucket, "raw", "events"), List.of(output(created, "BucketRef"),
                    output(created, "TableRef"), output(created, "Bucket"), output(created, "Namespace"),
                    output(created, "Name")));
            assertPolicies(tables, bucket, "GetTableData");

            stack.update(policies(bucket, table, "PutTableData", CfnStackWaits.failingResourceAfter("TablePolicy")),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertPolicies(tables, bucket, "GetTableData");
            stack.update(policies(bucket, table, "PutTableData", ""), "UPDATE_COMPLETE");
            assertPolicies(tables, bucket, "PutTableData");

            CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
            assertFails(stacks, policies(bucket, table, "DeleteTable", ""), "already exists");
            assertPolicies(tables, bucket, "PutTableData");

            CfnStackWaits.deleteStack(stack.name());
            assertThrows(NotFoundException.class,
                    () -> tables.getTableBucketPolicy(request -> request.tableBucketARN(bucket)));
            assertThrows(NotFoundException.class, () -> tables.getTablePolicy(
                    request -> request.tableBucketARN(bucket).namespace("raw").name("events")));
        } finally {
            tables.deleteTable(request -> request.tableBucketARN(bucket).namespace("raw").name("events"));
            tables.deleteNamespace(request -> request.tableBucketARN(bucket).namespace("raw"));
            tables.deleteTableBucket(request -> request.tableBucketARN(bucket));
        }
    }

    private void assertFails(CloudFormationClient stacks, String template, String reason) {
        String name = stack.name() + "-fails";
        CfnStackWaits.createStack(stacks, name, template, "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(name), containsString(reason));
        CfnStackWaits.deleteStack(stacks, name);
    }

    private static void assertPolicies(S3TablesClient tables, String bucket, String action) {
        assertThat(tables.getTableBucketPolicy(request -> request.tableBucketARN(bucket)).resourcePolicy(),
                containsString(action));
        assertThat(tables.getTablePolicy(request -> request.tableBucketARN(bucket).namespace("raw").name("events"))
                .resourcePolicy(), containsString(action));
    }

    private static List<String> place(S3TablesClient tables, String arn) {
        GetTableResponse table = tables.getTable(request -> request.tableArn(arn));
        return List.of(table.namespace().getFirst(), table.name());
    }

    private static int compaction(S3TablesClient tables, String bucket, String namespace, String name) {
        return maintenance(tables, bucket, namespace, name).get(TableMaintenanceType.ICEBERG_COMPACTION).settings()
                .icebergCompaction().targetFileSizeMB();
    }

    private static Map<TableMaintenanceType, TableMaintenanceConfigurationValue> maintenance(
            S3TablesClient tables, String bucket, String namespace, String name) {
        return tables.getTableMaintenanceConfiguration(request -> request.tableBucketARN(bucket).namespace(namespace)
                .name(name)).configuration();
    }

    private static String policies(String bucket, String table, String action, String more) {
        String policy = POLICY.formatted(action);
        return """
                {"Resources": {
                  "BucketPolicy": {"Type": "AWS::S3Tables::TableBucketPolicy", "Properties": {
                    "TableBucketARN": "%s", "ResourcePolicy": %s}},
                  "TablePolicy": {"Type": "AWS::S3Tables::TablePolicy", "DependsOn": "BucketPolicy", "Properties": {
                    "TableARN": "%s", "ResourcePolicy": %s}}%s},
                 "Outputs": {"BucketRef": {"Value": {"Ref": "BucketPolicy"}},
                  "TableRef": {"Value": {"Ref": "TablePolicy"}},
                  "Bucket": {"Value": {"Fn::GetAtt": ["TablePolicy", "TableBucketARN"]}},
                  "Namespace": {"Value": {"Fn::GetAtt": ["TablePolicy", "Namespace"]}},
                  "Name": {"Value": {"Fn::GetAtt": ["TablePolicy", "TableName"]}}}}"""
                .formatted(bucket, policy, table, policy, more);
    }

    private String table(String namespace, String name, String properties, String more) {
        return """
                {"Resources": {
                  "Bucket": {"Type": "AWS::S3Tables::TableBucket", "Properties": {
                    "TableBucketName": {"Ref": "AWS::StackName"}}},
                  "raw": {"Type": "AWS::S3Tables::Namespace", "Properties": {
                    "TableBucketARN": {"Ref": "Bucket"}, "Namespace": "raw"}},
                  "curated": {"Type": "AWS::S3Tables::Namespace", "Properties": {
                    "TableBucketARN": {"Ref": "Bucket"}, "Namespace": "curated"}},
                  "Table": {"Type": "AWS::S3Tables::Table", "DependsOn": ["raw", "curated"], "Properties": {
                    "TableBucketARN": {"Ref": "Bucket"}, "Namespace": "%s", "TableName": "%s",
                    "OpenTableFormat": "ICEBERG", "StorageClassConfiguration": {"StorageClass": "INTELLIGENT_TIERING"},
                    "IcebergMetadata": {"IcebergSchema": {"SchemaFieldList": [
                        {"Id": 1, "Name": "id", "Type": "long", "Required": true},
                        {"Id": 2, "Name": "day", "Type": "date"}]},
                      "IcebergPartitionSpec": {"Fields": [{"SourceId": 2, "Transform": "identity", "Name": "day"}]},
                      "TableProperties": {"write.parquet.compression-codec": "snappy"}}, %s}}%s},
                 "Outputs": {"Bucket": {"Value": {"Ref": "Bucket"}}, "Ref": {"Value": {"Ref": "Table"}},
                  "Arn": {"Value": {"Fn::GetAtt": ["Table", "TableARN"]}},
                  "Token": {"Value": {"Fn::GetAtt": ["Table", "VersionToken"]}},
                  "Warehouse": {"Value": {"Fn::GetAtt": ["Table", "WarehouseLocation"]}}}}"""
                .formatted(namespace, name, properties, more);
    }
}
