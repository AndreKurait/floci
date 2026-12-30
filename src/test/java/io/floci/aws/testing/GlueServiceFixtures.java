package io.floci.aws.testing;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.glue.GlueCatalogService;
import io.floci.aws.services.glue.GlueCrawlerRunService;
import io.floci.aws.services.glue.GlueJobRunService;
import io.floci.aws.services.glue.GlueJsonHandler;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.GlueTriggerService;
import io.floci.aws.services.glue.JdbcCrawlRunner;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;

import java.util.Optional;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A {@link GlueService} over in-memory storage for account 000000000000 in us-east-1, for unit tests that drive the
 * service directly.
 */
public final class GlueServiceFixtures {

    public static final String ACCOUNT = "000000000000";
    public static final String REGION = "us-east-1";

    private GlueServiceFixtures() {
    }

    /** A Glue service and the collaborators it was built with, for a test that hands those to another class too. */
    public record Wiring(GlueService glue, GlueSchemaRegistryService schemaRegistry, KmsService kms,
                         RegionResolver regions) {
    }

    public static GlueService inMemoryService() {
        return inMemory().glue();
    }

    public static Wiring inMemory() {
        StorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        GlueSchemaRegistryService schemaRegistry = new GlueSchemaRegistryService(storage, regions);
        KmsService kms = new KmsService(storage, regions);
        GlueService glue = new GlueService(storage, schemaRegistry, regions,
                new ResourceGroupsTaggingService(storage, regions), kms);
        return new Wiring(glue, schemaRegistry, kms, regions);
    }

    /** The JSON actions of {@code glue} in an account without federated catalogs, runs and a schema registry. */
    public static GlueJsonHandler handler(GlueService glue) {
        return handler(glue, null, null, null);
    }

    /** The same with the runs of jobs, crawlers and triggers, where a crawl takes {@code crawlSeconds}. */
    public static GlueJsonHandler handlerWithRuns(GlueService glue, int crawlSeconds) {
        StorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().glue().crawlerRunDurationSeconds()).thenReturn(crawlSeconds);
        when(config.services().glue().dockerNetwork()).thenReturn(Optional.empty());
        GlueJobRunService jobs = new GlueJobRunService(storage, glue, config, regions, null);
        GlueCrawlerRunService crawls = new GlueCrawlerRunService(storage, glue, config, regions,
                mock(JdbcCrawlRunner.class));
        return handler(glue, jobs, crawls, new GlueTriggerService(storage, glue, jobs, crawls, regions));
    }

    private static GlueJsonHandler handler(GlueService glue, GlueJobRunService jobs, GlueCrawlerRunService crawls,
                                           GlueTriggerService triggers) {
        GlueCatalogService catalogs = new GlueCatalogService(new InMemoryStorageFactory(ACCOUNT), null, null,
                new RegionResolver(REGION, ACCOUNT), null, JacksonConfig.jsonMapper());
        return new GlueJsonHandler(glue, jobs, crawls, triggers, null, catalogs, JacksonConfig.jsonMapper());
    }
}
