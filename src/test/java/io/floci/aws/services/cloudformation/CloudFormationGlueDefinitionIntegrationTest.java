package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.Connection;
import software.amazon.awssdk.services.glue.model.Crawler;
import software.amazon.awssdk.services.glue.model.CsvClassifier;
import software.amazon.awssdk.services.glue.model.EntityNotFoundException;
import software.amazon.awssdk.services.glue.model.GetCustomEntityTypeResponse;
import software.amazon.awssdk.services.glue.model.GetDataQualityRulesetResponse;
import software.amazon.awssdk.services.glue.model.Job;
import software.amazon.awssdk.services.glue.model.S3Encryption;
import software.amazon.awssdk.services.glue.model.Trigger;
import software.amazon.awssdk.services.glue.model.Workflow;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The {@code AWS::Glue::*} types that are named definitions, such as a job or a crawler, through the AWS SDK. */
@QuarkusTest
class CloudFormationGlueDefinitionIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String KEPT = """
            {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""";
    private static final List<String> TYPES = List.of("Classifier", "Connection", "Crawler", "CustomEntityType",
            "DataQualityRuleset", "Job", "SecurityConfiguration", "Trigger", "Workflow");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-glue");

    @Test
    void definitionsAreMadeChangedAndRemovedWithTheStack() {
        Stack created = stack.create(template("old", ""));
        for (String type : TYPES) {
            assertEquals(stack.name() + "-" + type, output(created, type));
        }
        assertDefinitions("old");
        assertEquals("a database", glue().getConnection(request -> request.name(name("Connection"))).connection()
                .description());
        glue().tagResource(request -> request.resourceArn(arn("job", "Job")).tagsToAdd(Map.of("owner", "ops")));

        stack.update(template("new", CfnStackWaits.failingResourceAfter("Trigger")), "UPDATE_ROLLBACK_COMPLETE");
        assertDefinitions("old");
        assertEquals("a database", glue().getConnection(request -> request.name(name("Connection"))).connection()
                .description());
        assertEquals(Map.of("stage", "old", "owner", "ops"), tags("job", "Job"));

        stack.update(template("new", ""), "UPDATE_COMPLETE");
        assertDefinitions("new");
        assertEquals(Map.of("stage", "new", "owner", "ops"), tags("job", "Job"));
        assertNull(glue().getConnection(request -> request.name(name("Connection"))).connection().description());

        stack.update(KEPT, "UPDATE_COMPLETE");
        assertAll(gone(() -> csv()), gone(() -> connection()), gone(() -> crawler()), gone(() -> entityType()),
                gone(() -> ruleset()), gone(() -> job(name("Job"))), gone(() -> encryption()), gone(() -> trigger()),
                gone(() -> workflow()));
    }

    /** What a template drops stays or goes as Glue's own update does it, and another name replaces the job. */
    @Test
    void aJobWithoutANameGetsOneAndKeepsWhatGlueChoseForIt() {
        String first = output(stack.create(jobTemplate("\"Description\": \"first\", \"GlueVersion\": \"4.0\"")), "Job");
        assertThat(first, startsWith(stack.name() + "-Job-"));
        assertEquals("first", job(first).description());

        stack.update(jobTemplate("\"MaxRetries\": 2"), "UPDATE_COMPLETE");
        Job updated = job(first);
        assertNull(updated.description());
        assertEquals(2, updated.maxRetries());
        assertEquals("4.0", updated.glueVersion());
        assertEquals(2880, updated.timeout());

        String named = stack.name() + "-named";
        assertEquals(named, output(stack.update(jobTemplate("\"Name\": \"" + named + "\""), "UPDATE_COMPLETE"), "Job"));
        assertNull(job(named).maxRetries());
        assertThrows(EntityNotFoundException.class, () -> job(first));
    }

    private void assertDefinitions(String stage) {
        boolean old = "old".equals(stage);
        assertEquals(List.of("id", stage), csv().header());
        assertEquals(old ? "," : ";", csv().delimiter());
        assertEquals(Map.of("KAFKA_BOOTSTRAP_SERVERS", stage + ":9092"), connection().connectionPropertiesAsStrings());
        Crawler crawler = crawler();
        assertEquals("s3://" + stage + "/data", crawler.targets().s3Targets().getFirst().path());
        assertEquals(old ? "cron(0 1 * * ? *)" : "cron(0 2 * * ? *)", crawler.schedule().scheduleExpression());
        assertEquals("LOG", crawler.schemaChangePolicy().deleteBehaviorAsString());
        assertEquals("[A-Z]{" + (old ? 3 : 4) + "}", entityType().regexString());
        assertEquals(List.of(stage), entityType().contextWords());
        assertEquals("Rules = [ RowCount > " + (old ? 1 : 2) + " ]", ruleset().ruleset());
        assertEquals("events", ruleset().targetTable().tableName());
        Job job = job(name("Job"));
        assertEquals("s3://" + stage + "/job.py", job.command().scriptLocation());
        assertEquals(Map.of("--stage", stage), job.defaultArguments());
        assertEquals("arn:aws:iam::" + ACCOUNT + ":role/glue", job.role());
        assertEquals(old ? "SSE-S3" : "DISABLED", encryption().s3EncryptionModeAsString());
        Trigger trigger = trigger();
        assertEquals(name("Workflow"), trigger.workflowName());
        assertEquals(name("Job"), trigger.actions().getFirst().jobName());
        assertEquals(Map.of("--from", stage), trigger.actions().getFirst().arguments());
        assertEquals(Map.of("stage", stage), workflow().defaultRunProperties());
        assertEquals(stage, tags("trigger", "Trigger").get("stage"));
        assertEquals(stage, tags("crawler", "Crawler").get("stage"));
        assertEquals(stage, tags("connection", "Connection").get("stage"));
        assertEquals(stage, tags("workflow", "Workflow").get("stage"));
        assertEquals(stage, tags("dataQualityRuleset", "DataQualityRuleset").get("stage"));
        assertEquals(stage, tags("customEntityType", "CustomEntityType").get("stage"));
    }

    private static Executable gone(Executable read) {
        return () -> assertThrows(EntityNotFoundException.class, read);
    }

    private String template(String stage, String more) {
        boolean old = "old".equals(stage);
        String template = """
                {"Resources": {
                  "Classifier": {"Type": "AWS::Glue::Classifier", "Properties": {"CsvClassifier": {
                    "Name": "@-Classifier", "Delimiter": "%2$s", "ContainsHeader": "PRESENT",
                    "Header": ["id", "%1$s"]}}},
                  "Connection": {"Type": "AWS::Glue::Connection", "Properties": {
                    "CatalogId": {"Ref": "AWS::AccountId"}, "ConnectionInput": {"Name": "@-Connection", %3$s
                      "ConnectionType": "KAFKA",
                      "ConnectionProperties": {"KAFKA_BOOTSTRAP_SERVERS": "%1$s:9092"}}, "Tags": {"stage": "%1$s"}}},
                  "Crawler": {"Type": "AWS::Glue::Crawler", "Properties": {"Name": "@-Crawler",
                    "Role": "arn:aws:iam::000000000000:role/glue", "DatabaseName": "events",
                    "Targets": {"S3Targets": [{"Path": "s3://%1$s/data"}]},
                    "SchemaChangePolicy": {"DeleteBehavior": "LOG", "UpdateBehavior": "LOG"},
                    "Schedule": {"ScheduleExpression": "cron(0 %4$s * * ? *)"}, "Tags": {"stage": "%1$s"}}},
                  "CustomEntityType": {"Type": "AWS::Glue::CustomEntityType", "Properties": {
                    "Name": "@-CustomEntityType", "RegexString": "[A-Z]{%5$s}", "ContextWords": ["%1$s"],
                    "Tags": {"stage": "%1$s"}}},
                  "DataQualityRuleset": {"Type": "AWS::Glue::DataQualityRuleset", "Properties": {
                    "Name": "@-DataQualityRuleset", "Ruleset": "Rules = [ RowCount > %4$s ]",
                    "TargetTable": {"DatabaseName": "events", "TableName": "events"}, "Tags": {"stage": "%1$s"}}},
                  "Job": {"Type": "AWS::Glue::Job", "Properties": {"Name": "@-Job",
                    "Role": "arn:aws:iam::000000000000:role/glue",
                    "Command": {"Name": "glueetl", "ScriptLocation": "s3://%1$s/job.py"},
                    "DefaultArguments": {"--stage": "%1$s"}, "Tags": {"stage": "%1$s"}}},
                  "SecurityConfiguration": {"Type": "AWS::Glue::SecurityConfiguration", "Properties": {
                    "Name": "@-SecurityConfiguration", "EncryptionConfiguration": {
                      "S3Encryptions": [{"S3EncryptionMode": "%6$s"}]}}},
                  "Trigger": {"Type": "AWS::Glue::Trigger", "Properties": {"Name": "@-Trigger", "Type": "ON_DEMAND",
                    "WorkflowName": {"Ref": "Workflow"},
                    "Actions": [{"JobName": {"Ref": "Job"}, "Arguments": {"--from": "%1$s"}}],
                    "Tags": {"stage": "%1$s"}}},
                  "Workflow": {"Type": "AWS::Glue::Workflow", "Properties": {"Name": "@-Workflow",
                    "DefaultRunProperties": {"stage": "%1$s"}, "Tags": {"stage": "%1$s"}}}%7$s},
                 "Outputs": {%8$s}}
                """.formatted(stage, old ? "," : ";", old ? "\"Description\": \"a database\"," : "", old ? 1 : 2,
                old ? 3 : 4, old ? "SSE-S3" : "DISABLED", more, String.join(",", TYPES.stream()
                        .map(type -> "\"%1$s\": {\"Value\": {\"Ref\": \"%1$s\"}}".formatted(type)).toList()));
        return template.replace("@", stack.name());
    }

    private static String jobTemplate(String properties) {
        return """
                {"Resources": {"Job": {"Type": "AWS::Glue::Job", "Properties": {"Role": "glue",
                    "Command": {"Name": "glueetl", "ScriptLocation": "s3://scripts/job.py"}, %s}}},
                 "Outputs": {"Job": {"Value": {"Ref": "Job"}}}}
                """.formatted(properties);
    }

    private String name(String logicalId) {
        return stack.name() + "-" + logicalId;
    }

    private String arn(String kind, String logicalId) {
        return "arn:aws:glue:us-east-1:" + ACCOUNT + ":" + kind + "/" + name(logicalId);
    }

    private Map<String, String> tags(String kind, String logicalId) {
        return glue().getTags(request -> request.resourceArn(arn(kind, logicalId))).tags();
    }

    private CsvClassifier csv() {
        return glue().getClassifier(request -> request.name(name("Classifier"))).classifier().csvClassifier();
    }

    private Connection connection() {
        return glue().getConnection(request -> request.name(name("Connection"))).connection();
    }

    private Crawler crawler() {
        return glue().getCrawler(request -> request.name(name("Crawler"))).crawler();
    }

    private GetCustomEntityTypeResponse entityType() {
        return glue().getCustomEntityType(request -> request.name(name("CustomEntityType")));
    }

    private GetDataQualityRulesetResponse ruleset() {
        return glue().getDataQualityRuleset(request -> request.name(name("DataQualityRuleset")));
    }

    private Job job(String jobName) {
        return glue().getJob(request -> request.jobName(jobName)).job();
    }

    private S3Encryption encryption() {
        return glue().getSecurityConfiguration(request -> request.name(name("SecurityConfiguration")))
                .securityConfiguration().encryptionConfiguration().s3Encryption().getFirst();
    }

    private Trigger trigger() {
        return glue().getTrigger(request -> request.name(name("Trigger"))).trigger();
    }

    private Workflow workflow() {
        return glue().getWorkflow(request -> request.name(name("Workflow"))).workflow();
    }

    private GlueClient glue() {
        return stack.client(GlueClient.builder());
    }
}
