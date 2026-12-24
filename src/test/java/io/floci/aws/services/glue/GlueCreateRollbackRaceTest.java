package io.floci.aws.services.glue;

import io.floci.aws.core.common.JacksonConfig;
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
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.anyPasswordKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * A create whose tags the tagging store refuses removes the resource it stored, and only that one: if the name was
 * deleted and created again by another request in between, the rollback leaves that resource.
 */
class GlueCreateRollbackRaceTest {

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

    /** The tagging store refuses the create's tags, after another request replaced the resource under the name. */
    private void refuseAfter(Runnable otherRequest) {
        Mockito.doAnswer(call -> {
            otherRequest.run();
            throw new IllegalStateException("the tagging store refused the write");
        }).when(tagging).tagResources(anyList(), anyMap(), anyString());
    }

    private static Job job(String name, String description) {
        Job job = new Job();
        job.setName(name);
        job.setRole(ROLE);
        job.setCommand(new JobCommand());
        job.setDescription(description);
        return job;
    }

    @Test
    void aJobCreatedMeanwhileSurvivesTheRollback() {
        Job other = job("raced", "the other request");
        refuseAfter(() -> {
            glue.deleteJob("raced", REGION);
            glue.createJob(other, null, REGION);
        });

        assertThrows(IllegalStateException.class, () -> glue.createJob(job("raced", "ours"), TAGS, REGION));

        assertSame(other, glue.getJob("raced"));
    }

    @Test
    void aCrawlerCreatedMeanwhileSurvivesTheRollback() {
        Crawler other = crawler("raced");
        refuseAfter(() -> {
            glue.deleteCrawler("raced", REGION);
            glue.createCrawler(other, null, REGION);
        });

        assertThrows(IllegalStateException.class, () -> glue.createCrawler(crawler("raced"), TAGS, REGION));

        assertSame(other, glue.getCrawler("raced"));
    }

    private static Crawler crawler(String name) {
        S3Target target = new S3Target();
        target.setPath("s3://raw/" + name);
        CrawlerTargets targets = new CrawlerTargets();
        targets.setS3Targets(List.of(target));
        Crawler crawler = new Crawler();
        crawler.setName(name);
        crawler.setRole(ROLE);
        crawler.setTargets(targets);
        return crawler;
    }

    @Test
    void aWorkflowCreatedMeanwhileSurvivesTheRollback() {
        Workflow other = new Workflow();
        other.setName("raced");
        Workflow ours = new Workflow();
        ours.setName("raced");
        refuseAfter(() -> {
            glue.deleteWorkflow("raced", REGION);
            glue.createWorkflow(other, null, REGION);
        });

        assertThrows(IllegalStateException.class, () -> glue.createWorkflow(ours, TAGS, REGION));

        assertSame(other, glue.getWorkflow("raced"));
    }

    @Test
    void aTriggerCreatedMeanwhileSurvivesTheRollback() {
        glue.createJob(job("target", null), null, REGION);
        Trigger other = trigger("raced");
        refuseAfter(() -> {
            glue.deleteTrigger("raced", REGION);
            glue.createTrigger(other, null, REGION);
        });

        assertThrows(IllegalStateException.class, () -> glue.createTrigger(trigger("raced"), TAGS, REGION));

        assertSame(other, glue.getTrigger("raced"));
    }

    private static Trigger trigger(String name) {
        TriggerAction action = new TriggerAction();
        action.setJobName("target");
        Trigger trigger = new Trigger();
        trigger.setName(name);
        trigger.setType("ON_DEMAND");
        trigger.setActions(List.of(action));
        return trigger;
    }

    @Test
    void aConnectionCreatedMeanwhileSurvivesTheRollback() {
        refuseAfter(() -> {
            glue.deleteConnection("raced", REGION);
            glue.createConnection(connection("raced", "the other request"), null, null, REGION);
        });

        assertThrows(IllegalStateException.class,
                () -> glue.createConnection(connection("raced", "ours"), TAGS, null, REGION));

        assertEquals("the other request", glue.getConnection("raced", true).getDescription());
    }

    private static ConnectionInput connection(String name, String description) {
        ConnectionInput input = new ConnectionInput();
        input.setName(name);
        input.setDescription(description);
        input.setConnectionType("JDBC");
        input.setConnectionProperties(new LinkedHashMap<>(Map.of("JDBC_CONNECTION_URL", "jdbc:postgresql://db/x")));
        return input;
    }

    @Test
    void aDatabaseCreatedMeanwhileSurvivesTheRollback() {
        Database other = new Database();
        other.setName("raced");
        Database ours = new Database();
        ours.setName("raced");
        refuseAfter(() -> {
            glue.deleteDatabase("raced", REGION);
            glue.createDatabase(other, null, REGION);
        });

        assertThrows(IllegalStateException.class, () -> glue.createDatabase(ours, TAGS, REGION));

        assertSame(other, glue.getDatabase("raced"));
    }

    @Test
    void aCatalogCreatedMeanwhileSurvivesTheRollback() {
        GlueCatalogService catalogs = new GlueCatalogService(new InMemoryStorage<>(), null, null,
                new RegionResolver(REGION, ACCOUNT_ID), tagging, JacksonConfig.jsonMapper());
        JsonNode ours = JacksonConfig.jsonMapper().createObjectNode().put("Description", "ours");
        JsonNode other = JacksonConfig.jsonMapper().createObjectNode().put("Description", "the other request");
        refuseAfter(() -> {
            catalogs.deleteCatalog("raced", REGION);
            catalogs.createCatalog("raced", other, null, REGION);
        });

        assertThrows(IllegalStateException.class, () -> catalogs.createCatalog("raced", ours, TAGS, REGION));

        assertEquals("the other request", catalogs.getCatalog("raced", REGION).getDescription());
    }

    @Test
    void aRulesetCreatedMeanwhileSurvivesTheRollback() {
        refuseAfter(() -> {
            glue.deleteDataQualityRuleset("raced", REGION);
            glue.createDataQualityRuleset("raced", "the other request", "Rules = [ IsComplete \"a\" ]", null, null,
                    null, REGION);
        });

        assertThrows(IllegalStateException.class, () -> glue.createDataQualityRuleset("raced", "ours",
                "Rules = [ IsComplete \"a\" ]", null, null, TAGS, REGION));

        assertEquals("the other request",
                glue.getDataQualityRuleset("raced", REGION).getDescription());
    }
}
