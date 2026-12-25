package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.TableOptimizerConfiguration;
import software.amazon.awssdk.services.glue.model.TableOptimizerType;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code AWS::Glue::TableOptimizer}. */
@QuarkusTest
class CloudFormationGlueTableOptimizerIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String DATABASE = "cfn_optimized";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/optimizer";
    private static final String TABLE = """
            "Database": {"Type": "AWS::Glue::Database", "Properties": {"CatalogId": {"Ref": "AWS::AccountId"},
              "DatabaseInput": {"Name": "%s"}}},
            "Table": {"Type": "AWS::Glue::Table", "Properties": {"CatalogId": {"Ref": "AWS::AccountId"},
              "DatabaseName": {"Ref": "Database"},
              "TableInput": {"Name": "events", "Parameters": {"table_type": "ICEBERG"}}}}""".formatted(DATABASE);
    private static final String KEEPS_THREE = """
            "Enabled": true, "RetentionConfiguration": {"IcebergConfiguration": {
              "SnapshotRetentionPeriodInDays": "7", "NumberOfSnapshotsToRetain": 3, "CleanExpiredFiles": true}}""";
    private static final String DISABLED = "\"Enabled\": false";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-glue-optimizer");

    @Test
    void anOptimizerIsMadeChangedReplacedAndRemovedWithTheStack() {
        try (GlueClient glue = stack.client(GlueClient.builder())) {
            Stack created = stack.create(template(optimizer("retention", KEEPS_THREE)));
            assertEquals("events|" + DATABASE + "|retention|" + ACCOUNT, output(created, "Ref"));
            TableOptimizerConfiguration keepsThree = TableOptimizerConfiguration.builder().roleArn(ROLE).enabled(true)
                    .retentionConfiguration(retention -> retention.icebergConfiguration(iceberg ->
                            iceberg.snapshotRetentionPeriodInDays(7).numberOfSnapshotsToRetain(3)
                                    .cleanExpiredFiles(true))).build();
            assertEquals(keepsThree, held(glue, TableOptimizerType.RETENTION));

            stack.update(template(optimizer("retention", DISABLED) + CfnStackWaits.failingResourceAfter("Optimizer")),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(keepsThree, held(glue, TableOptimizerType.RETENTION));

            TableOptimizerConfiguration disabled = TableOptimizerConfiguration.builder().roleArn(ROLE).enabled(false)
                    .build();
            stack.update(template(optimizer("retention", DISABLED)), "UPDATE_COMPLETE");
            assertEquals(disabled, held(glue, TableOptimizerType.RETENTION));

            Stack replaced = stack.update(template(optimizer("compaction", DISABLED)), "UPDATE_COMPLETE");
            assertEquals("events|" + DATABASE + "|compaction|" + ACCOUNT, output(replaced, "Ref"));
            assertEquals(disabled, held(glue, TableOptimizerType.COMPACTION));
            assertMissing(glue, TableOptimizerType.RETENTION);

            stack.update("{\"Resources\": {" + TABLE + "}}", "UPDATE_COMPLETE");
            assertMissing(glue, TableOptimizerType.COMPACTION);
        }
    }

    private static TableOptimizerConfiguration held(GlueClient glue, TableOptimizerType type) {
        return glue.getTableOptimizer(request -> request.catalogId(ACCOUNT).databaseName(DATABASE).tableName("events")
                .type(type)).tableOptimizer().configuration();
    }

    private static void assertMissing(GlueClient glue, TableOptimizerType type) {
        assertAwsError("EntityNotFoundException", 400, () -> held(glue, type));
    }

    private static String optimizer(String type, String configuration) {
        return """
                , "Optimizer": {"Type": "AWS::Glue::TableOptimizer", "Properties": {
                  "CatalogId": {"Ref": "AWS::AccountId"}, "DatabaseName": {"Ref": "Database"},
                  "TableName": {"Ref": "Table"}, "Type": "%s",
                  "TableOptimizerConfiguration": {"RoleArn": "%s", %s}}}""".formatted(type, ROLE, configuration);
    }

    private static String template(String more) {
        return "{\"Resources\": {" + TABLE + more + "}, \"Outputs\": {\"Ref\": {\"Value\": {\"Ref\": \"Optimizer\"}}}}";
    }
}
