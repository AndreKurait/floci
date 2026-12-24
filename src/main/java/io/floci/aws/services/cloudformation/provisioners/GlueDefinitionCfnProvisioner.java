package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.glue.GlueJsonHandler;
import io.floci.aws.services.glue.GlueResourceType;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Classifier;
import io.floci.aws.services.glue.model.Connection;
import io.floci.aws.services.glue.model.Crawler;
import io.floci.aws.services.glue.model.DataQualityRuleset;
import io.floci.aws.services.glue.model.Job;
import io.floci.aws.services.glue.model.SecurityConfiguration;
import io.floci.aws.services.glue.model.Trigger;
import io.floci.aws.services.glue.model.Workflow;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * Provisions the Glue types that have a name of their own in the account and Region, which is their {@code Ref}: jobs,
 * crawlers, triggers, workflows, connections, classifiers, security configurations, data quality rulesets and custom
 * entity types.
 */
@ApplicationScoped
public class GlueDefinitionCfnProvisioner extends GlueCfnLifecycle {

    private static final String CLASSIFIER = "AWS::Glue::Classifier";
    private static final String CONNECTION = "AWS::Glue::Connection";
    private static final String CRAWLER = "AWS::Glue::Crawler";
    private static final String CUSTOM_ENTITY_TYPE = "AWS::Glue::CustomEntityType";
    private static final String DATA_QUALITY_RULESET = "AWS::Glue::DataQualityRuleset";
    private static final String JOB = "AWS::Glue::Job";
    private static final String SECURITY_CONFIGURATION = "AWS::Glue::SecurityConfiguration";
    private static final String TRIGGER = "AWS::Glue::Trigger";
    private static final String WORKFLOW = "AWS::Glue::Workflow";
    private static final int NAME_MAX = 255;
    /** The member of a connection's snapshot that names its passwords: the id they are held under, and their digests. */
    private static final String PASSWORDS_MEMBER = "FlociPasswords";
    /**
     * The passwords of each connection update in flight, under the id its snapshot names: in memory, for the update
     * alone, and dropped with the snapshot at its commit or rollback. The snapshot is saved with the stack, so it never
     * holds a password itself, only a digest of each.
     */
    private static final Map<String, Map<String, String>> HELD_PASSWORDS = new ConcurrentHashMap<>();

