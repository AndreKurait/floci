package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbProxyEndpoint;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Provisions {@code AWS::RDS::DBProxyEndpoint} through the RDS service. {@code Ref} is the endpoint's name. Only its
 * security groups and tags update in place. Another proxy, subnet list or network type makes a new endpoint, and since
 * the template always names the endpoint, that needs another name too. ModifyDBProxyEndpoint takes no target role, so
 * AWS refuses an update that changes it.
 */
@ApplicationScoped
public class RdsDbProxyEndpointCfnProvisioner extends RdsCfnLifecycle {

    private static final String TYPE = "AWS::RDS::DBProxyEndpoint";
    private static final int NAME_MAX_LENGTH = 64;

    private final RdsService rds;

    @Inject
    public RdsDbProxyEndpointCfnProvisioner(RdsService rds) {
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
        // Resolved before anything changes, so a template that cannot be read changes nothing.
        String region = ctx.region();
        String proxyName = required(ctx, props, "DBProxyName");
        String explicitName = required(ctx, props, "DBProxyEndpointName");
        CfnExceptions.refuseReadOnly(props, CfnUpdateRules.of(TYPE).readOnly());
        String targetRole = ctx.resolveOptional(props, "TargetRole");
        String networkType = ctx.resolveOptional(props, "EndpointNetworkType");
        List<String> subnetIds = ctx.resolveStringList(props, "VpcSubnetIds");
        List<String> securityGroupIds = ctx.resolveStringList(props, "VpcSecurityGroupIds");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        NamedChange change = ctx.changes(TYPE, props, explicitName, r.getLogicalId(), NAME_MAX_LENGTH, false,
                UnaryOperator.identity(), isStub(r, ctx));
        String name = change.name();
        if (ctx.isUpdate() && !change.replaces()) {
            DbProxyEndpoint before = endpoint(name, region);
            if (targetRole != null && !targetRole.isBlank() && !targetRole.equals(before.getTargetRole())) {
                throw new AwsException("ValidationError",
                        "TargetRole is a create-only property and cannot be updated.", 400);
            }
            updateInPlace(r, ctx, name, before.getDbProxyEndpointArn(), new HashMap<>(before.getTags()), tags,
                    // An endpoint keeps the groups it has when the template names none.
                    () -> record(r, rds.modifyDbProxyEndpoint(region, name, null,
                            securityGroupIds.isEmpty() ? null : securityGroupIds)));
        } else {
            record(r, create(name, "DBProxyEndpointAlreadyExistsFault", () -> rds.createDbProxyEndpoint(region,
                    proxyName, name, subnetIds, securityGroupIds, targetRole, networkType, tags)));
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    private DbProxyEndpoint endpoint(String name, String region) {
        return rds.describeDbProxyEndpoints(region, null, name, null, null).endpoints().getFirst();
    }

    private static void record(StackResource r, DbProxyEndpoint endpoint) {
        r.setPhysicalId(endpoint.getDbProxyEndpointName());
        r.getAttributes().put("DBProxyEndpointArn", endpoint.getDbProxyEndpointArn());
        r.getAttributes().put("Endpoint", endpoint.getEndpoint());   // the bare host
        r.getAttributes().put("IsDefault", String.valueOf(endpoint.isDefault()));
        if (endpoint.getVpcId() != null) {
            r.getAttributes().put("VpcId", endpoint.getVpcId());
        } else {
            r.getAttributes().remove("VpcId");
        }
    }

    @Override
    void recordSettings(String name, String region, ObjectNode snapshot) {
        snapshot.set("securityGroupIds", MAPPER.valueToTree(endpoint(name, region).getVpcSecurityGroupIds()));
    }

    @Override
    String restoreSettings(String name, String region, JsonNode snapshot) {
        return rds.modifyDbProxyEndpoint(region, name, null, texts(snapshot.path("securityGroupIds")))
                .getDbProxyEndpointArn();
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("DB proxy endpoint", physicalId, () -> rds.deleteDbProxyEndpoint(region, physicalId),
                "DBProxyEndpointNotFoundFault");
    }
}
