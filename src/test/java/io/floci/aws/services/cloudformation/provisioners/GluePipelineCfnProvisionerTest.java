package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.glue.GlueJsonHandler;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Crawler;
import io.floci.aws.services.glue.model.Job;
import io.floci.aws.services.glue.model.Trigger;
import io.floci.aws.services.glue.model.Workflow;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.GlueServiceFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionCreate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionUpdate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/** The types against an in-memory Glue, so what a stack leaves is read back from it. */
class GluePipelineCfnProvisionerTest {

    private static final String CRAWLER = "AWS::Glue::Crawler";
    private static final String JOB = "AWS::Glue::Job";
    private static final String TRIGGER = "AWS::Glue::Trigger";
    private static final String WORKFLOW = "AWS::Glue::Workflow";
    private static final String REGION = GlueServiceFixtures.REGION;
    private static final String ROLE = "arn:aws:iam::000000000000:role/glue";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private GlueService glue;
    private GlueJsonHandler handler;
    private GluePipelineCfnProvisioner provisioner;

    @BeforeEach
    void setUp() {
        glue = GlueServiceFixtures.inMemoryService();
        handler = GlueServiceFixtures.handlerWithRuns(glue, 3600);
        provisioner = new GluePipelineCfnProvisioner(glue, handler);
        provisionCreate(provisioner, JOB, """
                {"Name":"load","Role":"glue","Command":{"Name":"glueetl"}}""");
    }

    @ParameterizedTest
    @ValueSource(strings = {CRAWLER, JOB, TRIGGER, WORKFLOW})
    void eachHasItsNameAsTheIdAndADeleteThatFindsNothingIsDone(String type) {
        StackResource stub = resource(type, "Thing-0123abcd", Map.of("Arn", "arn:aws:stub:::Thing"));
        provisioner.delete(stub, REGION);

        StackResource created = provisionUpdate(provisioner, stub, properties(type, "old"), properties(type, "old"));

        assertEquals("thing", created.getPhysicalId());
        assertEquals("old", held(type).path("Description").stringValue());
        assertEquals(Map.of("stage", "old"), tags(type));
        AwsRefusals.assertRefused("AlreadyExists", "Resource of type '" + type
                + "' with identifier 'thing' already exists.", () -> provisioned(type, "new"));
        assertEquals("old", held(type).path("Description").stringValue());

        provisioner.delete(created, REGION);
        provisioner.delete(created, REGION);
        assertTrue(held(type).isMissingNode());
    }

    /** The update adds what the definition did not have, which no update call takes away again. */
    @ParameterizedTest
    @ValueSource(strings = {CRAWLER, JOB, TRIGGER, WORKFLOW})
    void anUpdateIsUndoneByItsRollbackAndByNoLaterOne(String type) {
        StackResource created = provisioned(type, "old");
        glue.tagResource(arn(type), Map.of("outside", "kept"), REGION);
        JsonNode before = held(type);

        StackResource updated = updated(created, properties(type, "new"));
        assertEquals(created.getPhysicalId(), updated.getPhysicalId());
        assertEquals("new", held(type).path("Description").stringValue());
        assertEquals(before.path("CreatedOn"), held(type).path("CreatedOn"));
        assertEquals(Map.of("stage", "new", "outside", "kept"), tags(type));
        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals(before, held(type));
        assertEquals(Map.of("stage", "old", "outside", "kept"), tags(type));
        assertEquals(created.getAttributes(), updated.getAttributes());

        StackResource committed = updated(updated, properties(type, "new"));
        provisioner.completeUpdate(committed);
        provisioner.rollbackUpdate(committed);
        assertEquals("new", held(type).path("Description").stringValue());
    }

    @Test
    void aJobLosesTheSettingsThatTheTemplateDropsButForWhatGlueChose() {
        StackResource created = provisionCreate(provisioner, JOB, """
                {"Name":"thing","Role":"glue","Command":{"Name":"pythonshell","PythonVersion":"3.9"},
                 "GlueVersion":"3.0","MaxCapacity":0.0625,"MaxRetries":1,"DefaultArguments":{"--rows":5}}""");
        Job job = glue.getJob("thing");
        assertEquals(Map.of("--rows", "5"), job.getDefaultArguments());
        assertEquals(0.0625, job.getMaxCapacity());

        updated(created, """
                {"Name":"thing","Role":"other","Command":{"Name":"pythonshell"}}""");

        job = glue.getJob("thing");
        assertEquals("other", job.getRole());
        assertNull(job.getCommand().getPythonVersion());
        assertNull(job.getMaxCapacity());
        assertNull(job.getMaxRetries());
        assertNull(job.getDefaultArguments());
        assertEquals("3.0", job.getGlueVersion());
        assertEquals(2880, job.getTimeout());
    }

