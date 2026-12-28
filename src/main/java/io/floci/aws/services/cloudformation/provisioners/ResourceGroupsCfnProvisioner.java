package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.resourcegroups.ResourceGroupsService;
import io.floci.aws.services.resourcegroups.model.ResourceGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Provisions {@code AWS::ResourceGroups::Group}. The physical ID is the name.
 *
 * <p>AWS's page for the type makes a stack's group one of the stack's own resources, where the template gives neither a
 * configuration nor a query of another kind or stack.
 *
 * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-resourcegroups-group.html">AWS::ResourceGroups::Group</a>
 */
@ApplicationScoped
public class ResourceGroupsCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::ResourceGroups::Group";
    private static final String STACK_QUERY = "CLOUDFORMATION_STACK_1_0";
    private static final String GROUP = "resource-groups:GroupResources";
    private static final String UNGROUP = "resource-groups:UngroupResources";
    /** How many resources GroupResources and UngroupResources take. */
    private static final int BATCH = 10;

    private final ResourceGroupsService groups;
    private final RegionResolver regions;

    @Inject
    public ResourceGroupsCfnProvisioner(ResourceGroupsService groups, RegionResolver regions) {
        this.groups = groups;
        this.regions = regions;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return properties.identifying(id -> group(id.getFirst(), region) != null);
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
        requireOneKind(values);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (creates) {
            create(r, values, tags, ctx);
        } else {
            update(r, props, values, tags, ctx);
        }
        r.getAttributes().put("Arn", group(r.getPhysicalId(), ctx.region()).arn());
        settle(r, tags, digest);
    }

    private static void requireOneKind(JsonNode values) {
        if (values.hasNonNull("ResourceQuery") && values.hasNonNull("Configuration")) {
            throw invalid("A resource group can contain either a Configuration or a ResourceQuery, but not both.");
        }
        if (values.hasNonNull("Resources") && !values.hasNonNull("Configuration")) {
            throw invalid("Resources can be specified only together with a Configuration.");
        }
    }

    private void create(StackResource r, JsonNode values, Map<String, String> tags, ProvisionContext ctx) {
        String name = text(values, "Name");
        if (groups.find(ctx.region(), ctx.accountId(), name).isPresent()) {
            if (name.equals(ctx.priorPhysicalId())) {
                throw CfnExceptions.customNamedReplacement(name);
            }
            throw CfnExceptions.alreadyExists(TYPE, name);
        }
        List<ObjectNode> members = batches(name, texts(values, "Resources"));
        members.forEach(request -> ctx.requireCall(r, GROUP, request));
        ObjectNode request = take(values, "Name", "Description", "Configuration");
        if (!values.hasNonNull("Configuration")) {
            request.set("ResourceQuery", query(values, ctx));
        }
        tags.forEach(request.putObject("Tags")::put);
        groups.create(ctx.region(), ctx.accountId(), request);
        r.setPhysicalId(name);
        members.forEach(batch -> requireAll(groups.add(ctx.region(), ctx.accountId(), batch)));
    }

    /** A setting the template no longer names is left as it is, as AWS's page says nothing of one. */
    private void update(StackResource r, JsonNode props, JsonNode values, Map<String, String> tags,
                        ProvisionContext ctx) {
        // What the update leaves is not written again: it may have been changed outside the stack since.
        JsonNode written = ctx.written(TYPE, props, values);
        String region = ctx.region();
        String name = r.getPhysicalId();
        ResourceGroup now = group(name, region);
        String description = text(written, "Description");
        ObjectNode described = description == null || description.equals(now.description()) ? null
                : named(name).put("Description", description);
        ObjectNode configured = !values.hasNonNull("Configuration") || !changed("Configuration", values, ctx) ? null
                : (ObjectNode) named(name).set("Configuration", values.get("Configuration"));
        JsonNode query = values.hasNonNull("Configuration") || ctx.leaves(TYPE, props, "ResourceQuery") ? null
                : query(values, ctx);
        ObjectNode queried = query == null || query.equals(MAPPER.valueToTree(now.resourceQuery())) ? null
                : (ObjectNode) named(name).set("ResourceQuery", query);
        List<String> wanted = texts(written, "Resources");
        List<String> added = new ArrayList<>(wanted == null ? List.of() : wanted);
        added.removeAll(now.members());
        List<String> before = wanted == null ? null : texts(previous(ctx), "Resources");
        List<String> removed = new ArrayList<>(before == null ? List.of() : before);
        removed.removeIf(member -> wanted.contains(member) || !now.members().contains(member));
        List<ObjectNode> taken = batches(name, removed);
        List<ObjectNode> given = batches(name, added);

        ask(r, "resource-groups:UpdateGroup", described, ctx);
        ask(r, "resource-groups:UpdateGroupQuery", queried, ctx);
        ask(r, "resource-groups:PutGroupConfiguration", configured, ctx);
        taken.forEach(request -> {
            ctx.requireUpdateCall(r, UNGROUP, request);
            ctx.undoneBy(r, GROUP, request);
        });
        given.forEach(request -> {
            ctx.requireUpdateCall(r, GROUP, request);
            ctx.undoneBy(r, UNGROUP, request);
        });
        String account = ctx.accountId();
        change(r, now.arn(), tags, ctx, () -> {
            if (described != null) {
                groups.update(region, account, described);
            }
            if (queried != null) {
                groups.updateQuery(region, account, queried);
            }
            if (configured != null) {
                groups.putConfiguration(region, account, configured);
            }
            taken.forEach(request -> requireAll(groups.remove(region, account, request)));
            given.forEach(request -> requireAll(groups.add(region, account, request)));
        });
    }

    /** The rollback makes the same request, with what the group had. */
    private static void ask(StackResource r, String operation, ObjectNode request, ProvisionContext ctx) {
        if (request != null) {
            ctx.requireCall(r, operation, request);
        }
    }

    private static boolean changed(String property, JsonNode values, ProvisionContext ctx) {
        return !values.path(property).equals(previous(ctx).path(property));
    }

    /** What the previous template gave the group. */
    private static JsonNode previous(ProvisionContext ctx) {
        return CfnPropertyTypes.readValidated(TYPE, ctx.priorProperties(), ctx.priorEngine());
    }

    private static ObjectNode named(String group) {
        return MAPPER.createObjectNode().put("Group", group);
    }

    /** The template's query with the defaults AWS's page gives it, in the text form the API takes it in. */
    private static ObjectNode query(JsonNode values, ProvisionContext ctx) {
        JsonNode declared = values.path("ResourceQuery");
        String type = declared.hasNonNull("Type") ? text(declared, "Type") : STACK_QUERY;
        ObjectNode query = MAPPER.createObjectNode();
        query.putArray("ResourceTypeFilters").add("AWS::AllSupported");
        if (STACK_QUERY.equals(type)) {
            query.put("StackIdentifier", ctx.engine().stackId());
        }
        query.setAll(take(declared.path("Query"), "ResourceTypeFilters", "StackIdentifier", "TagFilters"));
        return MAPPER.createObjectNode().put("Type", type).put("Query", query.toString());
    }

    private static List<ObjectNode> batches(String group, List<String> resources) {
        List<ObjectNode> requests = new ArrayList<>();
        for (int from = 0; resources != null && from < resources.size(); from += BATCH) {
            ObjectNode request = named(group);
            resources.subList(from, Math.min(from + BATCH, resources.size()))
                    .forEach(request.putArray("ResourceArns")::add);
            requests.add(request);
        }
        return requests;
    }

    /** The API answers a resource it could not take beside those it could. */
    private static void requireAll(Map<String, Object> result) {
        JsonNode failed = MAPPER.valueToTree(result.get("Failed"));
        if (!failed.isEmpty()) {
            throw invalid(text(failed.get(0), "ResourceArn") + ": " + text(failed.get(0), "ErrorMessage"));
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("BadRequestException", message, 400);
    }

    private ResourceGroup group(String name, String region) {
        return groups.get(region, regions.getAccountId(), named(name));
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return group(physicalId, region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        groups.restore(region, regions.getAccountId(), MAPPER.treeToValue(held, ResourceGroup.class));
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return groups.groupTags(region, accountOf(arn), MAPPER.createObjectNode().put("Arn", arn));
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("Arn", arn);
        tags.forEach(request.putObject("Tags")::put);
        groups.tag(region, accountOf(arn), request);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("Arn", arn);
        keys.forEach(request.putArray("Keys")::add);
        groups.untag(region, accountOf(arn), request);
    }

    private static String accountOf(String arn) {
        return AwsArnUtils.parse(arn).accountId();
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId,
                () -> groups.delete(region, regions.getAccountId(), named(physicalId)), "NotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
