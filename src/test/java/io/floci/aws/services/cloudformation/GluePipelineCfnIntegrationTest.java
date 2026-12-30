package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.GlueRequests;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.Crawler;
import software.amazon.awssdk.services.glue.model.Job;
import software.amazon.awssdk.services.glue.model.Trigger;
import software.amazon.awssdk.services.glue.model.Workflow;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A stack with a pipeline of {@code AWS::Glue::Crawler}, {@code AWS::Glue::Job}, {@code AWS::Glue::Trigger} and
 * {@code AWS::Glue::Workflow}, read back through Glue.
 */
@QuarkusTest
class GluePipelineCfnIntegrationTest {

    private final String account = TestAccounts.randomId();

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-glue-pipeline", account);

    @Test
    void thePipelineIsMadeChangedReplacedAndRemovedWithTheStack() {
        Stack created = stack.create(template("old", "load", ""));
        assertEquals(Map.of("Crawl", "raw", "Load", "load", "Start", "daily", "Flow", "ingest"), references(created));
        assertHeld("old", "load");
        Instant made = workflow().createdOn();

        stack.update(template("new", "load", CfnStackWaits.failingResourceAfter("Trigger")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertHeld("old", "load");

        stack.update(template("new", "load", ""), "UPDATE_COMPLETE");
        assertHeld("new", "load");
        assertEquals(made, workflow().createdOn());

        Stack replaced = stack.update(template("new", "store", ""), "UPDATE_COMPLETE");
        assertEquals("store", references(replaced).get("Load"));
        assertHeld("new", "store");

        stack.delete();
        assertEquals(List.of(), glue().listJobs(request -> { }).jobNames());
        assertEquals(List.of(), glue().listCrawlers(request -> { }).crawlerNames());
        assertEquals(List.of(), glue().listTriggers(request -> { }).triggerNames());
        AwsSdkErrors.assertAwsError("EntityNotFoundException", 400,
                () -> glue().getWorkflow(request -> request.name("ingest")));
    }

    private void assertHeld(String stage, String jobName) {
        boolean changed = "new".equals(stage);
        Crawler crawler = glue().getCrawler(request -> request.name("raw")).crawler();
        assertEquals("s3://" + stage + "/raw", crawler.targets().s3Targets().getFirst().path());
        assertEquals(changed ? "raw_" : null, crawler.tablePrefix());
        assertEquals("cron(15 12 * * ? *)", crawler.schedule().scheduleExpression());
        assertEquals(Map.of("stage", stage), GlueRequests.tags(glue(), account, "crawler/raw"));

        assertEquals(List.of(jobName), glue().listJobs(request -> { }).jobNames());
        Job job = glue().getJob(request -> request.jobName(jobName)).job();
        assertEquals(Map.of("--stage", stage), job.defaultArguments());
        assertEquals(changed ? null : 2, job.maxRetries());
        assertEquals("5.0", job.glueVersion());
        assertEquals(Map.of("stage", stage), GlueRequests.tags(glue(), account, "job/" + jobName));

        Trigger trigger = glue().getTrigger(request -> request.name("daily")).trigger();
        assertEquals("ingest", trigger.workflowName());
        assertEquals(jobName, trigger.actions().getFirst().jobName());
        assertEquals(changed ? "cron(0 6 * * ? *)" : "cron(0 12 * * ? *)", trigger.schedule());
        assertEquals(changed ? "changed" : null, trigger.description());
        assertEquals("ACTIVATED", trigger.stateAsString());
        assertEquals(Map.of("stage", stage), GlueRequests.tags(glue(), account, "trigger/daily"));

        assertEquals(Map.of("stage", stage), workflow().defaultRunProperties());
        if (changed) {
            assertEquals(2, workflow().maxConcurrentRuns());
        } else {
            assertNull(workflow().maxConcurrentRuns());
        }
        assertEquals(Map.of("stage", stage), GlueRequests.tags(glue(), account, "workflow/ingest"));
    }

    private GlueClient glue() {
        return stack.client(GlueClient.builder());
    }

    private Workflow workflow() {
        return glue().getWorkflow(request -> request.name("ingest")).workflow();
    }

    private static Map<String, String> references(Stack stack) {
        return stack.outputs().stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue));
    }

    private static String template(String stage, String job, String more) {
        boolean changed = "new".equals(stage);
        return """
                {"Resources": {
                  "Crawler": {"Type": "AWS::Glue::Crawler", "Properties": {"Name": "raw", "Role": "service-role/glue",
                    "Targets": {"S3Targets": [{"Path": "s3://%1$s/raw"}]}, "Tags": {"stage": "%1$s"},
                    "Schedule": {"ScheduleExpression": "cron(15 12 * * ? *)"}%4$s}},
                  "Job": {"Type": "AWS::Glue::Job", "Properties": {"Name": "%2$s", "Role": "service-role/glue",
                    "GlueVersion": "5.0", "Command": {"Name": "glueetl", "ScriptLocation": "s3://scripts/load.py"},
                    "DefaultArguments": {"--stage": "%1$s"}, "Tags": {"stage": "%1$s"}%5$s}},
                  "Workflow": {"Type": "AWS::Glue::Workflow", "Properties": {"Name": "ingest",
                    "DefaultRunProperties": {"stage": "%1$s"}, "Tags": {"stage": "%1$s"}%6$s}},
                  "Trigger": {"Type": "AWS::Glue::Trigger", "Properties": {"Name": "daily", "Type": "SCHEDULED",
                    "StartOnCreation": true, "WorkflowName": {"Ref": "Workflow"},
                    "Actions": [{"JobName": {"Ref": "Job"}}], "Tags": {"stage": "%1$s"}, "Schedule": "%7$s"}}%3$s},
                 "Outputs": {
                  "Crawl": {"Value": {"Ref": "Crawler"}}, "Load": {"Value": {"Ref": "Job"}},
                  "Start": {"Value": {"Ref": "Trigger"}}, "Flow": {"Value": {"Ref": "Workflow"}}}}
                """.formatted(stage, job, more, changed ? ", \"TablePrefix\": \"raw_\"" : "",
                changed ? "" : ", \"MaxRetries\": 2", changed ? ", \"MaxConcurrentRuns\": 2" : "",
                changed ? "cron(0 6 * * ? *)\", \"Description\": \"changed" : "cron(0 12 * * ? *)");
    }
}
