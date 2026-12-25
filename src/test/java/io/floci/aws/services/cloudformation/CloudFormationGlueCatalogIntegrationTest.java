package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.Column;
import software.amazon.awssdk.services.glue.model.DataCatalogEncryptionSettings;
import software.amazon.awssdk.services.glue.model.EntityNotFoundException;
import software.amazon.awssdk.services.glue.model.Partition;
import software.amazon.awssdk.services.glue.model.Table;
import software.amazon.awssdk.services.glue.model.UserDefinedFunction;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code AWS::Glue::*} types of the Data Catalog through the AWS SDK. */
@QuarkusTest
class CloudFormationGlueCatalogIntegrationTest {

    private static final String KEPT = """
            {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""";
    /** The catalog has one set of encryption settings, so the test for them has a catalog of its own. */
    private static final String ENCRYPTED_ACCOUNT = "482910573816";
    private static final String ROLLED_BACK_ACCOUNT = "482910573817";
    private static final String KEPT_ACCOUNT = "482910573818";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-catalog");

    @Test
    void aCatalogIsMadeChangedReplacedAndRemovedWithTheStack() {
        Stack created = stack.create(template("Events", "old", ""));
        String database = output(created, "Database");
        assertEquals(stack.name() + "-db", database);
        assertEquals("events", output(created, "Table"));
        assertEquals("000000000000|" + database + "|events|[\"2026\",\"eu\"]", output(created, "Partition"));
        assertEquals("2026/eu", output(created, "Values"));
        assertEquals("arn:aws:glue:us-east-1:000000000000:userDefinedFunction/" + database + "/clean",
                output(created, "Function"));
        assertEquals(output(created, "Function"), output(created, "FunctionArn"));
        assertCatalog(database, "events", "old");

        stack.update(template("Events", "new", CfnStackWaits.failingResourceAfter("Partition")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertCatalog(database, "events", "old");
        assertEquals(1, versions(database));

        stack.update(template("Events", "new", ""), "UPDATE_COMPLETE");
        assertCatalog(database, "events", "new");
        assertEquals(2, versions(database));

        assertEquals("clicks", output(stack.update(template("clicks", "new", ""), "UPDATE_COMPLETE"), "Table"));
        assertCatalog(database, "clicks", "new");
        assertThrows(EntityNotFoundException.class, () -> table(database, "events"));

        stack.update(KEPT, "UPDATE_COMPLETE");
        assertThrows(EntityNotFoundException.class, () -> glue().getDatabase(request -> request.name(database)));
    }

    /** A database and a table without a name get one in lower case, and Glue renames no database. */
    @Test
    void namesAreMadeInLowerCase() {
        Stack created = stack.create(unnamed("first", ""));
        String database = output(created, "Database");
        String table = output(created, "Table");
        assertTrue(database.matches(stack.name() + "-database-[a-z0-9]+"), database);
        assertTrue(table.matches(stack.name() + "-table-[a-z0-9]+"), table);
        assertEquals("first", table(database, table).description());

        stack.update(unnamed("second", ""), "UPDATE_COMPLETE");
        assertEquals("second", table(database, table).description());

        stack.update(unnamed("second", "\"Name\": \"other\","), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("second", table(database, table).description());
    }

    @Test
    void encryptionSettingsAreSetPutBackAndEnded() {
        String name = stack.name() + "-encryption";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ENCRYPTED_ACCOUNT,
                Region.US_EAST_1);
             GlueClient catalog = AwsTestClients.create(GlueClient.builder(), ENCRYPTED_ACCOUNT, Region.US_EAST_1)) {
            CfnStackWaits.createStack(cfn, name, encryption("alias/first", ""), "CREATE_COMPLETE");
            try {
                assertEncrypted("alias/first", settings(catalog));
                CfnStackWaits.updateStack(cfn, name, encryption("alias/second",
                        CfnStackWaits.failingResourceAfter("Settings")), "UPDATE_ROLLBACK_COMPLETE");
                assertEncrypted("alias/first", settings(catalog));
                CfnStackWaits.updateStack(cfn, name, encryption("alias/second", ""), "UPDATE_COMPLETE");
                assertEncrypted("alias/second", settings(catalog));
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
            DataCatalogEncryptionSettings ended = settings(catalog);
            assertEquals("DISABLED", ended.encryptionAtRest().catalogEncryptionModeAsString());
            assertFalse(ended.connectionPasswordEncryption().returnConnectionPasswordEncrypted());
        }
    }

    /**
     * The settings the catalog had before the stack come back when the stack that took them over rolls back, as its
     * create or as an update that added the resource, whether it had any or only the defaults.
     */
    @ParameterizedTest
    @CsvSource({"alias/found, false", "alias/found, true", ", true"})
    void aRolledBackStackPutsBackTheSettingsItFound(String found, boolean addedByUpdate) {
        String name = stack.name() + "-found";
        String failing = CfnStackWaits.failingResourceAfter("Settings");
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ROLLED_BACK_ACCOUNT,
                Region.US_EAST_1);
             GlueClient catalog = AwsTestClients.create(GlueClient.builder(), ROLLED_BACK_ACCOUNT, Region.US_EAST_1)) {
            catalog.putDataCatalogEncryptionSettings(request -> request.dataCatalogEncryptionSettings(held(found)));
            DataCatalogEncryptionSettings before = settings(catalog);
            if (addedByUpdate) {
                CfnStackWaits.createStack(cfn, name, KEPT, "CREATE_COMPLETE");
                CfnStackWaits.updateStack(cfn, name, encryption("alias/stack", failing), "UPDATE_ROLLBACK_COMPLETE");
            } else {
                CfnStackWaits.createStack(cfn, name, encryption("alias/stack", failing), "ROLLBACK_COMPLETE");
            }
            assertEquals(before, settings(catalog));
            CfnStackWaits.deleteStack(cfn, name);
            assertEquals(before, settings(catalog));
        }
    }

