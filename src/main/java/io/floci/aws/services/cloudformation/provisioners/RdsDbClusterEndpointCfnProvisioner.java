package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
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
        begin(r, ctx);
        String region = ctx.region();
        String cluster = StoredNames.rds(rds, "DBClusterIdentifier", required(ctx, props, "DBClusterIdentifier"),
                ctx.engine());
        String identifier = required(ctx, props, "DBClusterEndpointIdentifier");
        String customType = required(ctx, props, "CustomEndpointType");
        List<String> statics = members(props, ctx, "StaticMembers");
        List<String> excluded = members(props, ctx, "ExcludedMembers");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        boolean stub = isStub(r, ctx);
        if (ctx.isUpdate() && !stub && !ctx.changes(TYPE, props).requiresReplacement()) {
            String name = name(ctx.priorPhysicalId());
            DbClusterEndpoint before = rds.requireClusterEndpoint(region, name);
            updateInPlace(r, ctx, name, before.getDbClusterEndpointArn(), new HashMap<>(before.getTags()), tags,
                    // ModifyDBClusterEndpoint keeps both lists when the template has neither.
                    () -> record(r, rds.modifyDbClusterEndpoint(region, name, customType, statics, excluded)));
        } else {
            create(r, ctx, stub, () -> {
                try {
                    record(r, rds.createDbClusterEndpoint(region, cluster, identifier, customType, statics, excluded,
                            tags));
                } catch (AwsException taken) {
                    if ("DBClusterEndpointAlreadyExistsFault".equals(taken.getErrorCode())) {
                        throw CfnExceptions.alreadyExists(TYPE, identifier);
                    }
                    throw taken;
                }
            });
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    private List<String> members(JsonNode props, ProvisionContext ctx, String name) {
        List<String> members = ctx.resolveStringList(props, name).stream()
                .map(instance -> StoredNames.rds(rds, "DBInstanceIdentifier", instance, ctx.engine())).toList();
        return members.isEmpty() ? null : members;
    }

    private static void record(StackResource r, DbClusterEndpoint endpoint) {
        r.setPhysicalId(endpoint.getDbClusterEndpointArn());
        r.getAttributes().put("DBClusterEndpointArn", endpoint.getDbClusterEndpointArn());
        r.getAttributes().put("DBClusterEndpointResourceIdentifier", endpoint.getDbClusterEndpointResourceIdentifier());
        r.getAttributes().put("Endpoint", endpoint.getEndpoint());
        r.getAttributes().put("EndpointType", endpoint.getEndpointType());
        r.getAttributes().put("Status", endpoint.getStatus());
    }

    /** The endpoint's name in its ARN, which RDS looks up in the caller's account. */
    private static String name(String arn) {
        return AwsArnUtils.isArn(arn) ? AwsArnUtils.parse(arn).resourceId() : arn;
    }

    @Override
    void recordSettings(String name, String region, ObjectNode snapshot) {
        DbClusterEndpoint held = rds.requireClusterEndpoint(region, name);
        snapshot.put("customType", held.getCustomEndpointType()).put("exclusionList", held.isExclusionList());
        snapshot.set("members", MAPPER.valueToTree(
                held.isExclusionList() ? held.getExcludedMembers() : held.getStaticMembers()));
    }

    @Override
    String restoreSettings(String name, String region, JsonNode snapshot) {
        List<String> members = texts(snapshot.path("members"));
        boolean exclusionList = JsonNodes.asBoolean(snapshot.path("exclusionList"), false);
        return rds.modifyDbClusterEndpoint(region, name, CfnRollback.snapshotText(snapshot, "customType"),
                exclusionList ? null : members, exclusionList ? members : null).getDbClusterEndpointArn();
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
