package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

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
        deleteStack(root);
    }

    @Test
    void aCostReport() {
        onlyThisOne("AWS::CUR::ReportDefinition", arn("cur", "definition/"), "cur:PutReportDefinition",
                "cur:ModifyReportDefinition", "cur:TagResource", "cur:DeleteReportDefinition", """
                "ReportName": "%s", "TimeUnit": "DAILY", "S3Region": "us-east-1", "S3Bucket": "reports",
                "ReportVersioning": "CREATE_NEW_REPORT", "Compression": "Parquet", "Format": "Parquet",
                "RefreshClosedReports": false, "S3Prefix": "%s"%s""");
    }

    @Test
    void aDataExport() {
        onlyThisOne("AWS::BCMDataExports::Export", arn("bcm-data-exports", "export/"), null,
                "bcm-data-exports:UpdateExport", "bcm-data-exports:TagResource", "bcm-data-exports:DeleteExport", """
                "Export": {"Name": "%s", "Description": "%s", "DataQuery": {"QueryStatement": "SELECT 1"},
                  "RefreshCadence": {"Frequency": "SYNCHRONOUS"}, "DestinationConfigurations": {"S3Destination": {
                    "S3Bucket": "reports", "S3Prefix": "p", "S3Region": "us-east-1", "S3OutputConfigurations": {
                      "Compression": "PARQUET", "Format": "PARQUET", "OutputType": "CUSTOM",
                      "Overwrite": "OVERWRITE_REPORT"}}}}%s""");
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

    private String arn(String service, String prefix) {
        return "arn:aws:" + service + ":us-east-1:" + account + ":" + prefix + name;
    }

    /** {@code properties} takes the name, a value an update changes, and the tags; null for a create on any ARN. */
    private void onlyThisOne(String type, String arn, String create, String update, String tag, String delete,
                             String properties) {
        String first = template(type, properties, "a", "");
        String tagged = template(type, properties, "b", TAGS);
        if (create != null) {
            assertCreateRefused(caller(STACKS_ONLY, statement("Allow", create, arn + "-2")), first, create, arn);
            deleteStack(root);
        }
        deploy("CreateStack", create == null ? root : caller(STACKS_ONLY, statement("Allow", create, arn)), first,
                "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", update, arn + "-2")),
                template(type, properties, "b", ""), update);
        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", update, arn), statement("Allow", tag, arn + "-2")),
                tagged, tag);
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", update, arn), statement("Allow", tag, arn)),
                tagged, "UPDATE_COMPLETE");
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