    /**
     * The settings a stack set when it took them over are the stack's once the create is complete: a later update that
     * only edits the resource's Metadata writes nothing, and when it is rolled back the settings stay as the stack set
     * them, not as the catalog had them before the stack.
     */
    @Test
    void anUpdateThatWritesNothingAndIsRolledBackKeepsTheSettingsTheStackSet() {
        String name = stack.name() + "-kept";
        String failing = CfnStackWaits.failingResourceAfter("Settings");
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), KEPT_ACCOUNT,
                Region.US_EAST_1);
             GlueClient catalog = AwsTestClients.create(GlueClient.builder(), KEPT_ACCOUNT, Region.US_EAST_1)) {
            catalog.putDataCatalogEncryptionSettings(request -> request.dataCatalogEncryptionSettings(
                    held("alias/found")));
            CfnStackWaits.createStack(cfn, name, encryption("alias/stack", "", "first"), "CREATE_COMPLETE");
            try {
                CfnStackWaits.updateStack(cfn, name, encryption("alias/stack", failing, "second"),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertEncrypted("alias/stack", settings(catalog));
            } finally {
                CfnStackWaits.deleteStack(cfn, name);
            }
        }
    }

    private static DataCatalogEncryptionSettings held(String key) {
        if (key == null) {
            return DataCatalogEncryptionSettings.builder().build();
        }
        return DataCatalogEncryptionSettings.builder()
                .encryptionAtRest(atRest -> atRest.catalogEncryptionMode("SSE-KMS").sseAwsKmsKeyId(key))
                .connectionPasswordEncryption(passwords -> passwords.returnConnectionPasswordEncrypted(true)
                        .awsKmsKeyId(key))
                .build();
    }

    private static void assertEncrypted(String key, DataCatalogEncryptionSettings settings) {
        assertEquals("SSE-KMS", settings.encryptionAtRest().catalogEncryptionModeAsString());
        assertEquals(key, settings.encryptionAtRest().sseAwsKmsKeyId());
        assertTrue(settings.connectionPasswordEncryption().returnConnectionPasswordEncrypted());
        assertEquals(key, settings.connectionPasswordEncryption().awsKmsKeyId());
    }

    private void assertCatalog(String database, String tableName, String stage) {
        assertEquals(stage, glue().getDatabase(request -> request.name(database)).database().description());
        Table table = table(database, tableName);
        assertEquals("EXTERNAL_TABLE", table.tableType());
        assertEquals(List.of("id", stage), table.storageDescriptor().columns().stream().map(Column::name).toList());
        assertEquals(Map.of("stage", stage), table.parameters());
        Partition partition = glue().getPartition(request -> request.databaseName(database).tableName(tableName)
                .partitionValues("2026", "eu")).partition();
        assertEquals("s3://" + stage + "/2026/eu", partition.storageDescriptor().location());
        UserDefinedFunction function = glue().getUserDefinedFunction(request -> request.databaseName(database)
                .functionName("clean")).userDefinedFunction();
        assertEquals("com.example." + stage, function.className());
        assertEquals("s3://" + stage + "/clean.jar", function.resourceUris().getFirst().uri());
        if ("new".equals(stage)) {
            assertNull(function.ownerName());
        } else {
            assertEquals("ops", function.ownerName());
        }
    }

    private int versions(String database) {
        return glue().getTableVersions(request -> request.databaseName(database).tableName("events")).tableVersions()
                .size();
    }

    private Table table(String database, String name) {
        return glue().getTable(request -> request.databaseName(database).name(name)).table();
    }

    private static DataCatalogEncryptionSettings settings(GlueClient catalog) {
        return catalog.getDataCatalogEncryptionSettings(request -> { }).dataCatalogEncryptionSettings();
    }

    private String template(String table, String stage, String more) {
        return """
                {"Resources": {
                  "Database": {"Type": "AWS::Glue::Database", "Properties": {"CatalogId": {"Ref": "AWS::AccountId"},
                    "DatabaseInput": {"Name": "%1$s-DB", "Description": "%3$s"}}},
                  "Table": {"Type": "AWS::Glue::Table", "Properties": {"CatalogId": {"Ref": "AWS::AccountId"},
                    "DatabaseName": {"Ref": "Database"}, "TableInput": {"Name": "%2$s",
                      "TableType": "EXTERNAL_TABLE", "Parameters": {"stage": "%3$s"},
                      "PartitionKeys": [{"Name": "year", "Type": "string"}, {"Name": "region", "Type": "string"}],
                      "StorageDescriptor": {"Location": "s3://%3$s", "Columns": [
                        {"Name": "id", "Type": "string"}, {"Name": "%3$s", "Type": "string"}]}}}},
                  "Partition": {"Type": "AWS::Glue::Partition", "Properties": {
                    "CatalogId": {"Ref": "AWS::AccountId"}, "DatabaseName": {"Ref": "Database"},
                    "TableName": {"Ref": "Table"}, "PartitionInput": {"Values": ["2026", "eu"],
                      "StorageDescriptor": {"Location": "s3://%3$s/2026/eu"}}}},
                  "Function": {"Type": "AWS::Glue::UserDefinedFunction", "Properties": {
                    "DatabaseName": {"Ref": "Database"}, "FunctionName": "Clean", "FunctionType": "REGULAR_FUNCTION",
                    %4$s "ClassName": "com.example.%3$s",
                    "ResourceUris": [{"ResourceType": "JAR", "Uri": "s3://%3$s/clean.jar"}]}}%5$s},
                 "Outputs": {
                  "Database": {"Value": {"Ref": "Database"}}, "Table": {"Value": {"Ref": "Table"}},
                  "Partition": {"Value": {"Ref": "Partition"}},
                  "Values": {"Value": {"Fn::Join": ["/",
                    {"Fn::GetAtt": ["Partition", "IdentifierPartitionInputValues"]}]}},
                  "Function": {"Value": {"Ref": "Function"}},
                  "FunctionArn": {"Value": {"Fn::GetAtt": ["Function", "Arn"]}}}}
                """.formatted(stack.name(), table, stage,
                "old".equals(stage) ? "\"OwnerName\": \"ops\", \"OwnerType\": \"USER\"," : "", more);
    }

    private static String unnamed(String description, String databaseName) {
        return """
                {"Resources": {
                  "Database": {"Type": "AWS::Glue::Database", "Properties": {"CatalogId": {"Ref": "AWS::AccountId"},
                    "DatabaseInput": {%2$s "Description": "%1$s"}}},
                  "Table": {"Type": "AWS::Glue::Table", "Properties": {"CatalogId": {"Ref": "AWS::AccountId"},
                    "DatabaseName": {"Ref": "Database"}, "TableInput": {"Description": "%1$s"}}}},
                 "Outputs": {"Database": {"Value": {"Ref": "Database"}}, "Table": {"Value": {"Ref": "Table"}}}}
                """.formatted(description, databaseName);
    }

    private static String encryption(String key, String more) {
        return encryption(key, more, "none");
    }

    /** As above, with {@code note} as the Metadata of the settings, which no property change goes with. */
    private static String encryption(String key, String more, String note) {
        return """
                {"Resources": {"Settings": {"Type": "AWS::Glue::DataCatalogEncryptionSettings",
                  "Metadata": {"note": "%3$s"}, "Properties": {
                    "CatalogId": {"Ref": "AWS::AccountId"}, "DataCatalogEncryptionSettings": {
                      "EncryptionAtRest": {"CatalogEncryptionMode": "SSE-KMS", "SseAwsKmsKeyId": "%1$s"},
                      "ConnectionPasswordEncryption": {"ReturnConnectionPasswordEncrypted": true,
                        "KmsKeyId": "%1$s"}}}}%2$s}}
                """.formatted(key, more, note);
    }

    private GlueClient glue() {
        return stack.client(GlueClient.builder());
    }
}