    @Test
    void aCrawlersScheduleIsItsExpressionAndADroppedOneStays() {
        String scheduled = """
                {"Name":"thing","Role":"glue","Targets":{"S3Targets":[{"Path":"s3://raw/data"}],
                 "DynamoDBTargets":[{"Path":"orders","ScanAll":false,"ScanRate":0.5}]},
                 "Schedule":{"ScheduleExpression":"cron(15 12 * * ? *)"},"TablePrefix":"raw_"}""";
        StackResource created = provisionCreate(provisioner, CRAWLER, scheduled);
        assertEquals("cron(15 12 * * ? *)", glue.getCrawler("thing").getSchedule().getScheduleExpression());
        assertEquals(0.5, glue.getCrawler("thing").getTargets().getDynamoDBTargets().getFirst().getScanRate());

        updated(created, properties(CRAWLER, "new"));

        Crawler crawler = glue.getCrawler("thing");
        assertEquals("cron(15 12 * * ? *)", crawler.getSchedule().getScheduleExpression());
        assertEquals("raw_", crawler.getTablePrefix());
        assertNull(crawler.getTargets().getDynamoDBTargets());
    }

    @Test
    void aCrawlerThatRunsIsStoppedBeforeItIsDeleted() {
        StackResource created = provisioned(CRAWLER, "old");
        GlueSecurityCfnProvisioner.call(handler, "StartCrawler", MAPPER.createObjectNode().put("Name", "thing"),
                REGION);

        provisioner.delete(created, REGION);

        assertTrue(held(CRAWLER).isMissingNode());
    }

    @Test
    void aCrawlThatEndsBeforeItIsStoppedDoesNotKeepItsCrawler() throws Exception {
        GlueJsonHandler ending = spy(handler);
        doAnswer(stop -> {
            stop.callRealMethod();
            return stop.callRealMethod();
        }).when(ending).handle(eq("StopCrawler"), any(), any());
        provisioner = new GluePipelineCfnProvisioner(glue, ending);
        StackResource created = provisioned(CRAWLER, "old");
        GlueSecurityCfnProvisioner.call(handler, "StartCrawler", MAPPER.createObjectNode().put("Name", "thing"),
                REGION);

        provisioner.delete(created, REGION);

        assertTrue(held(CRAWLER).isMissingNode());
    }

    @Test
    void aTriggerStartsOnCreationAloneAndAnotherTypeOrWorkflowReplacesIt() {
        String conditional = """
                {"Name":"thing","Type":"CONDITIONAL","StartOnCreation":true,"Actions":[{"JobName":"load"}],
                 "Predicate":{"Conditions":[{"JobName":"load","State":"FAILED","LogicalOperator":"EQUALS"}]}}""";
        StackResource created = provisionCreate(provisioner, TRIGGER, conditional);
        assertEquals("ACTIVATED", glue.getTrigger("thing").getState());

        provisionUpdate(provisioner, created, conditional, conditional.replace("FAILED", "STOPPED")
                .replace("true", "false"));
        assertEquals("ACTIVATED", glue.getTrigger("thing").getState());
        assertEquals("STOPPED", glue.getTrigger("thing").getPredicate().getConditions().getFirst().getState());

        provisioned(WORKFLOW, "old");
        StackResource replaced = provisionUpdate(provisioner, created, conditional,
                conditional.replace("{\"Name\":\"thing\"", "{\"Name\":\"other\",\"WorkflowName\":\"thing\""));
        assertEquals("other", replaced.getPhysicalId());
        assertEquals("thing", glue.getTrigger("other").getWorkflowName());
        assertEquals(List.of("other", "thing"), glue.allTriggers().stream().map(Trigger::getName).toList());
        provisioner.completeUpdate(replaced);
        assertEquals(List.of("other"), glue.allTriggers().stream().map(Trigger::getName).toList());
    }

    /** The update watches another job, so the runs that the trigger has fired on before are to be known again. */
    @Test
    void aTriggerThatIsPutBackFiresOnNoRunThatHasFinished() {
        for (String job : List.of("audit", "report")) {
            provisionCreate(provisioner, JOB, """
                    {"Name":"%s","Role":"glue","Command":{"Name":"glueetl"}}""".formatted(job));
        }
        String conditional = """
                {"Name":"thing","Type":"CONDITIONAL","StartOnCreation":true,"Actions":[{"JobName":"report"}],
                 "Predicate":{"Conditions":[{"JobName":"load","State":"SUCCEEDED","LogicalOperator":"EQUALS"}]}}""";
        StackResource created = provisionCreate(provisioner, TRIGGER, conditional);
        call("StartJobRun", "load");
        assertEquals(1, call("GetJobRuns", "report").path("JobRuns").size());

        provisioner.rollbackUpdate(provisionUpdate(provisioner, created, conditional,
                conditional.replace("\"load\"", "\"audit\"")));

        assertEquals(1, call("GetJobRuns", "report").path("JobRuns").size());
        call("StartJobRun", "load");
        assertEquals(2, call("GetJobRuns", "report").path("JobRuns").size());
    }

