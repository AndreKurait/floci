package io.floci.aws.services.glue;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.glue.model.ConnectionInput;
import io.floci.aws.services.glue.model.Crawler;
import io.floci.aws.services.glue.model.CrawlerTargets;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.Job;
import io.floci.aws.services.glue.model.JobCommand;
import io.floci.aws.services.glue.model.S3Target;
import io.floci.aws.services.glue.model.Trigger;
import io.floci.aws.services.glue.model.TriggerAction;
import io.floci.aws.services.glue.model.Workflow;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.anyPasswordKey;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * Tags a resource is created with are an authorization input: a create whose tags the tagging store refuses fails, and
 * must not leave the resource behind untagged, where a policy that denies on its tag would not apply.
 */
class GlueCreateWithTagsRollbackTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/glue";
    private static final Map<String, String> TAGS = Map.of("owner", "platform");

    private ResourceGroupsTaggingService tagging;
    private GlueService glue;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT_ID);
        StorageFactory storageFactory = new InMemoryStorageFactory(ACCOUNT_ID);
        tagging = Mockito.mock(ResourceGroupsTaggingService.class);
        glue = new GlueService(storageFactory, new GlueSchemaRegistryService(storageFactory, regionResolver),
                regionResolver, tagging, anyPasswordKey(new KmsService(storageFactory, regionResolver)));
    }

    private void refuseTags() {
        Mockito.doThrow(new IllegalStateException("the tagging store refused the write")).when(tagging)
                .tagResources(anyList(), anyMap(), anyString());
    }

    private void acceptTags() {
        Mockito.doNothing().when(tagging).tagResources(anyList(), anyMap(), anyString());
    }

    private static Job job(String name) {
        Job job = new Job();
        job.setName(name);
        job.setRole(ROLE);
        job.setCommand(new JobCommand());
        return job;
    }

    @Test
    void aJobWhoseTagsAreRefusedIsNotCreated() {
        refuseTags();
        assertThrows(IllegalStateException.class, () -> glue.createJob(job("tagged"), TAGS, REGION));
        assertThrows(AwsException.class, () -> glue.getJob("tagged"));

        acceptTags();
        assertDoesNotThrow(() -> glue.createJob(job("tagged"), TAGS, REGION));
    }

    @Test
    void aCrawlerWhoseTagsAreRefusedIsNotCreated() {
        S3Target target = new S3Target();
        target.setPath("s3://raw/tagged");
        CrawlerTargets targets = new CrawlerTargets();
        targets.setS3Targets(List.of(target));
        Crawler crawler = new Crawler();
        crawler.setName("tagged");
        crawler.setRole(ROLE);
        crawler.setTargets(targets);
        refuseTags();
        assertThrows(IllegalStateException.class, () -> glue.createCrawler(crawler, TAGS, REGION));
        assertThrows(AwsException.class, () -> glue.getCrawler("tagged"));
    }

    @Test
    void aWorkflowWhoseTagsAreRefusedIsNotCreated() {
        Workflow workflow = new Workflow();
        workflow.setName("tagged");
        refuseTags();
        assertThrows(IllegalStateException.class, () -> glue.createWorkflow(workflow, TAGS, REGION));
        assertThrows(AwsException.class, () -> glue.getWorkflow("tagged"));
    }

    @Test
    void aTriggerWhoseTagsAreRefusedIsNotCreated() {
        glue.createJob(job("target"), null, REGION);
        TriggerAction action = new TriggerAction();
        action.setJobName("target");
        Trigger trigger = new Trigger();
        trigger.setName("tagged");
        trigger.setType("ON_DEMAND");
        trigger.setActions(List.of(action));
        refuseTags();
        assertThrows(IllegalStateException.class, () -> glue.createTrigger(trigger, TAGS, REGION));
        assertThrows(AwsException.class, () -> glue.getTrigger("tagged"));
    }

    @Test
    void aConnectionWhoseTagsAreRefusedIsNotCreated() {
        ConnectionInput input = new ConnectionInput();
        input.setName("tagged");
        input.setConnectionType("JDBC");
        input.setConnectionProperties(new LinkedHashMap<>(Map.of("JDBC_CONNECTION_URL", "jdbc:postgresql://db/x")));
        refuseTags();
        assertThrows(IllegalStateException.class, () -> glue.createConnection(input, TAGS, null, REGION));
        assertThrows(AwsException.class, () -> glue.getConnection("tagged", true));
    }

    @Test
    void aDatabaseWhoseTagsAreRefusedIsNotCreated() {
        Database database = new Database();
        database.setName("tagged");
        refuseTags();
        assertThrows(IllegalStateException.class, () -> glue.createDatabase(database, TAGS, REGION));
        assertThrows(AwsException.class, () -> glue.getDatabase("tagged"));
    }

    @Test
    void aDataQualityRulesetWhoseTagsAreRefusedIsNotCreated() {
        refuseTags();
        assertThrows(IllegalStateException.class, () -> glue.createDataQualityRuleset("tagged", null,
                "Rules = [ IsComplete \"a\" ]", null, null, TAGS, REGION));
        assertThrows(AwsException.class, () -> glue.getDataQualityRuleset("tagged", REGION));
    }
}
