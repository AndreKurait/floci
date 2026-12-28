package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codepipeline.CodePipelineResourceType;
import io.floci.aws.services.codepipeline.CodePipelineService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * CloudFormation provisioning for CodePipeline: {@code AWS::CodePipeline::Pipeline},
 * {@code AWS::CodePipeline::CustomActionType}, and {@code AWS::CodePipeline::Webhook}.
 *
 * <p>CloudFormation properties are PascalCase while the CodePipeline API is camelCase;
 * a recursive first-letter-lowercase transform is lossless for this resource schema, so
 * the resolved properties become the API request directly.</p>
 */
@ApplicationScoped
public class CodePipelineCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(CodePipelineCfnProvisioner.class);
    private static final String PIPELINE = "AWS::CodePipeline::Pipeline";
    private static final String WEBHOOK = "AWS::CodePipeline::Webhook";
    private static final String TRANSITIONS = "DisableInboundStageTransitions";
    // Configuration holds provider-defined keys that action executors match verbatim.
    private static final ApiShapeConverter.Rules API_SHAPE =
            new ApiShapeConverter.Rules(Map.of(), Set.of("Configuration"), Set.of(), false);

    private final CodePipelineService codePipelineService;
    private final RegionResolver regionResolver;
    private final ObjectMapper mapper;

    @Inject
    public CodePipelineCfnProvisioner(CodePipelineService codePipelineService,
                                      RegionResolver regionResolver, ObjectMapper mapper) {
        this.codePipelineService = codePipelineService;
        this.regionResolver = regionResolver;
        this.mapper = mapper;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(PIPELINE,
                "AWS::CodePipeline::CustomActionType",
                WEBHOOK);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return PIPELINE.equals(resourceType)
                ? properties.identifying(id -> codePipelineService.handle("GetPipeline", mapper.createObjectNode()
                        .put("name", id.getFirst()), region, regionResolver.getAccountId()) != null)
                : Optional.empty();
    }

    /** A custom action type's id is its own {@code category|Custom|provider|version}, which names no parent. */
    @Override
    public boolean idPrefixCanNameParent(String resourceType) {
        return !"AWS::CodePipeline::CustomActionType".equals(resourceType);
    }

    /** A stack saved when a create still took over a webhook of the name can have two resources on one webhook. */
    @Override
    public boolean writesOverExisting(String resourceType) {
        return WEBHOOK.equals(resourceType);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case PIPELINE -> provisionPipeline(r, props, ctx);
            case "AWS::CodePipeline::CustomActionType" -> provisionCustomActionType(r, props, ctx);
            case WEBHOOK -> provisionWebhook(r, props, ctx);
            default -> throw new IllegalStateException(
                    "CodePipelineCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    /** Each of the three requests succeeds for one that is gone already. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String account = regionResolver.getAccountId();
        switch (resourceType) {
            case PIPELINE -> codePipelineService.handle("DeletePipeline",
                    mapper.createObjectNode().put("name", physicalId), region, account);
            case "AWS::CodePipeline::CustomActionType" -> {
                String[] parts = physicalId.split("\\|");
                codePipelineService.handle("DeleteCustomActionType", mapper.createObjectNode()
                                .put("category", parts[0])
                                .put("provider", parts.length > 2 ? parts[2] : "")
                                .put("version", parts.length > 3 ? parts[3] : "1"),
                        region, account);
            }
            case WEBHOOK -> codePipelineService.handle("DeleteWebhook",
                    mapper.createObjectNode().put("name", physicalId), region, account);
            default -> { }
        }
    }

    /** The stages whose inbound transition the stack closed on the live pipeline, separated by commas. */
    static final String DISABLED_STAGES_ATTR = "__FlociCodePipelineDisabledStages";
    private static final String DEFAULT_REASON = "Disabled by CloudFormation";

    /** What a stage's inbound transition holds now: whether it is closed, and the reason it was closed with. */
    private record LiveTransition(boolean closed, String reason) { }

    private void provisionPipeline(StackResource r, JsonNode props, ProvisionContext ctx) {
        ObjectNode declaration = (ObjectNode) ApiShapeConverter.convert(ctx.engine().resolveNode(props), API_SHAPE);
        JsonNode transitions = declaration.remove("disableInboundStageTransitions");
        JsonNode tags = declaration.remove("tags");
        declaration.remove("restartExecutionOnUpdate");

        String previousPhysicalId = r.getPhysicalId();
        boolean update = previousPhysicalId != null && !previousPhysicalId.isBlank();
        String explicitName = JsonNodes.asText(declaration.path("name"), null);
        // Name is part of a pipeline's identity -- CodePipeline has no rename operation, so a
        // template Name that differs from the tracked physical ID is a replacement, not an
        // in-place update (UpdatePipeline would otherwise target/overwrite the wrong pipeline).
        boolean rename = update && explicitName != null && !explicitName.isBlank()
                && !explicitName.equals(previousPhysicalId);
        boolean create = !update || rename;
        String name = explicitName != null && !explicitName.isBlank()
                ? explicitName
                : (update ? previousPhysicalId : ctx.generatePhysicalName(r.getLogicalId(), 100, false));
        if (explicitName == null || explicitName.isBlank()) {
            declaration.put("name", name);
        }

        ObjectNode request = mapper.createObjectNode();
        request.set("pipeline", declaration);
        JsonNode response;
        if (create) {
            if (tags != null && tags.isArray() && !tags.isEmpty()) {
                request.set("tags", tags);
            }
            ctx.requireCreate(r, props);
            response = codePipelineService.handle("CreatePipeline", request, ctx.region(), ctx.accountId());
        } else if (ctx.leavesAllBut(PIPELINE, props, TRANSITIONS, "RestartExecutionOnUpdate", "Tags")) {
            // UpdatePipeline takes none of these, so the pipeline stays as it is.
            response = codePipelineService.handle("GetPipeline", mapper.createObjectNode().put("name", name),
                    ctx.region(), ctx.accountId());
        } else {
            response = codePipelineService.handle("UpdatePipeline", request, ctx.region(), ctx.accountId());
        }
        boolean leavesTransitions = !create && ctx.leaves(PIPELINE, props, TRANSITIONS);

        Set<String> desiredDisabledStages = new LinkedHashSet<>();
        if (transitions != null && transitions.isArray()) {
            for (JsonNode transition : transitions) {
                desiredDisabledStages.add(JsonNodes.asText(transition.path("stageName")));
            }
        }
        Set<String> declaredStages = declaredStages(declaration);
        Set<String> closedStages = new LinkedHashSet<>();
        Set<String> candidateStages = new LinkedHashSet<>();
        try {
            // DisableInboundStageTransitions is declarative, but only for the stages CloudFormation
            // itself disabled: a stage disabled externally (e.g. a manual gate) and never listed here
            // must be left alone. Re-enable only stages this resource previously disabled and has now
            // dropped from the list, tracked via DISABLED_STAGES_ATTR across deployments.
            Set<String> managed = null;
            Map<String, LiveTransition> live = Map.of();
            if (!create) {
                live = liveTransitions(name, ctx);
                String previouslyManaged = r.getAttributes().get(DISABLED_STAGES_ATTR);
                if (previouslyManaged != null) {
                    managed = new LinkedHashSet<>();
                    if (!previouslyManaged.isBlank()) {
                        managed.addAll(Arrays.asList(previouslyManaged.split(",")));
                    }
                    candidateStages.addAll(managed);
                } else {
                    // A resource stored before DISABLED_STAGES_ATTR existed has no record of what it
                    // previously disabled. Fall back to reconciling every declared stage rather than
                    // skipping reconciliation outright, which would leave a removed entry disabled
                    // forever after this one legacy update.
                    candidateStages.addAll(declaredStages);
                }
                if (ctx.restoresPrevious() || ctx.writesAll()) {
                    // The record above is the one from before the failed update, so the stages that update
                    // closed are not in it.
                    candidateStages.addAll(stagesTheFailedUpdateClosed(ctx, declaredStages, live));
                }
            }
            // The new gates are closed before the dropped ones are opened. A new entry the service refuses (a
            // stage the pipeline does not have) fails the update here, and the resource is then not replayed by
            // the rollback, so a gate opened before it would stay open with nothing to close it.
            for (String stageName : desiredDisabledStages) {
                if (closedBySomeoneElse(stageName, managed, live)) {
                    continue;
                }
                if (leavesTransitions && live.containsKey(stageName)) {
                    // It has an action of its own, which the update does not ask for: a gate opened since stays open.
                    if (managed == null || managed.contains(stageName)) {
                        closedStages.add(stageName);
                    }
                    continue;
                }
                JsonNode transition = null;
                for (JsonNode candidate : transitions) {
                    if (stageName.equals(JsonNodes.asText(candidate.path("stageName")))) {
                        transition = candidate;
                        break;
                    }
                }
                codePipelineService.handle("DisableStageTransition", mapper.createObjectNode()
                                .put("pipelineName", name)
                                .put("stageName", stageName)
                                .put("transitionType", "Inbound")
                                .put("reason", JsonNodes.asText(transition.path("reason"), DEFAULT_REASON)),
                        ctx.region(), ctx.accountId());
                closedStages.add(stageName);
            }
            for (String stageName : candidateStages) {
                // A stage the pipeline no longer has cannot be opened, and has nothing to open.
                if (!leavesTransitions && declaredStages.contains(stageName)
                        && !desiredDisabledStages.contains(stageName)) {
                    codePipelineService.handle("EnableStageTransition", mapper.createObjectNode()
                                    .put("pipelineName", name)
                                    .put("stageName", stageName)
                                    .put("transitionType", "Inbound"),
                            ctx.region(), ctx.accountId());
                }
            }
        } catch (RuntimeException e) {
            if (create) {
                // The pipeline was just created (fresh, or as a rename's replacement) and stage
                // reconciliation then failed. CloudFormation reverts this resource to its previous
                // physicalId on a failed update, so the half-provisioned pipeline must be torn down
                // now, or a corrected retry hits PipelineNameInUseException on the same name.
                CfnRollback.removeCreated(r, ctx, name, e, () -> codePipelineService.handle("DeletePipeline",
                        mapper.createObjectNode().put("name", name), ctx.region(), ctx.accountId()));
            }
            throw e;
        }
        String arn = AwsArnUtils.Arn.of("codepipeline", ctx.region(), ctx.accountId(), name).toString();
        if (!create) {
            // UpdatePipeline takes no tags.
            MovedTags.move(r, props, ctx, arn, this::tagCalls);
        }
        r.getAttributes().put(DISABLED_STAGES_ATTR, String.join(",", closedStages));
        r.setPhysicalId(name);
        r.getAttributes().put("Arn", arn);
        r.getAttributes().put("Version",
                String.valueOf(JsonNodes.asInt(response.path("pipeline").path("version"), 1)));
    }

    /** A custom action type keeps everything but its tags; the other types are put back by their properties. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete)
                || "AWS::CodePipeline::CustomActionType".equals(resource.getResourceType())
                && MovedTags.restore(resource, this::tagCalls);
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        String account = AwsArnUtils.parse(arn).accountId();
        return new MovedTags.Calls(() -> codePipelineService.storedTags(arn), keys -> {
            ObjectNode request = mapper.createObjectNode().put("resourceArn", arn);
            keys.forEach(request.putArray("tagKeys")::add);
            codePipelineService.handle("UntagResource", request, region, account);
        }, tags -> {
            ObjectNode request = mapper.createObjectNode().put("resourceArn", arn);
            request.set("tags", tagList(tags));
            codePipelineService.handle("TagResource", request, region, account);
        });
    }

    private ArrayNode tagList(Map<String, String> tags) {
        ArrayNode list = mapper.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("key", key).put("value", value));
        return list;
    }

    private static Set<String> declaredStages(JsonNode declaration) {
        Set<String> declared = new LinkedHashSet<>();
        for (JsonNode stage : declaration.path("stages")) {
            declared.add(JsonNodes.asText(stage.path("name")));
        }
        return declared;
    }

    /**
     * Whether the stage is closed and this resource is not the one that closed it: a stage the resource
     * records is its own, and one it does not record, found closed, was closed by an operator or another
     * tool, so it is neither closed again with the template's reason nor recorded, which would let a later
     * update or a rollback open it. A resource with no record at all (stored before the record existed)
     * cannot tell, and closes the stage as before.
     */
    private static boolean closedBySomeoneElse(String stageName, Set<String> managed,
                                               Map<String, LiveTransition> live) {
        LiveTransition transition = live.get(stageName);
        return managed != null && !managed.contains(stageName) && transition != null && transition.closed();
    }

    /** The transitions of the pipeline's stages as they are now; empty when they cannot be read. */
    private Map<String, LiveTransition> liveTransitions(String pipelineName, ProvisionContext ctx) {
        Map<String, LiveTransition> live = new HashMap<>();
        try {
            JsonNode state = codePipelineService.handle("GetPipelineState",
                    mapper.createObjectNode().put("name", pipelineName), ctx.region(), ctx.accountId());
            if (state != null) {
                for (JsonNode stage : state.path("stageStates")) {
                    JsonNode transition = stage.path("inboundTransitionState");
                    if (transition.isObject()) {
                        live.put(JsonNodes.asText(stage.path("stageName")), new LiveTransition(
                                !JsonNodes.asBoolean(transition.path("enabled"), true),
                                JsonNodes.asText(transition.path("disabledReason"), null)));
                    }
                }
            }
        } catch (RuntimeException e) {
            LOG.debugv("The transitions of pipeline {0} could not be read, so no stage is told apart: {1}",
                    pipelineName, e.getMessage());
            return new HashMap<>();
        }
        return live;
    }

    /**
     * The declared stages that the failed update closed itself, for the replay of a rollback and for the update
     * after one that was not undone. The template
     * the update started from lists them, but the resource's own record is the one from before that update
     * and does not name them. A stage the failed template lists is the update's own only when it is closed
     * now with the reason that template gave it: one an operator had closed before keeps the operator's
     * reason (the update leaves it alone), and one whose state cannot be read or does not match stays
     * closed. The failed template is read with the engine of the deployment that applied it, so a list or
     * a stage name written with {@code Fn::If} or {@code Ref} is seen. A rollback that continues opens
     * none where the stack does not know what the failed update declared.
     */
    private static Set<String> stagesTheFailedUpdateClosed(ProvisionContext ctx, Set<String> declared,
                                                           Map<String, LiveTransition> live) {
        Set<String> closed = new LinkedHashSet<>();
        if (ctx.priorProperties() == null) {
            return closed;
        }
        JsonNode transitions = ctx.priorEngine().resolveNode(ctx.priorProperties())
                .path("DisableInboundStageTransitions");
        if (!transitions.isArray()) {
            return closed;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode transition : transitions) {
            String stageName = JsonNodes.asText(transition.path("StageName"), null);
            if (stageName == null || !declared.contains(stageName) || !seen.add(stageName)) {
                continue;
            }
            LiveTransition now = live.get(stageName);
            if (now != null && now.closed()
                    && Objects.equals(now.reason(), JsonNodes.asText(transition.path("Reason"), DEFAULT_REASON))) {
                closed.add(stageName);
            }
        }
        return closed;
    }

    private void provisionCustomActionType(StackResource r, JsonNode props, ProvisionContext ctx) {
        ObjectNode request = (ObjectNode) ApiShapeConverter.convert(ctx.engine().resolveNode(props), API_SHAPE);
        String physicalId = JsonNodes.asText(request.path("category")) + "|Custom|"
                + JsonNodes.asText(request.path("provider")) + "|" + JsonNodes.asText(request.path("version"), "1");
        String previousPhysicalId = r.getPhysicalId();
        // Category/Provider/Version are this resource's identity — CodePipeline has no update
        // operation for a custom action type, so a change to any of them is a replacement: create
        // the new identity. The dispatcher deletes the old one once the update commits.
        if (previousPhysicalId == null || previousPhysicalId.isBlank()
                || !previousPhysicalId.equals(physicalId)) {
            ctx.requireCreate(r, props);
            codePipelineService.handle("CreateCustomActionType", request, ctx.region(), ctx.accountId());
        } else {
            MovedTags.move(r, props, ctx, AwsArnUtils.Arn.of("codepipeline", ctx.region(), ctx.accountId(),
                    CodePipelineResourceType.ACTION_TYPE.prefix() + "Custom/"
                            + physicalId.replace("|Custom|", "/").replace('|', '/')).toString(), this::tagCalls);
        }
        r.setPhysicalId(physicalId);
    }

    private void provisionWebhook(StackResource r, JsonNode props, ProvisionContext ctx) {
        ObjectNode webhook = (ObjectNode) ApiShapeConverter.convert(ctx.engine().resolveNode(props), API_SHAPE);
        JsonNode registerNode = webhook.remove("registerWithThirdParty");
        boolean register = registerNode != null && JsonNodes.asBoolean(registerNode, false);
        String previousPhysicalId = r.getPhysicalId();
        boolean update = previousPhysicalId != null && !previousPhysicalId.isBlank();
        String name = JsonNodes.asText(webhook.path("name"), null);
        if (name == null || name.isBlank()) {
            name = update ? previousPhysicalId : ctx.generatePhysicalName(r.getLogicalId(), 100, false);
            webhook.put("name", name);
        }
        ctx.requireCreate(r, props);
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        boolean kept = update && name.equals(previousPhysicalId);
        // PutWebhook writes over a webhook that has the name, which then is not this resource's to change or delete.
        if (!kept && webhookExists(name, ctx)) {
            throw CfnExceptions.alreadyExists(WEBHOOK, name);
        }
        JsonNode tags = webhook.remove("tags");
        ObjectNode request = mapper.createObjectNode();
        request.set("webhook", webhook);
        String arn = AwsArnUtils.Arn.of("codepipeline", ctx.region(), ctx.accountId(),
                CodePipelineResourceType.WEBHOOK.resource(name)).toString();
        if (kept) {
            // PutWebhook writes the webhook whole, so it is given the tags that the webhook has.
            request.set("tags", tagList(codePipelineService.storedTags(arn)));
        } else if (tags != null) {
            request.set("tags", tags);
        }
        // A webhook that only gets other tags may have been changed outside the stack since.
        if (!kept || !ctx.changesTagsAlone(r) || !webhookExists(name, ctx)) {
            JsonNode response = codePipelineService.handle("PutWebhook", request, ctx.region(), ctx.accountId());
            if (register) {
                codePipelineService.handle("RegisterWebhookWithThirdParty",
                        mapper.createObjectNode().put("webhookName", name), ctx.region(), ctx.accountId());
            }
            r.getAttributes().put("Url", JsonNodes.asText(response.path("webhook").path("url"), ""));
        }
        if (kept) {
            MovedTags.move(r, props, ctx, arn, this::tagCalls);
        }
        r.setPhysicalId(name);
        // Name is this resource's identity, so a rename leaves the webhook under the old name to the cleanup.
        ReplacementCleanup.record(r, ctx, attributesBefore, update && !kept);
    }

    private boolean webhookExists(String name, ProvisionContext ctx) {
        ObjectNode request = mapper.createObjectNode();
        while (true) {
            JsonNode page = codePipelineService.handle("ListWebhooks", request, ctx.region(), ctx.accountId());
            for (JsonNode webhook : page.path("webhooks")) {
                if (name.equals(JsonNodes.asText(webhook.path("definition").path("name"), null))) {
                    return true;
                }
            }
            String next = JsonNodes.asText(page.path("nextToken"), null);
            if (next == null) {
                return false;
            }
            request.put("nextToken", next);
        }
    }
}