    private JsonNode call(String action, String job) {
        return MAPPER.valueToTree(GlueSecurityCfnProvisioner.call(handler, action,
                MAPPER.createObjectNode().put("JobName", job), REGION));
    }

    @Test
    void aWorkflowWithoutANameGetsOneThatItKeeps() {
        StackResource created = provisionCreate(provisioner, WORKFLOW, "{}");
        assertTrue(created.getPhysicalId().matches("my-stack-Thing-[A-Za-z0-9]+"), created.getPhysicalId());

        StackResource updated = provisionUpdate(provisioner, created, "{}", """
                {"MaxConcurrentRuns":2,"DefaultRunProperties":{"zone":"raw"}}""");

        assertEquals(created.getPhysicalId(), updated.getPhysicalId());
        Workflow workflow = glue.getWorkflow(created.getPhysicalId());
        assertEquals(2, workflow.getMaxConcurrentRuns());
        assertEquals(Map.of("zone", "raw"), workflow.getDefaultRunProperties());
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', textBlock = """
            AWS::Glue::Crawler; {"Name":"thing"}; \
            InvalidRequest; `Model validation failed (#: 2 schema violations found)
            #: required key [Role] not found (#)
            #: required key [Targets] not found (#)`
            AWS::Glue::Job; {"Name":"thing"}; \
            InvalidRequest; `Model validation failed (#: 2 schema violations found)
            #: required key [Role] not found (#)
            #: required key [Command] not found (#)`
            AWS::Glue::Trigger; {"Name":"thing"}; \
            InvalidRequest; `Model validation failed (#: 2 schema violations found)
            #: required key [Type] not found (#)
            #: required key [Actions] not found (#)`
            AWS::Glue::Trigger; {"Name":"thing","Type":"SCHEDULED","Actions":[{"JobName":"gone"}]}; \
            EntityNotFoundException; Job not found.
            AWS::Glue::Workflow; {"Name":"thing","MaxConcurrentRuns":[1]}; \
            ValidationError; Property [MaxConcurrentRuns] expected type: Integer, found: JSONArray
            """)
    void aTemplateThatCannotBeDeployedMakesNothing(String type, String properties, String code, String message) {
        AwsRefusals.assertRefused(code, message, () -> provisionCreate(provisioner, type, properties));

        assertTrue(held(type).isMissingNode());
    }

    private static String properties(String type, String stage) {
        String properties = switch (type) {
            case CRAWLER -> """
                    {"Role":"%2$s","Targets":{"S3Targets":[{"Path":"s3://%1$s/data"}]}%3$s,""";
            case JOB -> """
                    {"Role":"%2$s","Command":{"Name":"glueetl","ScriptLocation":"s3://%1$s/job.py"}%4$s,""";
            case TRIGGER -> """
                    {"Type":"SCHEDULED","Schedule":"cron(0 12 * * ? *)","Actions":[{"JobName":"load"}]%5$s,""";
            default -> """
                    {"DefaultRunProperties":{"stage":"%1$s"}%6$s,""";
        } + "\"Name\":\"thing\",\"Description\":\"%1$s\",\"Tags\":{\"stage\":\"%1$s\"}}";
        boolean more = "new".equals(stage);
        return properties.formatted(stage, ROLE, more ? ",\"TablePrefix\":\"raw_\",\"DatabaseName\":\"raw\"" : "",
                more ? ",\"MaxRetries\":2,\"WorkerType\":\"G.1X\",\"NumberOfWorkers\":2" : "",
                more ? ",\"EventBatchingCondition\":{\"BatchSize\":2}" : "", more ? ",\"MaxConcurrentRuns\":3" : "");
    }

    /** The definition of {@code thing} as Glue holds it, its times to the millisecond; missing where it has none. */
    private JsonNode held(String type) {
        List<?> all = switch (type) {
            case CRAWLER -> glue.getCrawlers();
            case JOB -> glue.getJobs();
            case TRIGGER -> glue.allTriggers();
            default -> glue.batchGetWorkflows(List.of("thing")).workflows();
        };
        for (Object definition : all) {
            ObjectNode node = MAPPER.valueToTree(definition);
            if ("thing".equals(node.path("Name").stringValue())) {
                for (String time : List.of("CreatedOn", "CreationTime", "LastModifiedOn", "LastUpdated")) {
                    if (node.hasNonNull(time)) {
                        node.put(time, Math.round(node.path(time).doubleValue() * 1000));
                    }
                }
                return node;
            }
        }
        return MAPPER.missingNode();
    }

    private String arn(String type) {
        return "arn:aws:glue:us-east-1:000000000000:" + type.substring("AWS::Glue::".length()).toLowerCase() + "/thing";
    }

    private Map<String, String> tags(String type) {
        return glue.getTags(arn(type), REGION);
    }

    private StackResource provisioned(String type, String stage) {
        return provisionCreate(provisioner, type, properties(type, stage));
    }

    private StackResource updated(StackResource current, String properties) {
        return provisionUpdate(provisioner, current, properties(current.getResourceType(), "old"), properties);
    }
}
