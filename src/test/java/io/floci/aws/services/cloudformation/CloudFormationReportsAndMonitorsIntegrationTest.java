package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.appintegrations.AppIntegrationsService;
import io.floci.aws.services.appintegrations.model.EventIntegration;
import io.floci.aws.services.bcmdataexports.BcmDataExportsService;
import io.floci.aws.services.bcmdataexports.model.Export;
import io.floci.aws.services.cur.CurService;
import io.floci.aws.services.cur.model.ReportDefinition;
import io.floci.aws.services.emrcontainers.EmrContainersService;
import io.floci.aws.services.rekognition.RekognitionCollectionService;
import io.floci.aws.services.rum.RumDataService;
import io.floci.aws.services.rum.RumService;
import io.floci.aws.services.rum.model.AppMonitor;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** App monitors, cost reports and exports, event integrations, face collections and job templates that stacks make. */
@QuarkusTest
class CloudFormationReportsAndMonitorsIntegrationTest {

    private static final String ACCOUNT = "639485271605";
    private static final String REGION = Region.US_EAST_1.id();

    @Inject
    RumService rum;
    @Inject
    RumDataService rumData;
    @Inject
    CurService cur;
    @Inject
    BcmDataExportsService exports;
    @Inject
    AppIntegrationsService integrations;
    @Inject
    RekognitionCollectionService collections;
    @Inject
    EmrContainersService emrContainers;

    private final String stack = "reports-" + UUID.randomUUID().toString().substring(0, 8);

    @Test
    void anAppMonitorFollowsTheTemplate() {
        String first = """
                "Name": "%s", "Domain": "a.example.com", "CwLogEnabled": false,
                "AppMonitorConfiguration": {"SessionSampleRate": 0.5, "MetricDestinations": [
                  {"Destination": "CloudWatch", "MetricDefinitions": [{"Name": "JsErrorCount"}]}]},
                "ResourcePolicy": {"PolicyDocument": "{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[]}"},
                "Tags": [{"Key": "step", "Value": "one"}, {"Key": "dropped", "Value": "x"}]""".formatted(stack);
        String second = """
                "Name": "%s", "DomainList": ["b.example.com"], "CwLogEnabled": true,
                "AppMonitorConfiguration": {"SessionSampleRate": 1},
                "Tags": [{"Key": "step", "Value": "two"}]""".formatted(stack);
        follow("AWS::RUM::AppMonitor", "Id", first, second, (created, step) -> {
            AppMonitor held = callIn(() -> rum.getAppMonitor(REGION, stack));
            assertEquals(stack, output(created, "Ref"));
            assertEquals(held.getId(), output(created, "Att"));
            boolean one = "one".equals(step);
            assertEquals(one, callIn(() -> rumData.heldResourcePolicy(REGION, stack)) != null);
            assertEquals(one ? "a.example.com" : null, held.getDomain());
            assertEquals(one ? null : List.of("b.example.com"), held.getDomainList());
            assertEquals(one ? 0.5 : 1.0, held.getAppMonitorConfiguration().path("SessionSampleRate").doubleValue());
            assertEquals(one ? Map.of("step", "one", "dropped", "x") : Map.of("step", "two"),
                    StackTags.others(held.getTags()));
        });
        assertThrows(AwsException.class, () -> callIn(() -> rum.getAppMonitor(REGION, stack)));
    }

    @Test
    void aCostReportFollowsTheTemplate() {
        String report = """
                "ReportName": "%s", "TimeUnit": "DAILY", "S3Region": "us-east-1", "S3Bucket": "%s",
                "ReportVersioning": "CREATE_NEW_REPORT", "Compression": "Parquet", "Format": "Parquet",
                "S3Prefix": "%s", "RefreshClosedReports": %s, "Tags": [{"Key": "step", "Value": "%s"}]""";
        follow("AWS::CUR::ReportDefinition", null, report.formatted(stack, stack, "a", true, "one"),
                report.formatted(stack, stack, "b", false, "two"), (created, step) -> {
                    ReportDefinition held = callIn(() -> cur.reportDefinition(stack, REGION));
                    assertEquals(stack, output(created, "Ref"));
                    assertEquals("one".equals(step) ? "a" : "b", held.getS3Prefix());
                    assertEquals(Map.of("step", step), StackTags.others(held.getTags()));
                });
        assertThrows(AwsException.class, () -> callIn(() -> cur.reportDefinition(stack, REGION)));
    }