    @Inject
    public GlueDefinitionCfnProvisioner(GlueService glue, GlueJsonHandler handler) {
        super(glue, handler);
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CLASSIFIER, CONNECTION, CRAWLER, CUSTOM_ENTITY_TYPE, DATA_QUALITY_RULESET, JOB,
                SECURITY_CONFIGURATION, TRIGGER, WORKFLOW);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        JsonNode values = values(r, props, ctx);
        switch (r.getResourceType()) {
            case CLASSIFIER -> classifier(r, props, values, stub, ctx);
            case CONNECTION -> connection(r, props, values, stub, ctx);
            case CRAWLER -> crawler(r, props, values, stub, ctx);
            case CUSTOM_ENTITY_TYPE -> customEntityType(r, props, values, stub, ctx);
            case DATA_QUALITY_RULESET -> dataQualityRuleset(r, props, values, stub, ctx);
            case JOB -> job(r, props, values, stub, ctx);
            case SECURITY_CONFIGURATION -> securityConfiguration(r, props, values, stub, ctx);
            case TRIGGER -> trigger(r, props, values, stub, ctx);
            case WORKFLOW -> workflow(r, props, values, stub, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
    }

    /** {@code UpdateJob} replaces the whole definition, so an update clears what the template drops. */
    private void job(StackResource r, JsonNode props, JsonNode values, boolean stub, ProvisionContext ctx) {
        Target target = target(r, props, text(values, "Name"), stub, ctx);
        if (target == null) {
            return;
        }
        ObjectNode job = take(values, "AllocatedCapacity", "Command", "Connections", "DefaultArguments", "Description",
                "ExecutionClass", "ExecutionProperty", "GlueVersion", "JobMode", "JobRunQueuingEnabled", "LogUri",
                "MaintenanceWindow", "MaxCapacity", "MaxRetries", "NonOverridableArguments", "NotificationProperty",
                "NumberOfWorkers", "Role", "SecurityConfiguration", "Timeout", "WorkerType");
        ObjectNode update = null;
        if (target.update()) {
            // CreateJob chose these for a template without them, and a job does not run without a version.
            Job held = glue.getJob(target.name());
            if (!job.has("GlueVersion")) {
                job.put("GlueVersion", held.getGlueVersion());
            }
            if (!job.has("Timeout")) {
                job.put("Timeout", held.getTimeout());
            }
            update = MAPPER.createObjectNode().put("JobName", target.name());
            update.set("JobUpdate", job);
        }
        put(r, target, job.deepCopy().put("Name", target.name()), update, GlueResourceType.JOB,
                ctx.resolveTags(props, "Tags"), ctx);
    }

    private void crawler(StackResource r, JsonNode props, JsonNode values, boolean stub, ProvisionContext ctx) {
        Target target = target(r, props, text(values, "Name"), stub, ctx);
        if (target == null) {
            return;
        }
        ObjectNode crawler = take(values, "Classifiers", "Configuration", "CrawlerSecurityConfiguration",
                "DatabaseName", "Description", "LakeFormationConfiguration", "RecrawlPolicy", "Role",
                "SchemaChangePolicy", "TablePrefix", "Targets").put("Name", target.name());
        String schedule = text(values.path("Schedule"), "ScheduleExpression");
        if (schedule != null) {
            crawler.put("Schedule", schedule);
        }
        put(r, target, crawler, crawler.deepCopy(), GlueResourceType.CRAWLER, ctx.resolveTags(props, "Tags"), ctx);
    }

    private void trigger(StackResource r, JsonNode props, JsonNode values, boolean stub, ProvisionContext ctx) {
        Target target = target(r, props, text(values, "Name"), stub, ctx);
        if (target == null) {
            return;
        }
        ObjectNode definition = take(values, "Actions", "Description", "EventBatchingCondition", "Predicate",
                "Schedule");
        ObjectNode create = definition.deepCopy().setAll(take(values, "StartOnCreation", "Type", "WorkflowName"));
        ObjectNode update = MAPPER.createObjectNode().put("Name", target.name());
        update.set("TriggerUpdate", definition);
        put(r, target, create.put("Name", target.name()), update, GlueResourceType.TRIGGER,
                ctx.resolveTags(props, "Tags"), ctx);
    }

    private void workflow(StackResource r, JsonNode props, JsonNode values, boolean stub, ProvisionContext ctx) {
        Target target = target(r, props, text(values, "Name"), stub, ctx);
        if (target == null) {
            return;
        }
        ObjectNode workflow = take(values, "DefaultRunProperties", "Description", "MaxConcurrentRuns")
                .put("Name", target.name());
        put(r, target, workflow, workflow.deepCopy(), GlueResourceType.WORKFLOW, ctx.resolveTags(props, "Tags"), ctx);
    }

    /** {@code UpdateConnection} redefines the connection, so an update clears what the template drops. */
    private void connection(StackResource r, JsonNode props, JsonNode values, boolean stub, ProvisionContext ctx) {
        ObjectNode input = structure(values, "ConnectionInput");
        Target target = target(r, props, text(input, "Name"), stub, ctx);
        if (target == null) {
            return;
        }
        ObjectNode create = take(values, "CatalogId");
        create.set("ConnectionInput", input.put("Name", target.name()));
        put(r, target, create, create.deepCopy().put("Name", target.name()), GlueResourceType.CONNECTION,
                ctx.resolveTags(props, "Tags"), ctx);
        r.getAttributes().put("Name", target.name());
    }

    private void classifier(StackResource r, JsonNode props, JsonNode values, boolean stub, ProvisionContext ctx) {
        ObjectNode classifier = MAPPER.createObjectNode();
        ObjectNode chosen = MAPPER.createObjectNode();
        for (String kind : List.of("CsvClassifier", "GrokClassifier", "JsonClassifier", "XMLClassifier")) {
            if (values.hasNonNull(kind)) {
                chosen = structure(values, kind);
                classifier.set(kind, chosen);
            }
        }
        Target target = target(r, props, text(chosen, "Name"), stub, ctx);
        if (target == null) {
            return;
        }
        chosen.put("Name", target.name());
        rename(chosen, "ContainsCustomDatatype", "CustomDatatypes");
        put(r, target, classifier, classifier.deepCopy(), null, Map.of(), ctx);
        r.getAttributes().put("Name", target.name());
    }

    private void securityConfiguration(StackResource r, JsonNode props, JsonNode values, boolean stub,
                                       ProvisionContext ctx) {
        Target target = target(r, props, text(values, "Name"), stub, ctx);
        if (target == null) {
            return;
        }
        ObjectNode encryption = structure(values, "EncryptionConfiguration");
        rename(encryption, "S3Encryptions", "S3Encryption");
        ObjectNode configuration = MAPPER.createObjectNode().put("Name", target.name());
        configuration.set("EncryptionConfiguration", encryption);
        put(r, target, configuration, null, null, Map.of(), ctx);
    }

    private void dataQualityRuleset(StackResource r, JsonNode props, JsonNode values, boolean stub,
                                    ProvisionContext ctx) {
        Target target = target(r, props, text(values, "Name"), stub, ctx);
        if (target == null) {
            return;
        }
        ObjectNode create = take(values, "ClientToken", "Description", "Ruleset", "TargetTable")
                .put("Name", target.name());
        put(r, target, create, take(create, "Name", "Description", "Ruleset"), GlueResourceType.DATA_QUALITY_RULESET,
                ctx.resolveTags(props, "Tags"), ctx);
    }

    private void customEntityType(StackResource r, JsonNode props, JsonNode values, boolean stub,
                                  ProvisionContext ctx) {
        Target target = target(r, props, text(values, "Name"), stub, ctx);
        if (target == null) {
            return;
        }
        ctx.requireCreate(r, props);
        if (target.update()) {
            ctx.requireDelete(r);
        }
        put(r, target, take(values, "ContextWords", "RegexString").put("Name", target.name()), null,
                GlueResourceType.CUSTOM_ENTITY_TYPE, ctx.resolveTags(props, "Tags"), ctx);
    }

    /** The resource a deploy is for: {@code update} when the stack has it already. */
    private record Target(String name, boolean update, String digest) { }

    /** Null when the resource already has the template's values. */
    private static Target target(StackResource r, JsonNode props, String name, boolean stub, ProvisionContext ctx) {
        NamedChange change = ctx.changes(r.getResourceType(), props, name, r.getLogicalId(), NAME_MAX, false,
                UnaryOperator.identity(), stub);
        boolean update = ctx.isUpdate() && !stub && !change.replaces();
        if (!update) {
            ctx.requireCreate(r, props);
        }
        String digest = SettledValues.digest(props, ctx);
        return update && SettledValues.unchanged(r, props, digest, ctx) ? null
                : new Target(change.name(), update, digest);
    }

    /**
     * Creates the resource, or changes it. A null {@code update} is for a type Glue has no update call for: it is
     * created again under its name.
     */
    private void put(StackResource r, Target target, ObjectNode create, ObjectNode update, GlueResourceType tagged,
                     Map<String, String> tags, ProvisionContext ctx) {
        String type = r.getResourceType();
        String region = ctx.region();
        String arn = tagged == null ? null : glue.arn(tagged, target.name(), region);
        if (!target.update()) {
            create(type, target.name(), create, tags, region);
            r.setPhysicalId(target.name());
        } else if (update != null) {
            change(r, arn, tags, ctx, () -> call("Update" + entity(type), update, region));
        } else {
            Map<String, String> held = arn == null ? Map.of() : glue.getTags(arn, region);
            change(r, arn, tags, ctx, () -> {
                delete(type, target.name(), region);
                create(type, target.name(), create, held, region);
            });
        }
        settle(r, tags, target.digest());
    }

    @Override
    Object held(String resourceType, String name, String region) {
        return switch (resourceType) {
            case CLASSIFIER -> glue.getClassifier(name);
            case CONNECTION -> withoutPasswords(glue.getConnection(name, false));
            case CRAWLER -> glue.getCrawler(name);
            case DATA_QUALITY_RULESET -> glue.getDataQualityRuleset(name, region);
            case JOB -> glue.getJob(name);
            case SECURITY_CONFIGURATION -> glue.getSecurityConfiguration(name, region);
            case TRIGGER -> glue.getTrigger(name);
            case WORKFLOW -> glue.getWorkflow(name);
            case CUSTOM_ENTITY_TYPE -> {
                ObjectNode pattern = MAPPER.valueToTree(call("GetCustomEntityType", named(name), region));
                pattern.set("Tags", MAPPER.valueToTree(
                        glue.getTags(glue.arn(GlueResourceType.CUSTOM_ENTITY_TYPE, name, region), region)));
                yield pattern;
            }
            default -> throw new IllegalArgumentException("Unhandled resource type " + resourceType);
        };
    }

    /**
     * {@code connection} as its snapshot keeps it: without the passwords of its properties, which are held in memory
     * under an id the snapshot names, and with a digest of each.
     */
    private static ObjectNode withoutPasswords(Connection connection) {
        ObjectNode node = MAPPER.valueToTree(connection);
        if (!(node.path("ConnectionProperties") instanceof ObjectNode properties)) {
            return node;
        }
        Map<String, String> passwords = new LinkedHashMap<>();
        ObjectNode digests = MAPPER.createObjectNode();
        for (String key : GlueService.connectionPasswordProperties()) {
            if (properties.hasNonNull(key)) {
                String password = JsonNodes.asText(properties.remove(key));
                passwords.put(key, password);
                digests.put(key, Digests.sha256Hex(password));
            }
        }
        if (!passwords.isEmpty()) {
            String id = UUID.randomUUID().toString();
            HELD_PASSWORDS.put(id, passwords);
            node.set(PASSWORDS_MEMBER, MAPPER.createObjectNode().put("held", id).set("digests", digests));
        }
        return node;
    }

    /**
     * Puts the passwords {@code recorded} names back into {@code connection}: the ones held for the update, or, when
     * they are gone, the connection's own where its digest is the recorded one. A password that the update changed
     * and that is no longer held cannot be put back, so the rollback fails and says which.
     */
    private void putBackPasswords(Connection connection, JsonNode recorded, String name) {
        String id = JsonNodes.asText(recorded.path("held"), null);
        Map<String, String> held = id == null ? Map.of() : HELD_PASSWORDS.getOrDefault(id, Map.of());
        Map<String, String> properties = connection.getConnectionProperties();
        for (String key : GlueService.connectionPasswordProperties()) {
            String digest = JsonNodes.asText(recorded.path("digests").path(key), null);
            if (digest != null) {
                properties.put(key, held.containsKey(key) ? held.get(key) : unchangedPassword(name, key, digest));
            }
        }
    }

    private String unchangedPassword(String name, String key, String digest) {
        Map<String, String> current = glue.getConnection(name, false).getConnectionProperties();
        String password = current == null ? null : current.get(key);
        if (password == null || !Digests.sha256Hex(password).equals(digest)) {
            throw new AwsException("ValidationError", "The " + key + " of connection " + name + " was changed by the "
                    + "update and is no longer held, so it cannot be put back", 400);
        }
        return password;
    }

    @Override
    void release(JsonNode held) {
        String id = JsonNodes.asText(held.path(PASSWORDS_MEMBER).path("held"), null);
        if (id != null) {
            HELD_PASSWORDS.remove(id);
        }
    }

    @Override
    void restore(String resourceType, String name, JsonNode held, String region) {
        if (CUSTOM_ENTITY_TYPE.equals(resourceType)) {
            delete(resourceType, name, region);
            call("CreateCustomEntityType", held, region);
            return;
        }
        if (CONNECTION.equals(resourceType)) {
            ObjectNode definition = MAPPER.convertValue(held, ObjectNode.class);
            JsonNode passwords = definition.remove(PASSWORDS_MEMBER);
            Connection connection = MAPPER.convertValue(definition, Connection.class);
            if (passwords != null) {
                putBackPasswords(connection, passwords, name);
            }
            glue.restore(connection, region);
            return;
        }
        Class<?> model = switch (resourceType) {
            case CLASSIFIER -> Classifier.class;
            case CRAWLER -> Crawler.class;
            case DATA_QUALITY_RULESET -> DataQualityRuleset.class;
            case JOB -> Job.class;
            case SECURITY_CONFIGURATION -> SecurityConfiguration.class;
            case TRIGGER -> Trigger.class;
            case WORKFLOW -> Workflow.class;
            default -> throw new IllegalArgumentException("Unhandled resource type " + resourceType);
        };
        glue.restore(MAPPER.convertValue(held, model), region);
    }

    @Override
    ObjectNode deletion(String resourceType, String name) {
        return switch (resourceType) {
            // Cloud Control names a connection CatalogId|Name.
            case CONNECTION -> MAPPER.createObjectNode().put("ConnectionName", name.replaceFirst("^\\d{12}\\|", ""));
            case JOB -> MAPPER.createObjectNode().put("JobName", name);
            default -> named(name);
        };
    }

    private static ObjectNode named(String name) {
        return MAPPER.createObjectNode().put("Name", name);
    }

    /** Glue deletes no crawler that is running, so CloudFormation stops one first. */
    @Override
    public void delete(String resourceType, String name, String region) {
        try {
            super.delete(resourceType, name, region);
        } catch (AwsException refused) {
            if (!"CrawlerRunningException".equals(refused.getErrorCode())) {
                throw refused;
            }
            call("StopCrawler", named(name), region);
            super.delete(resourceType, name, region);
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
