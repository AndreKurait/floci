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
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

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
            if (ctx.leaves(PROJECT, props, "Tags")) {
                request.remove("tags");
            } else if (!request.has("tags") && ctx.previouslyDeclared("Tags")) {
                // UpdateProject leaves the tags of a project that the request says nothing of.
                request.putArray("tags");
            }
            change(r, null, Map.of(), ctx, () -> identify(r, name, handle("UpdateProject", request, ctx.region(),
                    ctx.accountId()), ctx));
        } else {
            identify(r, name, handle("CreateProject", request, ctx.region(), ctx.accountId()), ctx);
            project(name, ctx.region()).ifPresent(project -> r.getAttributes().put(MADE_ATTR, identity(project)));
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