    @Test
    void aDataExportFollowsTheTemplate() {
        String export = """
                "Export": {"Name": "%s", "Description": "%s", "DataQuery": {"QueryStatement": "SELECT line_item_usage_amount FROM COST_AND_USAGE_REPORT",
                    "TableConfigurations": {"COST_AND_USAGE_REPORT": {"TIME_GRANULARITY": "DAILY"}}},
                  "RefreshCadence": {"Frequency": "SYNCHRONOUS"}, "DestinationConfigurations": {"S3Destination": {
                    "S3Bucket": "%s", "S3Prefix": "p", "S3Region": "us-east-1", "S3OutputConfigurations": {
                      "Compression": "PARQUET", "Format": "PARQUET", "OutputType": "CUSTOM",
                      "Overwrite": "OVERWRITE_REPORT"}}}},
                "Tags": [{"Key": "step", "Value": "%s"}]""";
        String arn = "arn:aws:bcm-data-exports:us-east-1:" + ACCOUNT + ":export/" + stack;
        follow("AWS::BCMDataExports::Export", "ExportArn", export.formatted(stack, "one", stack, "one"),
                export.formatted(stack, "two", stack, "two"), (created, step) -> {
                    assertEquals(arn, output(created, "Ref"));
                    assertEquals(arn, output(created, "Att"));
                    Export held = callIn(() -> exports.getExport(arn));
                    assertEquals(step, held.getDescription());
                    assertEquals(Map.of("step", step), StackTags.others(held.getResourceTags()));
                    assertEquals("DAILY", held.getDataQuery().getTableConfigurations()
                            .get("COST_AND_USAGE_REPORT").get("TIME_GRANULARITY"));
                });
        assertThrows(AwsException.class, () -> callIn(() -> exports.getExport(arn)));
    }

