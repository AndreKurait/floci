package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codebuild.CodeBuildJsonHandler;
import io.floci.aws.services.codebuild.CodeBuildResourceType;
import io.floci.aws.services.codebuild.CodeBuildService;
import io.floci.aws.services.codebuild.model.Project;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * CloudFormation provisioning for CodeBuild: {@code AWS::CodeBuild::Project}.
 *
 * <p>CloudFormation properties are PascalCase while the CodeBuild API is camelCase; the
 * recursive first-letter-lowercase transform maps them, with one irregular field —
 * {@code BuildSpec} is {@code buildspec} (all lowercase) on the wire.</p>
 */
@ApplicationScoped
public class CodeBuildCfnProvisioner extends InPlaceCfnLifecycle {

    private static final Logger LOG = Logger.getLogger(CodeBuildCfnProvisioner.class);
    private static final String PROJECT = "AWS::CodeBuild::Project";
    private static final int NAME_MAX = 150;
    /** The project a create made, by {@link #identity}. */
    private static final String MADE_ATTR = "__FlociCodeBuildProject";
    private static final ApiShapeConverter.Rules API_SHAPE =
            new ApiShapeConverter.Rules(Map.of("BuildSpec", "buildspec"), Set.of(), Set.of(), false);

    /** What UpdateWebhook is sent for a setting the template dropped, since it keeps what a request leaves out. */
    private static final Map<String, JsonNode> WEBHOOK_DEFAULTS = Map.of(
            "filterGroups", JsonNodeFactory.instance.arrayNode(),
            "branchFilter", JsonNodeFactory.instance.stringNode(""),
            "buildType", JsonNodeFactory.instance.stringNode("BUILD"),
            "pullRequestBuildPolicy", JsonNodeFactory.instance.objectNode()
                    .put("requiresCommentApproval", "ALL_PULL_REQUESTS"));
    /** What CreateWebhook is given of a webhook: these, and the scope, which no update changes. */
    private static final Set<String> WEBHOOK_SETTINGS = Stream.concat(WEBHOOK_DEFAULTS.keySet().stream(),
            Stream.of("scopeConfiguration")).collect(Collectors.toUnmodifiableSet());

    private final CodeBuildJsonHandler codeBuildJsonHandler;
    private final CodeBuildService codeBuild;
    private final RegionResolver regionResolver;
    private final ObjectMapper mapper;

    @Inject
    public CodeBuildCfnProvisioner(CodeBuildJsonHandler codeBuildJsonHandler, CodeBuildService codeBuild,
                                   RegionResolver regionResolver, ObjectMapper mapper) {
        this.codeBuildJsonHandler = codeBuildJsonHandler;
        this.codeBuild = codeBuild;
        this.regionResolver = regionResolver;
        this.mapper = mapper;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(PROJECT);
    }

    /** Which request an update sends for its triggers hangs on the webhook the project has. */
    @Override
    public Set<String> requiredParts(String resourceType) {
        return Set.of("Triggers");
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return properties.identifying(id -> project(id.getFirst(), region).isPresent());
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        ObjectNode request = (ObjectNode) ApiShapeConverter.convert(ctx.engine().resolveNode(props), API_SHAPE);
        ProvisionContext.NamedChange change = ctx.changes(PROJECT, props, JsonNodes.asText(request.path("name"), null),
                r.getLogicalId(), NAME_MAX, false, UnaryOperator.identity(), stub);
        String name = change.name();
        request.put("name", name);

        if (ctx.isUpdate() && !stub && !change.replaces()) {
            // UpdateProject leaves what the request says nothing of, which may have been changed outside the stack.
            ObjectNode written = (ObjectNode) ApiShapeConverter.convert(
                    ctx.engine().resolveNode(ctx.written(PROJECT, props)), API_SHAPE);
            written.put("name", name);
            if (!written.has("tags") && !ctx.leaves(PROJECT, props, "Tags") && ctx.previouslyDeclared("Tags")) {
                written.putArray("tags");
            }
            boolean leavesTriggers = ctx.leaves(PROJECT, props, "Triggers");
            if (!leavesTriggers) {
                requireWebhookCall(r, name, request, ctx);
            }
            change(r, null, Map.of(), ctx, () -> {
                JsonNode response = handle("UpdateProject", written, ctx.region(), ctx.accountId());
                identify(r, name, response, ctx);
                // Both take requests of their own, whose rights an update that leaves these properties is not asked for.
                applyVisibility(r, props, request, response, ctx);
                if (!leavesTriggers) {
                    applyWebhook(r, request, response, ctx);
                }
            });
        } else {
            JsonNode response = handle("CreateProject", request, ctx.region(), ctx.accountId());
            identify(r, name, response, ctx);
            project(name, ctx.region()).ifPresent(project -> r.getAttributes().put(MADE_ATTR, identity(project)));
            applyVisibility(r, props, request, response, ctx);
            applyWebhook(r, request, response, ctx);
        }
    }

