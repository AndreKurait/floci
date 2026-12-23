package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbSubnetGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions the subnet groups and parameter groups of DocumentDB and Neptune, which RDS holds. */
@ApplicationScoped
public class RdsFamilyGroupCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String DOCDB_CLUSTER_PARAMETERS = "AWS::DocDB::DBClusterParameterGroup";
    private static final String DOCDB_SUBNETS = "AWS::DocDB::DBSubnetGroup";
    private static final String NEPTUNE_CLUSTER_PARAMETERS = "AWS::Neptune::DBClusterParameterGroup";
    private static final String NEPTUNE_PARAMETERS = "AWS::Neptune::DBParameterGroup";
    private static final String NEPTUNE_SUBNETS = "AWS::Neptune::DBSubnetGroup";
    private static final int NAME_MAX = 60;

    private final RdsService rds;

    @Inject
    public RdsFamilyGroupCfnProvisioner(RdsService rds) {
        this.rds = rds;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(DOCDB_CLUSTER_PARAMETERS, DOCDB_SUBNETS, NEPTUNE_CLUSTER_PARAMETERS, NEPTUNE_PARAMETERS,
                NEPTUNE_SUBNETS);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case DOCDB_SUBNETS, NEPTUNE_SUBNETS -> subnetGroup(r, values, tags, creates, ctx);
            case DOCDB_CLUSTER_PARAMETERS, NEPTUNE_CLUSTER_PARAMETERS, NEPTUNE_PARAMETERS ->
                    parameterGroup(r, props, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void subnetGroup(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                             ProvisionContext ctx) {
        String description = text(values, "DBSubnetGroupDescription");
        List<String> subnets = texts(values, "SubnetIds");
        if (creates) {
            String declared = text(values, "DBSubnetGroupName");
            String name = RdsService.subnetGroupName(declared != null ? declared
                    : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, true));
            create(r.getResourceType(), name, "DBSubnetGroupAlreadyExists",
                    () -> rds.createDbSubnetGroup(name, description, subnets, ctx.region(), tags));
            r.setPhysicalId(name);
        } else {
            String name = r.getPhysicalId();
            change(r, rds.getDbSubnetGroup(name, ctx.region()).getDbSubnetGroupArn(), tags, ctx,
                    () -> rds.modifyDbSubnetGroup(name, description, subnets, ctx.region()));
        }
    }

    private void parameterGroup(StackResource r, JsonNode props, JsonNode values, Map<String, String> tags,
                                boolean creates, ProvisionContext ctx) {
        String type = r.getResourceType();
        String region = ctx.region();
        Map<String, String> parameters = RdsCfnParameters.declared(props.get("Parameters"), ctx.engine());
        if (creates) {
            String declared = text(values, "Name");
            String name = declared != null ? declared : ctx.generatePhysicalName(r.getLogicalId(), NAME_MAX, true);
            create(type, name, "DBParameterGroupAlreadyExists",
                    () -> createGroup(type, name, text(values, "Family"), text(values, "Description"), tags, region));
            r.setPhysicalId(name);
            if (!parameters.isEmpty()) {
                CfnRollback.guarded(r, ctx, true, () -> delete(type, name, region), () -> { },
                        () -> RdsCfnParameters.group(rds, type, name, region).modify(parameters, null));
            }
            return;
        }
        RdsCfnParameters.Group group = RdsCfnParameters.group(rds, type, r.getPhysicalId(), region);
        Map<String, String> changed = new LinkedHashMap<>(parameters);
        changed.entrySet().removeAll(group.parameters().entrySet());
        List<String> dropped = ctx.priorProperties() == null ? List.of()
                : RdsCfnParameters.declared(ctx.priorProperties().get("Parameters"), ctx.priorEngine()).keySet()
                        .stream().filter(parameter -> !parameters.containsKey(parameter)).toList();
        change(r, arn(type, r.getPhysicalId(), region), tags, ctx, () -> set(group, changed, null, dropped));
    }

    private void createGroup(String type, String name, String family, String description, Map<String, String> tags,
                             String region) {
        if (NEPTUNE_PARAMETERS.equals(type)) {
            rds.createDbParameterGroup(name, family, description, tags, region);
        } else {
            rds.createDbClusterParameterGroup(name, family, description, tags, region);
        }
    }

    private static void set(RdsCfnParameters.Group group, Map<String, String> parameters,
                            Map<String, String> applyMethods, List<String> dropped) {
        if (!parameters.isEmpty()) {
            group.modify(parameters, applyMethods);
        }
        if (!dropped.isEmpty()) {
            // A reset without names would reset every parameter.
            group.reset(dropped);
        }
    }

    private String arn(String type, String name, String region) {
        return NEPTUNE_PARAMETERS.equals(type) ? rds.getDbParameterGroup(name, region).getDbParameterGroupArn()
                : rds.getDbClusterParameterGroup(name, region).getDbClusterParameterGroupArn();
    }

    private static boolean isSubnetGroup(String resourceType) {
        return DOCDB_SUBNETS.equals(resourceType) || NEPTUNE_SUBNETS.equals(resourceType);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode held = MAPPER.createObjectNode();
        if (isSubnetGroup(resourceType)) {
            DbSubnetGroup group = rds.getDbSubnetGroup(physicalId, region);
            group.getSubnetIds().forEach(held.putArray("subnets")::add);
            return held.put("description", group.getDescription());
        }
        RdsCfnParameters.Group group = RdsCfnParameters.group(rds, resourceType, physicalId, region);
        held.set("parameters", MAPPER.valueToTree(group.parameters()));
        held.set("applyMethods", MAPPER.valueToTree(group.applyMethods()));
        return held;
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (isSubnetGroup(resourceType)) {
            rds.modifyDbSubnetGroup(physicalId, text(held, "description"), texts(held, "subnets"), region);
            return;
        }
        RdsCfnParameters.Group group = RdsCfnParameters.group(rds, resourceType, physicalId, region);
        Map<String, String> parameters = RdsCfnParameters.texts(held.path("parameters"));
        set(group, parameters, RdsCfnParameters.texts(held.path("applyMethods")), group.parameters().keySet().stream()
                .filter(parameter -> !parameters.containsKey(parameter)).toList());
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return rds.listTagsForResource(arn, region);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        rds.addTagsToResource(arn, tags, region);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        rds.removeTagsFromResource(arn, keys, region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (isSubnetGroup(resourceType)) {
            CfnDeletes.safeDelete("DB subnet group", physicalId, () -> rds.deleteDbSubnetGroup(physicalId, region),
                    "DBSubnetGroupNotFoundFault");
        } else if (NEPTUNE_PARAMETERS.equals(resourceType)) {
            CfnDeletes.safeDelete("DB parameter group", physicalId,
                    () -> rds.deleteDbParameterGroup(physicalId, region), "DBParameterGroupNotFound");
        } else {
            CfnDeletes.safeDelete("DB cluster parameter group", physicalId,
                    () -> rds.deleteDbClusterParameterGroup(physicalId, region), "DBClusterParameterGroupNotFound");
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
