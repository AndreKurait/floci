package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbClusterEndpoint;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Provisions {@code AWS::RDS::DBClusterEndpoint}, a custom endpoint of an Aurora cluster. Its ARN identifies it. */
@ApplicationScoped
public class RdsDbClusterEndpointCfnProvisioner extends RdsCfnLifecycle {

    private static final String TYPE = "AWS::RDS::DBClusterEndpoint";

    private final RdsService rds;

    @Inject
    public RdsDbClusterEndpointCfnProvisioner(RdsService rds) {
        this.rds = rds;
    }

    @Override
    RdsService rds() {
        return rds;
    }

    @Override
    String type() {
        return TYPE;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        begin(r);
        String region = ctx.region();
        String cluster = required(ctx, props, "DBClusterIdentifier");
        String identifier = required(ctx, props, "DBClusterEndpointIdentifier");
        String customType = required(ctx, props, "CustomEndpointType");
        CfnExceptions.refuseReadOnly(props, CfnUpdateRules.of(TYPE).readOnly());
        List<String> statics = members(props, ctx, "StaticMembers");
        List<String> excluded = members(props, ctx, "ExcludedMembers");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (ctx.isUpdate() && !isStub(r, ctx) && !ctx.changes(TYPE, props).requiresReplacement()) {
            String name = name(ctx.priorPhysicalId());
            DbClusterEndpoint before = rds.requireClusterEndpoint(region, name);
            // An unchanged list may name an instance that a failover has made the writer, which a call would refuse.
            // ModifyDBClusterEndpoint keeps both lists when the template has neither.
            boolean kept = customType.equals(before.getCustomEndpointType()) && (statics == null && excluded == null
                    || given(statics).equals(before.getStaticMembers())
                    && given(excluded).equals(before.getExcludedMembers()));
            updateInPlace(r, ctx, name, before.getDbClusterEndpointArn(), new HashMap<>(before.getTags()), tags,
                    () -> record(r, kept ? before
                            : rds.modifyDbClusterEndpoint(region, name, customType, statics, excluded)));
        } else {
            record(r, create(identifier, "DBClusterEndpointAlreadyExistsFault", () -> rds.createDbClusterEndpoint(
                    region, cluster, identifier, customType, statics, excluded, tags)));
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    private static List<String> members(JsonNode props, ProvisionContext ctx, String name) {
        List<String> members = ctx.resolveStringList(props, name);
        return members.isEmpty() ? null : members;
    }

    private static List<String> given(List<String> members) {
        return members == null ? List.of() : members;
    }

    private static void record(StackResource r, DbClusterEndpoint endpoint) {
        r.setPhysicalId(endpoint.getDbClusterEndpointArn());
        r.getAttributes().put("DBClusterEndpointArn", endpoint.getDbClusterEndpointArn());
        r.getAttributes().put("DBClusterEndpointResourceIdentifier", endpoint.getDbClusterEndpointResourceIdentifier());
        r.getAttributes().put("Endpoint", endpoint.getEndpoint());
        r.getAttributes().put("EndpointType", endpoint.getEndpointType());
        r.getAttributes().put("Status", endpoint.getStatus());
    }

    @Override
    void recordSettings(String name, String region, ObjectNode snapshot) {
        DbClusterEndpoint held = rds.requireClusterEndpoint(region, name);
        snapshot.put("customType", held.getCustomEndpointType()).put("exclusionList", held.isExclusionList());
        snapshot.set("staticMembers", MAPPER.valueToTree(held.getStaticMembers()));
        snapshot.set("excludedMembers", MAPPER.valueToTree(held.getExcludedMembers()));
    }

    @Override
    String restoreSettings(String name, String region, JsonNode snapshot) {
        return rds.replaceClusterEndpointSettings(region, name, CfnRollback.snapshotText(snapshot, "customType"),
                texts(snapshot.path("staticMembers")), texts(snapshot.path("excludedMembers")),
                JsonNodes.asBoolean(snapshot.path("exclusionList"), false)).getDbClusterEndpointArn();
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("DB cluster endpoint", physicalId,
                () -> rds.deleteDbClusterEndpoint(region, name(physicalId)), "DBClusterEndpointNotFoundFault");
    }
}
