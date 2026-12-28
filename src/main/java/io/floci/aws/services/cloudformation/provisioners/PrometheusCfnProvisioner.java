package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.aps.ApsAnomalyDetectorService;
import io.floci.aws.services.aps.ApsRequestShapes;
import io.floci.aws.services.aps.ApsService;
import io.floci.aws.services.aps.ApsWorkspaceKeys;
import io.floci.aws.services.aps.model.AnomalyDetector;
import io.floci.aws.services.aps.model.LabelSetLimit;
import io.floci.aws.services.aps.model.LoggingConfiguration;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.aps.model.QueryLoggingConfiguration;
import io.floci.aws.services.aps.model.WorkspaceConfiguration;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Provisions the workspaces of Amazon Managed Service for Prometheus and their rule groups namespaces, anomaly
 * detectors and resource policies. {@code Ref} is the ARN of each, and of its workspace for a resource policy.
 */
@ApplicationScoped
public class PrometheusCfnProvisioner extends InPlaceCfnLifecycle {

    /** The properties of a workspace and what {@link #contents} calls them. */
    private static final Map<String, String> CONTENTS = Map.of("Alias", "Alias",
            "AlertManagerDefinition", "Definition", "LoggingConfiguration", "Logs",
            "QueryLoggingConfiguration", "Queries", "WorkspaceConfiguration", "WorkspaceConfiguration");
    /** The contents of a workspace that it has or lacks, and what the requests for each are called. */
    private static final Map<String, String> PARTS = Map.of("Definition", "AlertManagerDefinition",
            "Logs", "LoggingConfiguration", "Queries", "QueryLoggingConfiguration");
    private static final String WORKSPACE = "AWS::APS::Workspace";
    private static final String RULES = "AWS::APS::RuleGroupsNamespace";
    private static final String DETECTOR = "AWS::APS::AnomalyDetector";
    private static final String POLICY = "AWS::APS::ResourcePolicy";

    private static final Duration DETECTOR_TIMEOUT = Duration.ofMinutes(30);
    private static final String GONE = "ResourceNotFoundException";

    private final ApsService workspaces;
    private final ApsAnomalyDetectorService detectors;
    private final ApsWorkspaceKeys keys;
    private final CfnOperationCaller operationCaller;
    private final CfnResourceAccess access;

