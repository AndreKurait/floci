package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.servicecatalog.ServiceCatalogService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Provisions the constraints of Service Catalog, each type of which is one {@code Type} of CreateConstraint with
 * parameters of its own. The physical ID is the constraint's ID.
 */
@ApplicationScoped
public class ServiceCatalogConstraintCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String LAUNCH = "AWS::ServiceCatalog::LaunchRoleConstraint";
    private static final String NOTIFICATION = "AWS::ServiceCatalog::LaunchNotificationConstraint";
    private static final String TEMPLATE = "AWS::ServiceCatalog::LaunchTemplateConstraint";
    private static final String RESOURCE_UPDATE = "AWS::ServiceCatalog::ResourceUpdateConstraint";
    private static final String STACK_SET = "AWS::ServiceCatalog::StackSetConstraint";

    private final ServiceCatalogService catalog;

    @Inject
    public ServiceCatalogConstraintCfnProvisioner(ServiceCatalogService catalog) {
        this.catalog = catalog;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(LAUNCH, NOTIFICATION, TEMPLATE, RESOURCE_UPDATE, STACK_SET);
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
        ObjectNode request = take(values, "AcceptLanguage", "PortfolioId", "ProductId", "Description");
        switch (r.getResourceType()) {
            case LAUNCH -> request.put("Type", "LAUNCH").put("Parameters", launchRole(values).toString());
            case NOTIFICATION -> request.put("Type", "NOTIFICATION")
                    .put("Parameters", take(values, "NotificationArns").toString());
            case TEMPLATE -> request.put("Type", "TEMPLATE").put("Parameters", rules(values).toString());
            case RESOURCE_UPDATE -> request.put("Type", "RESOURCE_UPDATE")
                    .put("Parameters", versioned(take(values, "TagUpdateOnProvisionedProduct")));
            case STACK_SET -> request.put("Type", "STACKSET").put("Parameters",
                    versioned(take(values, "AccountList", "RegionList", "AdminRole", "ExecutionRole")));
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        if (creates) {
            request.put("IdempotencyToken", UUID.randomUUID().toString());
            r.setPhysicalId(text(catalog.createConstraint(request, ctx.region(), ctx.accountId()), "ConstraintId"));
        } else {
            change(r, null, Map.of(), ctx, () -> catalog.updateConstraint(r.getPhysicalId(), request));
        }
        r.getAttributes().put("Id", r.getPhysicalId());
        settle(r, Map.of(), digest);
    }

    /** "You are required to specify either the RoleArn or the LocalRoleName but can't use both", says the API. */
    private static ObjectNode launchRole(JsonNode values) {
        ObjectNode role = take(values, "RoleArn", "LocalRoleName");
        if (role.size() != 1) {
            throw new AwsException("InvalidParametersException",
                    "Specify either RoleArn or LocalRoleName.", 400);
        }
        return role;
    }

    private static ObjectNode rules(JsonNode values) {
        ObjectNode parameters = MAPPER.createObjectNode();
        try {
            parameters.set("Rules", MAPPER.readTree(text(values, "Rules")));
        } catch (JacksonException unreadable) {
            throw new AwsException("InvalidParametersException", "Rules is not valid JSON.", 400);
        }
        return parameters;
    }

    private static String versioned(ObjectNode properties) {
        ObjectNode parameters = MAPPER.createObjectNode().put("Version", "2.0");
        parameters.set("Properties", properties);
        return parameters.toString();
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return catalog.describeConstraint(physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        catalog.restoreConstraint((ObjectNode) held);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return Map.of();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        throw new IllegalStateException("A constraint has no tags");
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        throw new IllegalStateException("A constraint has no tags");
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> catalog.deleteConstraint(physicalId),
                "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