    /** AWS cannot rename an export, so another name is another one. */
    @Test
    void aDataExportOfAnotherNameTakesThePlaceOfTheFirst() {
        String export = """
                "Export": {"Name": "%s", "DataQuery": {"QueryStatement": "SELECT line_item_usage_amount FROM COST_AND_USAGE_REPORT"},
                  "RefreshCadence": {"Frequency": "SYNCHRONOUS"}, "DestinationConfigurations": {"S3Destination": {
                    "S3Bucket": "reports", "S3Prefix": "p", "S3Region": "us-east-1", "S3OutputConfigurations": {
                      "Compression": "PARQUET", "Format": "PARQUET", "OutputType": "CUSTOM",
                      "Overwrite": "OVERWRITE_REPORT"}}}}""";
        String type = "AWS::BCMDataExports::Export";
        String arn = "arn:aws:bcm-data-exports:us-east-1:" + ACCOUNT + ":export/" + stack;
        try (CloudFormationClient cfn = cfn()) {
            try {
                CfnStackWaits.createStack(cfn, stack, stackOf(type, "ExportArn", export.formatted(stack), ""),
                        "CREATE_COMPLETE");
                String renamed = export.formatted(stack + "-b");
                CfnStackWaits.updateStack(cfn, stack, stackOf(type, "ExportArn", renamed,
                        failingResourceAfter("Made")), "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(stack, callIn(() -> exports.getExport(arn)).getName());
                assertThrows(AwsException.class, () -> callIn(() -> exports.getExport(arn + "-b")));

                Stack updated = CfnStackWaits.updateStack(cfn, stack, stackOf(type, "ExportArn", renamed, ""),
                        "UPDATE_COMPLETE");
                assertEquals(arn + "-b", output(updated, "Ref"));
                assertEquals(stack + "-b", callIn(() -> exports.getExport(arn + "-b")).getName());
                assertThrows(AwsException.class, () -> callIn(() -> exports.getExport(arn)));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    /**
     * The table of an export stays what it was made with: a template that changes it is rolled back. So is any update
     * of an export stored with a table Floci refuses by now, and the rollback puts that export back as it was.
     */
    @Test
    void theTableOfADataExportStaysAndAnExportOfARefusedOneIsPutBack() {
        String export = """
                "Export": {"Name": "%s", "Description": "%s", "DataQuery": {"QueryStatement": "SELECT a FROM %s"},
                  "RefreshCadence": {"Frequency": "SYNCHRONOUS"}, "DestinationConfigurations": {"S3Destination": {
                    "S3Bucket": "reports", "S3Prefix": "p", "S3Region": "us-east-1", "S3OutputConfigurations": {
                      "Compression": "PARQUET", "Format": "PARQUET", "OutputType": "CUSTOM",
                      "Overwrite": "OVERWRITE_REPORT"}}}}""";
        String type = "AWS::BCMDataExports::Export";
        String arn = "arn:aws:bcm-data-exports:us-east-1:" + ACCOUNT + ":export/" + stack;
        try (CloudFormationClient cfn = cfn()) {
            try {
                CfnStackWaits.createStack(cfn, stack, stackOf(type, "ExportArn",
                        export.formatted(stack, "one", "FOCUS_1_2_AWS"), ""), "CREATE_COMPLETE");
                CfnStackWaits.updateStack(cfn, stack, stackOf(type, "ExportArn",
                        export.formatted(stack, "two", "COST_AND_USAGE_REPORT"), ""), "UPDATE_ROLLBACK_COMPLETE");
                assertHeld(arn, "one", "SELECT a FROM FOCUS_1_2_AWS");

                Export stored = callIn(() -> exports.getExport(arn));
                stored.getDataQuery().setQueryStatement("SELECT a FROM focus_1_2_aws");
                RequestScopes.runAs(ACCOUNT, REGION, () -> exports.putBack(arn, stored));
                CfnStackWaits.updateStack(cfn, stack, stackOf(type, "ExportArn",
                        export.formatted(stack, "two", "FOCUS_1_2_AWS"), ""), "UPDATE_ROLLBACK_COMPLETE");
                assertHeld(arn, "one", "SELECT a FROM focus_1_2_aws");
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    private void assertHeld(String arn, String description, String query) {
        Export held = callIn(() -> exports.getExport(arn));
        assertEquals(description, held.getDescription());
        assertEquals(query, held.getDataQuery().getQueryStatement());
    }

    @Test
    void anEventIntegrationFollowsTheTemplate() {
        String fixed = """
                "Name": "%s", "EventBridgeBus": "default", "EventFilter": {"Source": "aws.partner/example.com"}
                """.formatted(stack);
        follow("AWS::AppIntegrations::EventIntegration", "EventIntegrationArn", fixed,
                fixed + ", \"Description\": \"two\", \"Tags\": [{\"Key\": \"step\", \"Value\": \"two\"}]",
                (created, step) -> {
                    EventIntegration held = callIn(() -> integrations.getEventIntegration(stack, REGION));
                    assertEquals(stack, output(created, "Ref"));
                    assertEquals(held.getEventIntegrationArn(), output(created, "Att"));
                    if ("one".equals(step)) {
                        assertNull(held.getDescription());
                        assertEquals(Map.of(), StackTags.others(held.getTags()));
                    } else {
                        assertEquals("two", held.getDescription());
                        assertEquals(Map.of("step", "two"), StackTags.others(held.getTags()));
                    }
                });
        assertThrows(AwsException.class, () -> callIn(() -> integrations.getEventIntegration(stack, REGION)));
    }

    @Test
    void aFaceCollectionFollowsTheTemplate() {
        String collection = "\"CollectionId\": \"%s\", \"Tags\": [{\"Key\": \"step\", \"Value\": \"%s\"}]";
        String arn = "arn:aws:rekognition:us-east-1:" + ACCOUNT + ":collection/" + stack;
        follow("AWS::Rekognition::Collection", "Arn", collection.formatted(stack, "one"),
                collection.formatted(stack, "two"), (created, step) -> {
                    assertEquals(stack, output(created, "Ref"));
                    assertEquals(arn, output(created, "Att"));
                    assertEquals(Map.of("step", step), StackTags.others(callIn(() -> collections.storedTags(arn))));
                });
        assertEquals(Map.of(), StackTags.others(callIn(() -> collections.storedTags(arn))));
    }

    @Test
    void aChangedJobTemplateIsAnotherOne() {
        String template = """
                "Name": "%s", "JobTemplateData": {"ExecutionRoleArn": "arn:aws:iam::%s:role/job",
                  "ReleaseLabel": "emr-7.0.0-latest", "JobDriver": {"SparkSubmitJobDriver": {
                    "EntryPoint": "s3://b/app.py", "EntryPointArguments": ["${Day}"]}},
                  "ConfigurationOverrides": {"ApplicationConfiguration": [
                    {"Classification": "spark-defaults", "Properties": {"spark.Driver.memory": "%s"}}]},
                  "ParameterConfiguration": {"Day": {"Type": "STRING", "DefaultValue": "today"}}},
                "Tags": [{"Key": "step", "Value": "x"}]""";
        String type = "AWS::EMRContainers::JobTemplate";
        try (CloudFormationClient cfn = cfn()) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack,
                        stackOf(type, "Id", template.formatted(stack, ACCOUNT, "1g"), ""), "CREATE_COMPLETE");
                String id = output(created, "Att");
                assertEquals(id, AwsArnUtils.afterLastSlash(output(created, "Ref")));
                JsonNode held = jobTemplate(id);
                assertEquals("STRING", held.at("/jobTemplateData/parameterConfiguration/Day/type").stringValue());
                assertEquals("today",
                        held.at("/jobTemplateData/parameterConfiguration/Day/defaultValue").stringValue());
                assertEquals("1g", memory(held));

                String changed = template.formatted(stack, ACCOUNT, "2g");
                Stack undone = CfnStackWaits.updateStack(cfn, stack,
                        stackOf(type, "Id", changed, failingResourceAfter("Made")), "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(id, output(undone, "Att"));
                assertEquals("1g", memory(jobTemplate(id)));

                Stack updated = CfnStackWaits.updateStack(cfn, stack, stackOf(type, "Id", changed, ""),
                        "UPDATE_COMPLETE");
                assertNotEquals(id, output(updated, "Att"));
                assertEquals("2g", memory(jobTemplate(output(updated, "Att"))));
                assertThrows(AwsException.class, () -> jobTemplate(id));
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    private static String memory(JsonNode template) {
        return template.at("/jobTemplateData/configurationOverrides/applicationConfiguration/0/properties")
                .path("spark.Driver.memory").stringValue(null);
    }

    private JsonNode jobTemplate(String id) {
        return callIn(() -> emrContainers.describeJobTemplate(id)).path("jobTemplate");
    }

    private interface Check {
        void check(Stack stack, String step);
    }

    /**
     * The step "one" after the create and after an update to {@code second} that fails, and "two" after one that
     * does not; a second stack does not get a resource of the same name, and leaves the first one's.
     */
    private void follow(String type, String attribute, String first, String second, Check check) {
        String other = stack + "-2";
        try (CloudFormationClient cfn = cfn()) {
            try {
                check.check(CfnStackWaits.createStack(cfn, stack, stackOf(type, attribute, first, ""),
                        "CREATE_COMPLETE"), "one");
                Stack undone = CfnStackWaits.updateStack(cfn, stack,
                        stackOf(type, attribute, second, failingResourceAfter("Made")), "UPDATE_ROLLBACK_COMPLETE");
                check.check(undone, "one");
                Stack updated = CfnStackWaits.updateStack(cfn, stack, stackOf(type, attribute, second, ""),
                        "UPDATE_COMPLETE");
                check.check(updated, "two");

                CfnStackWaits.createStack(cfn, other, stackOf(type, attribute, first, ""), "ROLLBACK_COMPLETE");
                CfnStackWaits.deleteStack(cfn, other);
                check.check(updated, "two");
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    private static String stackOf(String type, String attribute, String properties, String more) {
        String att = attribute == null ? ""
                : ", \"Att\": {\"Value\": {\"Fn::GetAtt\": [\"Made\", \"" + attribute + "\"]}}";
        return "{\"Resources\": {\"Made\": {\"Type\": \"" + type + "\", \"Properties\": {" + properties + "}}" + more
                + "}, \"Outputs\": {\"Ref\": {\"Value\": {\"Ref\": \"Made\"}}" + att + "}}";
    }

    private static <T> T callIn(Supplier<T> read) {
        return RequestScopes.callAs(ACCOUNT, REGION, read::get);
    }

    private static CloudFormationClient cfn() {
        return AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
    }
}
