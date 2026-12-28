package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.resourceexplorer2.ResourceExplorer2Service;
import io.floci.aws.services.resourceexplorer2.model.IncludedProperty;
import io.floci.aws.services.resourceexplorer2.model.Index;
import io.floci.aws.services.resourceexplorer2.model.IndexType;
import io.floci.aws.services.resourceexplorer2.model.SearchFilter;
import io.floci.aws.services.resourceexplorer2.model.View;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::ResourceExplorer2::Index} and {@code View}, whose physical ID is the ARN, and
 * {@code DefaultViewAssociation}, the one setting of a Region, whose physical ID is the account.
 */
@ApplicationScoped
public class ResourceExplorer2CfnProvisioner extends InPlaceCfnLifecycle {

    private static final String INDEX = "AWS::ResourceExplorer2::Index";
    private static final String VIEW = "AWS::ResourceExplorer2::View";
    private static final String DEFAULT_VIEW = "AWS::ResourceExplorer2::DefaultViewAssociation";

    private final ResourceExplorer2Service explorer;

    @Inject
    public ResourceExplorer2CfnProvisioner(ResourceExplorer2Service explorer) {
        this.explorer = explorer;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(INDEX, VIEW, DEFAULT_VIEW);
    }

    @Override
    public boolean writesOverExisting(String resourceType) {
        return DEFAULT_VIEW.equals(resourceType);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub
                || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = Map.of();
        switch (r.getResourceType()) {
            case INDEX -> {
                tags = ctx.resolveTags(props, "Tags");
                index(r, values, tags, creates, ctx);
            }
            case VIEW -> {
                tags = ctx.resolveTags(props, "Tags");
                view(r, values, tags, creates, ctx);
            }
            case DEFAULT_VIEW -> defaultView(r, text(values, "ViewArn"), creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void index(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                       ProvisionContext ctx) {
        IndexType type = IndexType.valueOf(text(values, "Type"));
        if (creates) {
            create(INDEX, ctx.region(), "ConflictException", () -> r.setPhysicalId(
                    explorer.createIndexOfStack(ctx.region(), type, tags).arn()));
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> explorer.updateIndexType(r.getPhysicalId(), type));
        }
        Index index = explorer.getIndex(ctx.region());
        r.getAttributes().put("Arn", index.arn());
        r.getAttributes().put("IndexState", index.state().name());
    }

    private void view(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                      ProvisionContext ctx) {
        String name = text(values, "ViewName");
        String filter = text(values.path("Filters"), "FilterString");
        SearchFilter filters = filter == null ? null : new SearchFilter(filter);
        List<IncludedProperty> included = !values.hasNonNull("IncludedProperties") ? null
                : values.get("IncludedProperties").valueStream()
                        .map(property -> new IncludedProperty(text(property, "Name"))).toList();
        if (creates) {
            create(VIEW, name, "ConflictException", () -> r.setPhysicalId(explorer.createView(ctx.region(), name,
                    text(values, "Scope"), filters, included, tags).viewArn()));
        } else {
            change(r, r.getPhysicalId(), tags, ctx,
                    () -> explorer.updateView(r.getPhysicalId(), filters, included));
        }
        r.getAttributes().put("ViewArn", r.getPhysicalId());
    }

    private void defaultView(StackResource r, String viewArn, boolean creates, ProvisionContext ctx) {
        Runnable associate = () -> explorer.associateDefaultView(ctx.region(), viewArn);
        if (creates) {
            r.setPhysicalId(ctx.accountId());
            takeOver(r, null, Map.of(), ctx, associate);
        } else {
            change(r, null, Map.of(), ctx, associate);
        }
        r.getAttributes().put("AssociatedAwsPrincipal", ctx.accountId());
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case INDEX -> MAPPER.createObjectNode().put("type", explorer.getIndex(region).type().name());
            case VIEW -> explorer.getView(physicalId);
            default -> MAPPER.createObjectNode().put("view", explorer.getDefaultView(region));
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case INDEX -> explorer.updateIndexType(physicalId, IndexType.valueOf(text(held, "type")));
            case VIEW -> {
                View before = MAPPER.convertValue(held, View.class);
                explorer.updateView(physicalId, before.filters(), before.includedProperties());
            }
            default -> {
                String view = text(held, "view");
                if (view == null) {
                    explorer.disassociateDefaultView(region);
                } else {
                    explorer.associateDefaultView(region, view);
                }
            }
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return explorer.listTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        explorer.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        explorer.untagResource(arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            // An index that is already in the DELETED state is refused with ValidationException.
            case INDEX -> CfnDeletes.safeDelete(resourceType, physicalId, () -> explorer.deleteIndex(physicalId),
                    "ResourceNotFoundException", "ValidationException");
            case VIEW -> CfnDeletes.safeDelete(resourceType, physicalId, () -> explorer.deleteView(physicalId),
                    "ResourceNotFoundException");
            default -> explorer.disassociateDefaultView(region);
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