    @Inject
    public PrometheusCfnProvisioner(ApsService workspaces, ApsAnomalyDetectorService detectors, ApsWorkspaceKeys keys,
                                    CfnOperationCaller operationCaller, CfnResourceAccess access) {
        this.workspaces = workspaces;
        this.detectors = detectors;
        this.keys = keys;
        this.operationCaller = operationCaller;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(WORKSPACE, RULES, DETECTOR, POLICY);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        String type = r.getResourceType();
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(type, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = POLICY.equals(type) ? Map.of() : ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case WORKSPACE -> workspace(r, values, tags, creates, left(r, props, creates, ctx), ctx);
            case RULES -> rules(r, values, tags, creates, ctx);
            case DETECTOR -> detector(r, values, tags, creates, ctx);
            case POLICY -> policy(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void workspace(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                           Predicate<String> left, ProvisionContext ctx) {
        String region = ctx.region();
        String key = text(values, "KmsKeyArn");
        ObjectNode request = MAPPER.createObjectNode();
        put(request, "alias", text(values, "Alias"));
        put(request, "kmsKeyArn", key);
        ApsRequestShapes.check("CreateWorkspace", request);
        ObjectNode wanted = take(values, "Alias", "WorkspaceConfiguration");
        String definition = text(values, "AlertManagerDefinition");
        put(wanted, "Definition", definition == null ? null : encoded(definition));
        put(wanted, "Logs", given(values.path("LoggingConfiguration"), "LogGroupArn"));
        JsonNode queries = values.path("QueryLoggingConfiguration").path("Destinations").path(0);
        if (!queries.isMissingNode()) {
            wanted.putObject("Queries").put("LogGroupArn", text(queries.path("CloudWatchLogs"), "LogGroupArn"))
                    .put("QspThreshold", queries.path("Filters").path("QspThreshold").asLong());
        }
        ObjectNode now = creates ? MAPPER.createObjectNode() : contents(id(r.getPhysicalId()), region);
        // Each of these has actions of its own, so what the update does not change is what the workspace has.
        CONTENTS.forEach((property, content) -> {
            if (left.test(property)) {
                keep(wanted, content, now);
            }
        });
        if (creates) {
            requireLogDelivery(wanted, region);
            PrometheusWorkspace made = workspaces.createWorkspace(region, text(values, "Alias"), tags, key, null,
                    workspaceArn -> keys.create(key, workspaceArn, operationCaller.caller(region)));
            r.setPhysicalId(made.getArn());
            write(made.getWorkspaceId(), wanted, false, region);
        } else {
            requireParts(r, now, wanted, ctx);
            change(r, r.getPhysicalId(), tags, ctx, () -> write(id(r.getPhysicalId()), wanted, false, region));
        }
        PrometheusWorkspace workspace = workspaces.describeWorkspace(region, id(r.getPhysicalId()));
        r.getAttributes().put("Arn", workspace.getArn());
        r.getAttributes().put("WorkspaceId", workspace.getWorkspaceId());
        r.getAttributes().put("PrometheusEndpoint", workspace.getPrometheusEndpoint());
    }

    /**
     * Asks who creates the stack for the CloudWatch Logs action that the API asks its caller for when a logging
     * configuration of the workspace is made.
     */
    private void requireLogDelivery(JsonNode wanted, String region) {
        if (access.enforces() && (wanted.has("Logs") || wanted.has("Queries"))) {
            access.requireAllowed("logs:CreateLogDelivery", "*", Map.of(), region);
        }
    }

    /**
     * Requires the request that {@link #write} makes for each part, which hangs on whether the workspace has one, and
     * for a logging configuration the CloudWatch Logs action that the API asks its caller for; of the rollback, those
     * that undo it.
     */
    private static void requireParts(StackResource r, JsonNode now, JsonNode wanted, ProvisionContext ctx) {
        JsonNode request = MAPPER.createObjectNode().put("workspaceId", id(r.getPhysicalId()));
        PARTS.forEach((content, part) -> {
            if (Objects.equals(now.get(content), wanted.get(content))) {
                return;
            }
            boolean logs = !"Definition".equals(content);
            String change = logs ? "Update" : "Put";
            String makes = !now.has(content) ? "Create" : wanted.has(content) ? change : "Delete";
            String undoes = !now.has(content) ? "Delete" : wanted.has(content) ? change : "Create";
            ctx.requireMove(r, "aps:" + makes + part, "aps:" + undoes + part, request);
            if (logs) {
                ctx.requireMove(r, "logs:" + makes + "LogDelivery", "logs:" + undoes + "LogDelivery",
                        MAPPER.createObjectNode());
            }
        });
    }

    /** What a workspace has beside its key and its tags, in the form {@link #write} takes. */
    private ObjectNode contents(String id, String region) {
        ObjectNode contents = MAPPER.createObjectNode();
        put(contents, "Alias", workspaces.describeWorkspace(region, id).getAlias());
        put(contents, "Definition", present(() ->
                workspaces.describeAlertManagerDefinition(region, id).getEncodedData()));
        put(contents, "Logs", present(() -> workspaces.describeLoggingConfiguration(region, id).getLogGroupArn()));
        QueryLoggingConfiguration queries = present(() -> workspaces.describeQueryLoggingConfiguration(region, id));
        if (queries != null) {
            contents.putObject("Queries").put("LogGroupArn", queries.getLogGroupArn())
                    .put("QspThreshold", queries.getQspThreshold());
        }
        WorkspaceConfiguration configuration = workspaces.describeWorkspaceConfiguration(region, id);
        ObjectNode settings = contents.putObject("WorkspaceConfiguration")
                .put("RetentionPeriodInDays", configuration.getRetentionPeriodInDays())
                .put("OutOfOrderTimeWindowInSeconds", configuration.getOutOfOrderTimeWindowInSeconds())
                .put("RuleQueryOffsetInSeconds", configuration.getRuleQueryOffsetInSeconds());
        settings.putArray("LimitsPerLabelSets");
        configuration.getLimitsPerLabelSet().forEach(limit -> {
            ObjectNode entry = settings.withArray("LimitsPerLabelSets").addObject();
            ObjectNode limits = entry.putObject("Limits");
            if (limit.getMaxSeries() != null) {
                limits.put("MaxSeries", limit.getMaxSeries());
            }
            entry.putArray("LabelSet");
            limit.getLabelSet().forEach((name, value) ->
                    entry.withArray("LabelSet").addObject().put("Name", name).put("Value", value));
        });
        return contents;
    }

    /**
     * Gives the workspace what {@code wanted} has, which it had before when {@code restores}. It loses what is not
     * there, but for its configuration.
     */
    private void write(String id, JsonNode wanted, boolean restores, String region) {
        ObjectNode now = contents(id, region);
        if (!Objects.equals(now.get("Alias"), wanted.get("Alias"))) {
            workspaces.updateWorkspaceAlias(region, id, text(wanted, "Alias"));
        }
        String definition = text(wanted, "Definition");
        if (!Objects.equals(text(now, "Definition"), definition)) {
            if (definition == null) {
                workspaces.deleteAlertManagerDefinition(region, id);
            } else if (restores) {
                workspaces.restoreAlertManagerDefinition(region, id, definition);
            } else if (now.has("Definition")) {
                workspaces.putAlertManagerDefinition(region, id, definition);
            } else {
                workspaces.createAlertManagerDefinition(region, id, definition);
            }
        }
        String logs = text(wanted, "Logs");
        if (!Objects.equals(text(now, "Logs"), logs)) {
            logs(id, logs, now.has("Logs"), region);
        }
        if (!Objects.equals(now.get("Queries"), wanted.get("Queries"))) {
            queries(id, wanted.path("Queries"), now.has("Queries"), region);
        }
        JsonNode settings = wanted.path("WorkspaceConfiguration");
        if (!settings.isEmpty() && !settings.equals(now.get("WorkspaceConfiguration"))) {
            workspaces.updateWorkspaceConfiguration(region, id, labelSets(settings),
                    number(settings, "RetentionPeriodInDays"), number(settings, "OutOfOrderTimeWindowInSeconds"),
                    number(settings, "RuleQueryOffsetInSeconds"));
        }
    }

    private void logs(String id, String logGroup, boolean exists, String region) {
        if (logGroup == null) {
            workspaces.deleteLoggingConfiguration(region, id, null);
            return;
        }
        ApsRequestShapes.check("CreateLoggingConfiguration",
                MAPPER.createObjectNode().put("workspaceId", id).put("logGroupArn", logGroup));
        if (exists) {
            workspaces.updateLoggingConfiguration(region, id, logGroup, null);
        } else {
            workspaces.createLoggingConfiguration(region, id, logGroup, null);
        }
        LoggingConfiguration made = workspaces.describeLoggingConfiguration(region, id);
        requireActive(made.getStatus(), made.getStatusReason());
    }

    private void queries(String id, JsonNode wanted, boolean exists, String region) {
        if (wanted.isMissingNode()) {
            workspaces.deleteQueryLoggingConfiguration(region, id, null);
            return;
        }
        String logGroup = text(wanted, "LogGroupArn");
        long threshold = wanted.path("QspThreshold").asLong();
        ObjectNode request = MAPPER.createObjectNode().put("workspaceId", id);
        ObjectNode destination = request.putArray("destinations").addObject();
        destination.putObject("cloudWatchLogs").put("logGroupArn", logGroup);
        destination.putObject("filters").put("qspThreshold", threshold);
        ApsRequestShapes.check("CreateQueryLoggingConfiguration", request);
        if (exists) {
            workspaces.updateQueryLoggingConfiguration(region, id, logGroup, threshold, null);
        } else {
            workspaces.createQueryLoggingConfiguration(region, id, logGroup, threshold, null);
        }
        QueryLoggingConfiguration made = workspaces.describeQueryLoggingConfiguration(region, id);
        requireActive(made.getStatus(), made.getStatusReason());
    }

    private static List<LabelSetLimit> labelSets(JsonNode settings) {
        return !settings.hasNonNull("LimitsPerLabelSets") ? null
                : settings.get("LimitsPerLabelSets").valueStream().map(limit -> {
                    Map<String, String> labels = new LinkedHashMap<>();
                    limit.path("LabelSet").forEach(label -> labels.put(text(label, "Name"), text(label, "Value")));
                    JsonNode series = limit.path("Limits").path("MaxSeries");
                    return new LabelSetLimit(labels, series.isNumber() ? series.asLong() : null);
                }).toList();
    }

    private void rules(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                       ProvisionContext ctx) {
        String region = ctx.region();
        String data = encoded(text(values, "Data"));
        if (creates) {
            String workspace = workspaceId(text(values, "Workspace"), region);
            String name = text(values, "Name");
            create(RULES, name, "ConflictException", () -> r.setPhysicalId(
                    workspaces.createRuleGroupsNamespace(region, workspace, name, data, tags).getArn()));
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                String[] parts = parts(r.getPhysicalId());
                workspaces.putRuleGroupsNamespace(region, parts[0], parts[1], data);
            });
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
    }

    private void detector(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                          ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = (ObjectNode) BatchCfnKeys.camelCased(
                take(values, "Configuration", "EvaluationIntervalInSeconds", "MissingDataAction"));
        if (values.hasNonNull("Labels")) {
            ObjectNode labels = request.putObject("labels");
            values.get("Labels").forEach(label -> labels.put(text(label, "Key"), text(label, "Value")));
        }
        if (creates) {
            String workspace = workspaceId(text(values, "Workspace"), region);
            request.put("alias", text(values, "Alias")).set("tags", MAPPER.valueToTree(tags));
            ApsRequestShapes.check("CreateAnomalyDetector", request.deepCopy().put("workspaceId", workspace));
            r.setPhysicalId(detectors.createAnomalyDetector(region, workspace, request).getArn());
            requireActive(settled(r.getPhysicalId(), region));
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                configure(r.getPhysicalId(), request, region);
                requireActive(settled(r.getPhysicalId(), region));
            });
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
    }

    /** Gives the detector the settings of {@code request} once it has settled, as it takes none before. */
    private void configure(String arn, ObjectNode request, String region) {
        String[] parts = parts(arn);
        ApsRequestShapes.check("PutAnomalyDetector",
                request.deepCopy().put("workspaceId", parts[0]).put("anomalyDetectorId", parts[1]));
        settled(arn, region);
        detectors.putAnomalyDetector(region, parts[0], parts[1], request);
    }

    /** The detector once its first evaluation has succeeded or failed. */
    private AnomalyDetector settled(String arn, String region) {
        String[] parts = parts(arn);
        Instant deadline = Instant.now().plus(DETECTOR_TIMEOUT);
        AnomalyDetector detector = detectors.describeAnomalyDetector(region, parts[0], parts[1]);
        while (("CREATING".equals(detector.getStatus()) || "UPDATING".equals(detector.getStatus()))
                && Instant.now().isBefore(deadline)) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for the anomaly detector " + arn, e);
            }
            detector = detectors.describeAnomalyDetector(region, parts[0], parts[1]);
        }
        return detector;
    }

    private static void requireActive(AnomalyDetector detector) {
        requireActive(detector.getStatus(), detector.getStatusReason());
    }

    private static void requireActive(String status, String reason) {
        if (!"ACTIVE".equals(status)) {
            throw new AwsException("NotStabilized", "The status is " + status + (reason == null ? "" : ": " + reason),
                    400);
        }
    }

    private void policy(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        String arn = creates ? text(values, "WorkspaceArn") : r.getPhysicalId();
        String workspace = creates ? workspaceId(arn, region) : id(arn);
        String document = text(values, "PolicyDocument");
        ObjectNode request = MAPPER.createObjectNode().put("workspaceId", workspace).put("policyDocument", document);
        ApsRequestShapes.check("PutResourcePolicy", request);
        access.require("aps:PutResourcePolicy", request, region);
        if (creates) {
            create(POLICY, arn, "ConflictException", () -> workspaces.putResourcePolicy(region, workspace, document,
                    ApsService.NO_POLICY, null));
            r.setPhysicalId(arn);
        } else {
            change(r, null, Map.of(), ctx, () -> workspaces.putResourcePolicy(region, workspace, document, null, null));
        }
    }

    /** The ID of the workspace {@code arn}, one of the account's in the Region. */
    private String workspaceId(String arn, String region) {
        String id = id(arn);
        if (!workspaces.describeWorkspace(region, id).getArn().equals(arn)) {
            throw new AwsException(GONE, "Workspace not found: " + arn, 404);
        }
        return id;
    }

    private static String id(String workspaceArn) {
        return AwsArnUtils.afterLastSlash(workspaceArn);
    }

    /** The ID of the workspace and the name or ID of what {@code arn} names in it. */
    private static String[] parts(String arn) {
        return AwsArnUtils.parse(arn).resourceAfterType().split("/", 2);
    }

    private static String encoded(String document) {
        return Base64.getEncoder().encodeToString(document.getBytes(StandardCharsets.UTF_8));
    }

    /** The text {@code name}, null for an empty one, which the schema lets a template give for none. */
    private static String given(JsonNode values, String name) {
        String value = text(values, name);
        return value == null || value.isEmpty() ? null : value;
    }

    private static void put(ObjectNode node, String name, String value) {
        if (value != null) {
            node.put(name, value);
        }
    }

    /** What {@code read} gives, null when the workspace has none. */
    private static <T> T present(Supplier<T> read) {
        try {
            return read.get();
        } catch (AwsException e) {
            if (GONE.equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case WORKSPACE -> workspaces.deleteWorkspace(region, id(physicalId));
                case RULES -> {
                    String[] parts = parts(physicalId);
                    workspaces.deleteRuleGroupsNamespace(region, parts[0], parts[1]);
                }
                case DETECTOR -> {
                    String[] parts = parts(physicalId);
                    detectors.deleteAnomalyDetector(region, parts[0], parts[1], null);
                }
                default -> {
                    access.require("aps:DeleteResourcePolicy",
                            MAPPER.createObjectNode().put("workspaceId", id(physicalId)), region);
                    workspaces.deleteResourcePolicy(region, id(physicalId), null, null);
                }
            }
        }, GONE);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case WORKSPACE -> contents(id(physicalId), region);
            case RULES -> {
                String[] parts = parts(physicalId);
                yield Map.of("data", workspaces.describeRuleGroupsNamespace(region, parts[0], parts[1])
                        .getEncodedData());
            }
            case DETECTOR -> settings(physicalId, region);
            default -> Map.of("document", workspaces.describeResourcePolicy(region, id(physicalId))
                    .getPolicyDocument());
        };
    }

    /** The members of the request that gives the detector the settings it has. */
    private ObjectNode settings(String arn, String region) {
        String[] parts = parts(arn);
        AnomalyDetector detector = detectors.describeAnomalyDetector(region, parts[0], parts[1]);
        ObjectNode request = MAPPER.createObjectNode()
                .put("evaluationIntervalInSeconds", detector.getEvaluationIntervalInSeconds());
        request.set("configuration", MAPPER.readTree(detector.getConfiguration()));
        request.set("labels", MAPPER.valueToTree(detector.getLabels()));
        if (detector.getMissingDataAction() != null) {
            request.set("missingDataAction", MAPPER.readTree(detector.getMissingDataAction()));
        }
        return request;
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case WORKSPACE -> write(id(physicalId), held, true, region);
            case RULES -> {
                String[] parts = parts(physicalId);
                workspaces.restoreRuleGroupsNamespace(region, parts[0], parts[1], text(held, "data"));
            }
            case DETECTOR -> configure(physicalId, (ObjectNode) held, region);
            default -> workspaces.putResourcePolicy(region, id(physicalId), text(held, "document"), null, null);
        }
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
