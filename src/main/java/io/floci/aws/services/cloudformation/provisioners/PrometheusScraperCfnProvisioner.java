package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.aps.ApsRequestShapes;
import io.floci.aws.services.aps.ApsScraperService;
import io.floci.aws.services.aps.ApsService;
import io.floci.aws.services.aps.model.Scraper;
import io.floci.aws.services.aps.model.ScraperLoggingConfiguration;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Provisions the scrapers of Amazon Managed Service for Prometheus. {@code Ref} is the ARN. A stack waits until the
 * scraper's collector runs, fails when it does not start, and waits until it is gone when it deletes the scraper.
 */
@ApplicationScoped
public class PrometheusScraperCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::APS::Scraper";
    private static final Duration TIMEOUT = Duration.ofMinutes(30);
    private static final String GONE = "ResourceNotFoundException";

    private final ApsScraperService scrapers;
    private final ApsService workspaces;

    @Inject
    public PrometheusScraperCfnProvisioner(ApsScraperService scrapers, ApsService workspaces) {
        this.scrapers = scrapers;
        this.workspaces = workspaces;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(TYPE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String region = ctx.region();
        ObjectNode wanted = MAPPER.createObjectNode();
        ObjectNode request = (ObjectNode) BatchCfnKeys.camelCased(
                take(values, "Alias", "ScrapeConfiguration", "Destination", "RoleConfiguration"));
        wanted.set("scraper", request);
        JsonNode logging = values.path("ScraperLoggingConfiguration");
        if (logging.isObject()) {
            wanted.set("logging", BatchCfnKeys.camelCased(logging));
        }
        if (creates) {
            ObjectNode created = request.deepCopy();
            created.set("source", BatchCfnKeys.camelCased(values.path("Source")));
            created.set("tags", MAPPER.valueToTree(tags));
            ApsRequestShapes.checkScraper("CreateScraper", created);
            r.setPhysicalId(scrapers.createScraper(region, created).getArn());
            log(id(r.getPhysicalId()), wanted.path("logging"), region);
            awaitActive(r.getPhysicalId(), region);
        } else {
            JsonNode now = held(TYPE, r.getPhysicalId(), region);
            if (ctx.leaves(TYPE, props, "Alias", "Destination", "RoleConfiguration", "ScrapeConfiguration")) {
                keep(wanted, "scraper", now);
            }
            if (ctx.leaves(TYPE, props, "ScraperLoggingConfiguration")) {
                keep(wanted, "logging", now);
            }
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                write(r.getPhysicalId(), wanted, region);
                awaitActive(r.getPhysicalId(), region);
            });
        }
        Scraper scraper = scrapers.describeScraper(region, id(r.getPhysicalId()));
        r.getAttributes().put("Arn", scraper.getArn());
        r.getAttributes().put("ScraperId", scraper.getScraperId());
        r.getAttributes().put("RoleArn", scraper.getRoleArn());
        settle(r, tags, digest);
    }

    /** Gives the scraper what {@code wanted} has; its collector starts again only where that is something else. */
    private void write(String arn, JsonNode wanted, String region) {
        JsonNode now = held(TYPE, arn, region);
        ObjectNode request = (ObjectNode) wanted.path("scraper").deepCopy();
        if (!request.equals(now.path("scraper"))) {
            ApsRequestShapes.checkScraper("UpdateScraper", request.deepCopy().put("scraperId", id(arn)));
            await(arn, region, scraper -> !settling(scraper));
            scrapers.updateScraper(region, id(arn), request);
        }
        if (!wanted.path("logging").equals(now.path("logging"))) {
            log(id(arn), wanted.path("logging"), region);
        }
    }

    private void log(String id, JsonNode logging, String region) {
        if (logging.isMissingNode()) {
            if (logging(id, region) != null) {
                scrapers.deleteScraperLoggingConfiguration(region, id, null);
            }
            return;
        }
        ApsRequestShapes.check("UpdateScraperLoggingConfiguration",
                ((ObjectNode) logging.deepCopy()).put("scraperId", id));
        String logGroup = text(logging.path("loggingDestination").path("cloudWatchLogs"), "logGroupArn");
        scrapers.updateScraperLoggingConfiguration(region, id, logGroup, logging.get("scraperComponents"), null);
        ScraperLoggingConfiguration made = logging(id, region);
        if (!"ACTIVE".equals(made.getStatus())) {
            throw new AwsException("NotStabilized", "The scraper's logging is " + made.getStatus() + ": "
                    + made.getStatusReason(), 400);
        }
    }

    private ScraperLoggingConfiguration logging(String id, String region) {
        try {
            return scrapers.describeScraperLoggingConfiguration(region, id);
        } catch (AwsException e) {
            if (GONE.equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    private void awaitActive(String arn, String region) {
        Scraper scraper = await(arn, region, current -> !settling(current));
        if (!"ACTIVE".equals(scraper.getStatus())) {
            throw new AwsException("NotStabilized", "The scraper " + arn + " did not start: "
                    + Objects.requireNonNullElse(scraper.getStatusReason(), "it is " + scraper.getStatus()), 400);
        }
    }

    private static boolean settling(Scraper scraper) {
        return "CREATING".equals(scraper.getStatus()) || "UPDATING".equals(scraper.getStatus());
    }

    /** The scraper once it is as {@code reached} says, or as it is when that takes too long. */
    private Scraper await(String arn, String region, Predicate<Scraper> reached) {
        Instant deadline = Instant.now().plus(TIMEOUT);
        Scraper scraper = scrapers.describeScraper(region, id(arn));
        while (!reached.test(scraper) && Instant.now().isBefore(deadline)) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for the scraper " + arn, e);
            }
            scraper = scrapers.describeScraper(region, id(arn));
        }
        return scraper;
    }

    private static String id(String arn) {
        return AwsArnUtils.afterLastSlash(arn);
    }

    /** Deletes the scraper and waits until describing it finds none. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(TYPE, physicalId, () -> {
            scrapers.deleteScraper(region, id(physicalId), null);
            await(physicalId, region, scraper -> false);
            throw new AwsException("NotStabilized", "The scraper " + physicalId + " is still being deleted.", 400);
        }, GONE);
    }

    @Override
    ObjectNode held(String resourceType, String physicalId, String region) {
        Scraper scraper = scrapers.describeScraper(region, id(physicalId));
        ObjectNode held = MAPPER.createObjectNode();
        ObjectNode request = held.putObject("scraper");
        if (scraper.getAlias() != null) {
            request.put("alias", scraper.getAlias());
        }
        request.putObject("scrapeConfiguration").put("configurationBlob", scraper.getConfigurationBlob());
        request.set("destination", MAPPER.readTree(scraper.getDestination()));
        if (scraper.getRoleConfiguration() != null) {
            request.set("roleConfiguration", MAPPER.readTree(scraper.getRoleConfiguration()));
        }
        ScraperLoggingConfiguration logging = logging(id(physicalId), region);
        if (logging != null) {
            ObjectNode kept = held.putObject("logging");
            kept.set("scraperComponents", MAPPER.readTree(logging.getScraperComponents()));
            kept.putObject("loggingDestination").putObject("cloudWatchLogs")
                    .put("logGroupArn", logging.getLogGroupArn());
        }
        return held;
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        write(physicalId, held, region);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return workspaces.listTags(region, arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        workspaces.tagResource(region, arn, tags);
    }

    @Override
    void untag(String arn, List<String> tagKeys, String region) {
        workspaces.untagResource(region, arn, tagKeys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