    private static void identify(StackResource r, String name, JsonNode response, ProvisionContext ctx) {
        r.setPhysicalId(name);
        r.getAttributes().put("Arn", JsonNodes.asText(response.path("project").path("arn"),
                AwsArnUtils.Arn.of("codebuild", ctx.region(), ctx.accountId(),
                        CodeBuildResourceType.PROJECT.prefix() + name).toString()));
    }

    private Optional<Project> project(String name, String region) {
        return codeBuild.batchGetProjects(region, List.of(name)).stream().findFirst();
    }

    /** What a project made later under the same name does not share. */
    private static String identity(Project project) {
        return project.getCreated() + " " + project.getName();
    }

    @Override
    Object held(String resourceType, String name, String region) {
        return project(name, region).orElseThrow(() -> new AwsException("ResourceNotFoundException",
                "Project not found: " + name, 400));
    }

    @Override
    void restore(String resourceType, String name, JsonNode held, String region) {
        codeBuild.restoreProject(region, MAPPER.convertValue(held, Project.class));
    }

    @Override
    void restoreTags(String resourceType, String name, JsonNode held, String region) {
        ObjectNode project = MAPPER.valueToTree(held(resourceType, name, region));
        keep(project, "tags", held);
        restore(resourceType, name, project, region);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    /** Leaves a project alone that somebody made under the name of the one the stack had made, which is gone. */
    @Override
    void deleteOwned(StackResource owner, String resourceType, String name, String region) {
        String made = owner.getAttributes().get(MADE_ATTR);
        boolean another = made != null && made.endsWith(" " + name)
                && project(name, region).map(CodeBuildCfnProvisioner::identity).filter(made::equals).isEmpty();
        if (!another) {
            delete(resourceType, name, region);
        }
    }

    // The tags of a project are part of it: UpdateProject changes them, and the rollback puts them back with it.

    @Override
    Map<String, String> heldTags(String arn, String region) {
        throw new UnsupportedOperationException("A project is changed with its tags");
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("A project is changed with its tags");
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        throw new UnsupportedOperationException("A project is changed with its tags");
    }

    /**
     * Gives the project the visibility and the role for its viewers that the template changes. The request for either
     * has to name a visibility: for a change of the role alone the one the project has, as {@code response} says it.
     */
    private void applyVisibility(StackResource r, JsonNode props, JsonNode properties, JsonNode response,
                                 ProvisionContext ctx) {
        String arn = r.getAttributes().get("Arn");
        boolean changesVisibility = !ctx.leaves(PROJECT, props, "Visibility")
                && (properties.hasNonNull("visibility") || ctx.previouslyDeclared("Visibility"));
        boolean changesRole = !ctx.leaves(PROJECT, props, "ResourceAccessRole");
        boolean givesRole = changesRole && properties.hasNonNull("resourceAccessRole");
        if (changesRole && !givesRole && ctx.previouslyDeclared("ResourceAccessRole")) {
            codeBuild.removeResourceAccessRole(ctx.region(), arn);
        }
        if (!changesVisibility && !givesRole) {
            return;
        }
        JsonNode visibility = changesVisibility ? properties.path("visibility")
                : response.path("project").path("projectVisibility");
        ObjectNode request = mapper.createObjectNode().put("projectArn", arn)
                .put("projectVisibility", JsonNodes.asText(visibility, "PRIVATE"));
        if (givesRole) {
            request.set("resourceAccessRole", properties.get("resourceAccessRole"));
        }
        handle("UpdateProjectVisibility", request, ctx.region(), ctx.accountId());
    }

    private record WebhookCall(String operation, ObjectNode body) {
    }

    /** Gives the project the webhook its triggers ask for, and removes the one a template before this asked for. */
    private void applyWebhook(StackResource r, JsonNode properties, JsonNode response, ProvisionContext ctx) {
        webhookCall(r.getPhysicalId(), properties, response.path("project").path("webhook"), ctx)
                .ifPresent(call -> handle(call.operation(), call.body(), ctx.region(), ctx.accountId()));
    }

    /**
     * Requires the request that {@link #applyWebhook} is about to make, and has the rollback ask for the one that
     * gives the project its webhook of before back. The templates do not tell whether the project still has it, and
     * with that whether one is made, changed or deleted.
     */
    private void requireWebhookCall(StackResource r, String name, JsonNode properties, ProvisionContext ctx) {
        JsonNode existing = project(name, ctx.region()).map(Project::getWebhook)
                .<JsonNode>map(mapper::valueToTree).orElseGet(MissingNode::getInstance);
        webhookCall(name, properties, existing, ctx).ifPresent(call -> {
            ctx.requireUpdateCall(r, "codebuild:" + call.operation(), call.body());
            switch (call.operation()) {
                case "CreateWebhook" -> ctx.undoneBy(r, "codebuild:DeleteWebhook", named(name));
                case "UpdateWebhook" -> {
                    ObjectNode former = named(name);
                    WEBHOOK_DEFAULTS.forEach((setting, byDefault) -> {
                        if (call.body().has(setting)) {
                            former.set(setting, existing.hasNonNull(setting) ? existing.get(setting) : byDefault);
                        }
                    });
                    ctx.undoneBy(r, "codebuild:UpdateWebhook", former);
                }
                default -> {
                    ObjectNode former = named(name);
                    WEBHOOK_SETTINGS.stream().filter(existing::hasNonNull)
                            .forEach(setting -> former.set(setting, existing.get(setting)));
                    ctx.undoneBy(r, "codebuild:CreateWebhook", former);
                }
            }
        });
    }

    private ObjectNode named(String project) {
        return mapper.createObjectNode().put("projectName", project);
    }

    /** The request that brings the webhook a project has to what its triggers ask for; empty where none is needed. */
    private Optional<WebhookCall> webhookCall(String name, JsonNode properties, JsonNode existing,
                                              ProvisionContext ctx) {
        JsonNode triggers = properties.path("triggers");
        boolean exists = existing.isObject();
        if (!wantsWebhook(triggers.path("webhook"))) {
            boolean ofTheStack = exists && ctx.previouslyDeclared("Triggers") && (ctx.writesAll() || wantsWebhook(
                    ctx.priorEngine().resolveNode(ctx.priorProperties().get("Triggers")).path("Webhook")));
            return ofTheStack ? Optional.of(new WebhookCall("DeleteWebhook", named(name))) : Optional.empty();
        }
        ObjectNode request = exists ? webhookChanges(triggers, existing) : ((ObjectNode) triggers).deepCopy();
        request.remove("webhook");
        if (exists && request.isEmpty()) {
            return Optional.empty();
        }
        request.put("projectName", name);
        return Optional.of(new WebhookCall(exists ? "UpdateWebhook" : "CreateWebhook", request));
    }

    private static boolean wantsWebhook(JsonNode webhook) {
        return Boolean.parseBoolean(JsonNodes.asText(webhook, "false"));
    }

    /** The settings in which the webhook is not yet what the triggers ask for. */
    private ObjectNode webhookChanges(JsonNode triggers, JsonNode existing) {
        ObjectNode changes = mapper.createObjectNode();
        WEBHOOK_DEFAULTS.forEach((setting, byDefault) -> {
            JsonNode wanted = triggers.hasNonNull(setting) ? triggers.get(setting) : byDefault;
            if (!wanted.equals(existing.hasNonNull(setting) ? existing.get(setting) : byDefault)) {
                changes.set(setting, wanted);
            }
        });
        return changes;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        try {
            handle("DeleteProject", mapper.createObjectNode().put("name", physicalId),
                    region, regionResolver.getAccountId());
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("CodeBuild project {0} is gone already: {1}", physicalId, e.getMessage());
        }
    }

    private JsonNode handle(String action, ObjectNode request, String region, String account) {
        try {
            Response response =
                    codeBuildJsonHandler.handle(action, request, region, account);
            try {
                // The handler returns Response.ok(Map.of(...)) for every JSON action, never a
                // JsonNode directly, so the entity must be converted rather than downcast.
                Object entity = response.getEntity();
                return entity instanceof JsonNode node ? node : mapper.valueToTree(entity);
            } finally {
                response.close();
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InternalFailure",
                    "CodeBuild " + action + " failed: " + e.getMessage(), 500);
        }
    }
}
