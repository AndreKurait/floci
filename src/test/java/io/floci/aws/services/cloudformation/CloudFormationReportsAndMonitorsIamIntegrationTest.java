package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CostAndUsageReportFixtures;
import io.floci.aws.testing.DataExportFixtures;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/** A stack changes, tags and deletes one of these resources only for who may do that to this very one. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationReportsAndMonitorsIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String TAGS = ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]";

    private final String name = "n-" + suffix;

    @Test
    void anAppMonitor() {
        String properties = "\"Name\": \"%s\", \"Domain\": \"%s.example.com\"%s";
        onlyThisOne("AWS::RUM::AppMonitor", arn("rum", "appmonitor/"), "rum:CreateAppMonitor", "rum:UpdateAppMonitor",
                "rum:TagResource", "rum:DeleteAppMonitor", properties);
        // The policy's own right is not the one to change the monitor.
        deploy("CreateStack", root, template("AWS::RUM::AppMonitor", properties, "a", ""), "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow("rum:PutResourcePolicy", "rum:DeleteResourcePolicy")),
                template("AWS::RUM::AppMonitor", properties, "b", ""), "rum:UpdateAppMonitor");
        String policy = ", \"ResourcePolicy\": {\"PolicyDocument\": \"{\\\"Statement\\\":[]}\"}";
        assertUpdateRefused(caller(STACKS_ONLY, allow("rum:UpdateAppMonitor")),
                template("AWS::RUM::AppMonitor", properties, "a", policy), "rum:PutResourcePolicy");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("rum:PutResourcePolicy")),
                template("AWS::RUM::AppMonitor", properties, "a", policy), "UPDATE_COMPLETE");
        deleteStack(root);
    }

    @Test
    void aCostReport() {
        String bucket = name + "-reports";
        EnforcementFixtures.createBucketWithPolicy(cleanup, port(), auth(account, "s3"), bucket,
                CostAndUsageReportFixtures.bucketPolicy(bucket, account));
        onlyThisOne("AWS::CUR::ReportDefinition", arn("cur", "definition/"), "cur:PutReportDefinition",
                "cur:ModifyReportDefinition", "cur:TagResource", "cur:DeleteReportDefinition", """
                "ReportName": "%s", "TimeUnit": "DAILY", "S3Region": "us-east-1",
                "ReportVersioning": "CREATE_NEW_REPORT", "Compression": "Parquet", "Format": "Parquet",
                "RefreshClosedReports": false, "S3Prefix": "%s"%s, "S3Bucket": \"""" + bucket + "\"");
    }

    @Test
    void aDataExport() {
        String type = "AWS::BCMDataExports::Export";
        String bucket = name + "-exports";
        EnforcementFixtures.createBucketWithPolicy(cleanup, port(), auth(account, "s3"), bucket,
                DataExportFixtures.bucketPolicy(bucket, account));
        String properties = """
                "Export": {"Name": "%s", "Description": "%s", "DataQuery": {"QueryStatement": "SELECT line_item_usage_amount FROM COST_AND_USAGE_REPORT"},
                  "RefreshCadence": {"Frequency": "SYNCHRONOUS"}, "DestinationConfigurations": {"S3Destination": {
                    "S3Prefix": "p", "S3Region": "us-east-1", "S3OutputConfigurations": {
                      "Compression": "PARQUET", "Format": "PARQUET", "OutputType": "CUSTOM",
                      "Overwrite": "OVERWRITE_REPORT"}, "S3Bucket": \"""" + bucket + "\"}}}%s";
        String tables = "arn:aws:bcm-data-exports:us-east-1:" + account + ":table/";
        String table = tables + "COST_AND_USAGE_REPORT";
        String create = "bcm-data-exports:CreateExport";
        String first = template(type, properties, "a", "");
        String exports = "arn:aws:bcm-data-exports:us-east-1:" + account + ":export/";
        // A create is checked on every export, as AWS refuses it, and on the table its query selects from; an update is
        // of the export and of that table.
        assertCreateRefused(caller(STACKS_ONLY, statement("Allow", create, tables + "FOCUS_1_2_AWS"),
                statement("Allow", create, exports + "*")), first, create, table);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, statement("Allow", create, table),
                statement("Allow", create, exports + "one")), first, create, exports + "*");
        deleteStack(root);
        // An export of this table needs an action of CUR too, before anything is made.
        String put = "cur:PutReportDefinition";
        String makes = statement("Allow", create, exports + "*") + "," + statement("Allow", create, table);
        assertCreateRefused(caller(STACKS_ONLY, makes), first, put, "*");
        cfnExports().body(not(containsString(name)));
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, makes, statement("Allow", put, "*"), statement("Deny", put, "*")),
                first, put, "*");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, makes, statement("Allow", put, "*")), first, "CREATE_COMPLETE");
        // So does a change of it, and nothing is changed without that action.
        String update = "bcm-data-exports:UpdateExport";
        String export = arn("bcm-data-exports", "export/");
        String second = template(type, properties, "b", "");
        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", update, export), statement("Allow", update, table)),
                second, put);
        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", update, "*"), statement("Allow", put, "*"),
                statement("Deny", put, "*")), second, put);
        deleteStack(root);
        String focus = "FOCUS_1_2_AWS";
        deploy("CreateStack", caller(STACKS_ONLY, statement("Allow", create, exports + "*"),
                statement("Allow", create, tables + focus)), first.replace("COST_AND_USAGE_REPORT", focus),
                "CREATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", update, export),
                statement("Allow", update, tables + focus)), second.replace("COST_AND_USAGE_REPORT", focus),
                "UPDATE_COMPLETE");
        deleteStack(root);
        onlyThisOne(type, export, null, List.of(statement("Allow", update, table), statement("Allow", put, "*")),
                update, "bcm-data-exports:TagResource", "bcm-data-exports:DeleteExport", properties);
    }

    @Test
    void anEventIntegration() {
        onlyThisOne("AWS::AppIntegrations::EventIntegration", arn("app-integrations", "event-integration/"), null,
                "app-integrations:UpdateEventIntegration", "app-integrations:TagResource",
                "app-integrations:DeleteEventIntegration", """
                "Name": "%s", "EventBridgeBus": "default", "EventFilter": {"Source": "aws.partner/example.com"},
                "Description": "%s"%s""");
    }

    @Test
    void aFaceCollection() {
        String type = "AWS::Rekognition::Collection";
        String properties = "\"CollectionId\": \"%s\"%3$s";
        String arn = arn("rekognition", "collection/");
        deploy("CreateStack", root, template(type, properties, "", ""), "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", "rekognition:TagResource", arn + "-2")),
                template(type, properties, "", TAGS), "rekognition:TagResource");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "rekognition:TagResource", arn)),
                template(type, properties, "", TAGS), "UPDATE_COMPLETE");
        assertDeleteRefused(caller(STACKS_ONLY, statement("Allow", "rekognition:DeleteCollection", arn + "-2")));
        deleteStack(caller(STACKS_ONLY, statement("Allow", "rekognition:DeleteCollection", arn)));
    }

    @Test
    void aJobTemplate() {
        String type = "AWS::EMRContainers::JobTemplate";
        String properties = """
                "Name": "%s", "JobTemplateData": {"ExecutionRoleArn": "arn:aws:iam::123456789012:role/job",
                  "ReleaseLabel": "%s", "JobDriver": {"SparkSubmitJobDriver": {"EntryPoint": "s3://b/app.py"}}}%s""";
        assertCreateRefused(caller(STACKS_ONLY, allow("emr-containers:DeleteJobTemplate")),
                template(type, properties, "emr-7.0.0-latest", ""), "emr-containers:CreateJobTemplate", "Create");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("emr-containers:CreateJobTemplate")),
                template(type, properties, "emr-7.0.0-latest", ""), "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow("emr-containers:DeleteJobTemplate")),
                template(type, properties, "emr-7.1.0-latest", ""), "emr-containers:CreateJobTemplate");
        assertDeleteRefused(caller(STACKS_ONLY, statement("Allow", "emr-containers:DeleteJobTemplate",
                "arn:aws:emr-containers:us-east-1:" + account + ":/jobtemplates/other")));
        deleteStack(caller(STACKS_ONLY, statement("Allow", "emr-containers:DeleteJobTemplate",
                "arn:aws:emr-containers:us-east-1:" + account + ":/jobtemplates/*")));
    }

    private ValidatableResponse cfnExports() {
        return given().header("Authorization", auth(account, "bcm-data-exports"))
                .header("X-Amz-Target", "AWSBillingAndCostManagementDataExports.ListExports")
                .contentType("application/x-amz-json-1.1").body("{}").post("/").then().statusCode(200);
    }

    private String arn(String service, String prefix) {
        return "arn:aws:" + service + ":us-east-1:" + account + ":" + prefix + name;
    }

    /** {@code properties} takes the name, a value an update changes, and the tags; null for a create on any ARN. */
    private void onlyThisOne(String type, String arn, String create, String update, String tag, String delete,
                             String properties) {
        onlyThisOne(type, arn, create, List.of(), update, tag, delete, properties);
    }

    /** {@code beside} are the statements an update needs beside the one allowing it on the resource's own ARN. */
    private void onlyThisOne(String type, String arn, String create, List<String> beside, String update, String tag,
                             String delete, String properties) {
        String first = template(type, properties, "a", "");
        String tagged = template(type, properties, "b", TAGS);
        if (create != null) {
            assertCreateRefused(caller(STACKS_ONLY, statement("Allow", create, arn + "-2")), first, create, arn);
            deleteStack(root);
        }
        deploy("CreateStack", create == null ? root : caller(STACKS_ONLY, statement("Allow", create, arn)), first,
                "CREATE_COMPLETE");
        String others = beside.stream().map(other -> "," + other).collect(Collectors.joining());
        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", update, arn + "-2") + others),
                template(type, properties, "b", ""), update);
        if (!beside.isEmpty()) {
            assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", update, arn)),
                    template(type, properties, "b", ""), update);
        }
        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", update, arn) + others,
                statement("Allow", tag, arn + "-2")), tagged, tag);
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", update, arn) + others,
                statement("Allow", tag, arn)), tagged, "UPDATE_COMPLETE");
        assertDeleteRefused(caller(STACKS_ONLY, statement("Allow", delete, arn + "-2")));
        deleteStack(caller(STACKS_ONLY, statement("Allow", delete, arn)));
    }

    private String template(String type, String properties, String value, String tags) {
        return resource(type, properties.formatted(name, value, tags));
    }

    private void assertUpdateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private void assertDeleteRefused(Map<String, String> caller) {
        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
    }
}
