package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.route53resolver.ResolverConfigService;
import io.floci.aws.services.route53resolver.ResolverQueryLogService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.floci.aws.services.cloudformation.provisioners.InPlaceCfnLifecycle.MAPPER;
import static io.floci.aws.services.cloudformation.provisioners.InPlaceCfnLifecycle.take;
import static io.floci.aws.services.cloudformation.provisioners.InPlaceCfnLifecycle.text;
import static io.floci.aws.services.cloudformation.provisioners.InPlaceCfnLifecycle.values;

/**
 * Provisions Resolver's query logging configurations, their VPCs, and a VPC without the autodefined reverse DNS rules.
 * Every property of the three is create-only, so an update replaces the resource or has nothing to change.
 */
@ApplicationScoped
public class ResolverQueryLogCfnProvisioner implements CfnResourceProvisioner {

    private static final String LOGGING = "AWS::Route53Resolver::ResolverQueryLoggingConfig";
    private static final String ASSOCIATION = "AWS::Route53Resolver::ResolverQueryLoggingConfigAssociation";
    private static final String CONFIG = "AWS::Route53Resolver::ResolverConfig";

    private final ResolverQueryLogService queryLogs;
    private final ResolverConfigService configs;
    private final CfnResourceAccess access;
    private final RegionResolver regionResolver;

    @Inject
    public ResolverQueryLogCfnProvisioner(ResolverQueryLogService queryLogs, ResolverConfigService configs,
                                          CfnResourceAccess access, RegionResolver regionResolver) {
        this.queryLogs = queryLogs;
        this.configs = configs;
        this.access = access;
        this.regionResolver = regionResolver;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(LOGGING, ASSOCIATION, CONFIG);
    }

    /** The type's table row doesn't tell which configuration a delete is of. */
    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public Map<String, Set<String>> integerAttributes() {
        return Map.of(LOGGING, Set.of("AssociationCount"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(r.getResourceType(), props).requiresReplacement()) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        switch (r.getResourceType()) {
            case LOGGING -> logging(r, values, ctx.resolveTags(props, "Tags"), ctx);
            case ASSOCIATION -> association(r, values, ctx);
            case CONFIG -> config(r, values, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
    }

    private void logging(StackResource r, JsonNode values, Map<String, String> tags, ProvisionContext ctx) {
        ObjectNode request = take(values, "Name", "DestinationArn");
        if (!request.has("Name")) {
            request.put("Name", ctx.generatePhysicalName(r.getLogicalId(), 64, false));
        }
        request.put("CreatorRequestId", UUID.randomUUID().toString());
        if (!tags.isEmpty()) {
            ArrayNode list = request.putArray("Tags");
            tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        }
        access.require("route53resolver:CreateResolverQueryLogConfig", request, ctx.region());
        ObjectNode config = queryLogs.createConfig(request, ctx.region(), ctx.accountId());
        r.setPhysicalId(text(config, "Id"));
        r.getAttributes().put("Id", r.getPhysicalId());
        r.getAttributes().put("Arn", text(config, "Arn"));
        r.getAttributes().put("OwnerId", text(config, "OwnerId"));
        r.getAttributes().put("Status", text(config, "Status"));
        r.getAttributes().put("ShareStatus", text(config, "ShareStatus"));
        r.getAttributes().put("AssociationCount", text(config, "AssociationCount"));
        r.getAttributes().put("CreatorRequestId", text(config, "CreatorRequestId"));
        r.getAttributes().put("CreationTime", text(config, "CreationTime"));
    }

    private void association(StackResource r, JsonNode values, ProvisionContext ctx) {
        ObjectNode request = take(values, "ResolverQueryLogConfigId", "ResourceId");
        access.require("route53resolver:AssociateResolverQueryLogConfig", request, ctx.region());
        ObjectNode association = queryLogs.associate(request, ctx.region());
        r.setPhysicalId(text(association, "Id"));
        r.getAttributes().put("Id", r.getPhysicalId());
        r.getAttributes().put("Status", text(association, "Status"));
        r.getAttributes().put("Error", text(association, "Error"));
        r.getAttributes().put("ErrorMessage", text(association, "ErrorMessage"));
        r.getAttributes().put("CreationTime", text(association, "CreationTime"));
    }

    /** The resource turns the rules off; a VPC that has them off already belongs to someone else. */
    private void config(StackResource r, JsonNode values, ProvisionContext ctx) {
        String vpc = text(values, "ResourceId");
        if ("DISABLED".equals(text(configs.get(vpc, ctx.region(), ctx.accountId()),
                "AutodefinedReverse"))) {
            throw CfnExceptions.alreadyExists(CONFIG, vpc);
        }
        ObjectNode config = reverse(vpc, text(values, "AutodefinedReverseFlag"), ctx.region());
        r.setPhysicalId(text(config, "Id"));
        r.getAttributes().put("Id", r.getPhysicalId());
        r.getAttributes().put("OwnerId", text(config, "OwnerId"));
        r.getAttributes().put("AutodefinedReverse", text(config, "AutodefinedReverse"));
    }

    private ObjectNode reverse(String vpc, String flag, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceId", vpc).put("AutodefinedReverseFlag", flag);
        access.require("route53resolver:UpdateResolverConfig", request, region);
        return configs.update(request, region, regionResolver.getAccountId());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case LOGGING -> {
                    queryLogs.getConfig(physicalId, region);
                    access.require("route53resolver:DeleteResolverQueryLogConfig",
                            MAPPER.createObjectNode().put("ResolverQueryLogConfigId", physicalId), region);
                    queryLogs.deleteConfig(physicalId, region);
                }
                case ASSOCIATION -> {
                    ObjectNode request = take(queryLogs.getAssociation(physicalId, region),
                            "ResolverQueryLogConfigId", "ResourceId");
                    access.require("route53resolver:DisassociateResolverQueryLogConfig", request, region);
                    queryLogs.disassociate(request, region);
                }
                default -> configs.configuredVpc(physicalId, region)
                        .ifPresent(vpc -> reverse(vpc, "ENABLE", region));
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        ReplacementCleanup.rollback(resource, this::delete);
        return true;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }
}
