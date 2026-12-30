package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.glue.GlueJsonHandler;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Crawler;
import io.floci.aws.services.glue.model.Job;
import io.floci.aws.services.glue.model.Trigger;
import io.floci.aws.services.glue.model.Workflow;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions what a Glue pipeline is made of: {@code AWS::Glue::Crawler}, {@code AWS::Glue::Job},
 * {@code AWS::Glue::Trigger} and {@code AWS::Glue::Workflow}, whose {@code Ref} is the name.
 *
 * <p>{@code UpdateJob} replaces a job's definition, so a setting that the template drops is gone. The update calls of
 * the three others keep it, so a rollback stores the definition of before instead of making another update.
 */
@ApplicationScoped
public class GluePipelineCfnProvisioner implements CfnSnapshotUndo {

    private static final String CRAWLER = "AWS::Glue::Crawler";
    private static final String JOB = "AWS::Glue::Job";
    private static final String TRIGGER = "AWS::Glue::Trigger";
    private static final String WORKFLOW = "AWS::Glue::Workflow";
    private static final String SNAPSHOT = "__FlociGluePipelineUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociGluePipelineTagKeys";
    private static final int NAME_MAX = 255;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final GlueService glue;
    private final GlueJsonHandler handler;

    @Inject
    public GluePipelineCfnProvisioner(GlueService glue, GlueJsonHandler handler) {
        this.glue = glue;
        this.handler = handler;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CRAWLER, JOB, TRIGGER, WORKFLOW);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String type = r.getResourceType();
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        ObjectNode definition = request(type, props, ctx);
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        boolean kept = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(type, props).requiresReplacement();
        String name = definition.path("Name").stringValue(null);
        if (name == null) {
            name = kept ? ctx.priorPhysicalId() : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, false);
        }
        definition.put("Name", name);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (kept) {
            update(r, name, definition, tags, ctx);
        } else {
            create(type, name, definition, tags, ctx.region());
        }
        r.setPhysicalId(name);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    /** The properties as Glue's create call takes them, but for the tags. */
    private static ObjectNode request(String type, JsonNode props, ProvisionContext ctx) {
        ObjectNode request = CfnPropertyTypes.readValidated(type, props, ctx.engine()).deepCopy().asObject();
        request.remove("Tags");
        if (CRAWLER.equals(type) && request.has("Schedule")) {
            request.set("Schedule", request.remove("Schedule").path("ScheduleExpression"));
        }
        return request;
    }

    private void create(String type, String name, ObjectNode definition, Map<String, String> tags, String region) {
        tags.forEach(definition.putObject("Tags")::put);
        try {
            call("Create", type, definition, region);
        } catch (AwsException e) {
            throw "AlreadyExistsException".equals(e.getErrorCode()) ? CfnExceptions.alreadyExists(type, name) : e;
        }
    }

    private void update(StackResource r, String name, ObjectNode definition, Map<String, String> tags,
                        ProvisionContext ctx) {
        String type = r.getResourceType();
        String region = ctx.region();
        String arn = arn(type, name, region);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region).put("id", name);
        snapshot.set("held", MAPPER.valueToTree(held(type, name)));
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        Ec2Tags.snapshotOwned(snapshot, owned, tags, glue.getTags(arn, region), r.getAttributes().get(TAG_KEYS_ATTR));
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r), () -> {
            call("Update", type, change(type, name, definition), region);
            tag(arn, Ec2Tags.touched(owned, tags), tags, region);
        });
    }

    /** The request of the update call for {@code definition}. */
    private ObjectNode change(String type, String name, ObjectNode definition) {
        return switch (type) {
            case JOB -> {
                // CreateJob chose these for a template without them, and a job does not run without a version.
                Job held = glue.getJob(name);
                if (!definition.has("GlueVersion")) {
                    definition.put("GlueVersion", held.getGlueVersion());
                }
                if (!definition.has("Timeout")) {
                    definition.put("Timeout", held.getTimeout());
                }
                yield wrapped("JobName", name, "JobUpdate", definition);
            }
            case TRIGGER -> {
                definition.remove(List.of("StartOnCreation", "Type", "WorkflowName"));
                yield wrapped("Name", name, "TriggerUpdate", definition);
            }
            default -> definition;
        };
    }

    private static ObjectNode wrapped(String nameMember, String name, String member, ObjectNode definition) {
        definition.remove("Name");
        ObjectNode request = MAPPER.createObjectNode().put(nameMember, name);
        request.set(member, definition);
        return request;
    }

    private Object held(String type, String name) {
        return switch (type) {
            case CRAWLER -> glue.getCrawler(name);
            case JOB -> glue.getJob(name);
            case TRIGGER -> glue.getTrigger(name);
            default -> glue.getWorkflow(name);
        };
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        String type = resource.getResourceType();
        String name = snapshot.path("id").stringValue();
        String region = snapshot.path("region").stringValue();
        JsonNode held = snapshot.path("held");
        switch (type) {
            case CRAWLER -> glue.putCrawler(MAPPER.convertValue(held, Crawler.class));
            case JOB -> glue.putJob(MAPPER.convertValue(held, Job.class));
            case TRIGGER -> {
                glue.putTrigger(MAPPER.convertValue(held, Trigger.class));
                // The call takes what has finished by now for seen, so that the trigger fires on nothing old.
                call("Update", type, change(type, name, held.deepCopy().asObject()), region);
            }
            default -> glue.putWorkflow(MAPPER.convertValue(held, Workflow.class));
        }
        tag(arn(type, name, region), Ec2Tags.touchedKeys(snapshot), CfnRollback.snapshotTags(snapshot), region);
        Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
    }

    /** Glue deletes no crawler that is running, so the crawl is stopped first, as the schema's handler does. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            ObjectNode request = MAPPER.createObjectNode()
                    .put(JOB.equals(resourceType) ? "JobName" : "Name", physicalId);
            try {
                call("Delete", resourceType, request, region);
            } catch (AwsException e) {
                if (!"CrawlerRunningException".equals(e.getErrorCode())) {
                    throw e;
                }
                // The crawl may have ended by itself since.
                CfnDeletes.safeDelete("Crawl", physicalId, () -> call("Stop", resourceType, request, region),
                        "CrawlerNotRunningException");
                call("Delete", resourceType, request, region);
            }
        }, "EntityNotFoundException");
    }

    private String arn(String type, String name, String region) {
        return switch (type) {
            case CRAWLER -> glue.crawlerArn(region, name);
            case JOB -> glue.jobArn(region, name);
            case TRIGGER -> glue.triggerArn(region, name);
            default -> glue.workflowArn(region, name);
        };
    }

    private void tag(String arn, Set<String> touched, Map<String, String> desired, String region) {
        CfnRollback.reconcileTags(touched, desired, keys -> glue.untagResource(arn, keys, region),
                changed -> glue.tagResource(arn, changed, region));
    }

    /** Glue's operation {@code verb} of what {@code type} is. */
    private void call(String verb, String type, ObjectNode request, String region) {
        GlueSecurityCfnProvisioner.call(handler, verb + type.substring(type.lastIndexOf(':') + 1), request, region);
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
