package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.DbProxy;
import io.floci.aws.services.rds.model.DbProxyAuth;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Provisions {@code AWS::RDS::DBProxy} through the RDS service. {@code Ref} is the proxy's name. ModifyDBProxy takes
 * no name, engine family, subnets or network types, so a change to one of those makes a new proxy, and since the
 * template always names the proxy, that needs another name too.
 */
@ApplicationScoped
public class RdsDbProxyCfnProvisioner extends RdsCfnLifecycle implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::RDS::DBProxy";
    private static final int NAME_MAX_LENGTH = 64;
    private static final int DEFAULT_IDLE_CLIENT_TIMEOUT = 1800;

    private final RdsService rds;

    @Inject
    public RdsDbProxyCfnProvisioner(RdsService rds) {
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
        // Resolved before anything changes, so a template that cannot be read changes nothing.
        String region = ctx.region();
        String explicitName = required(ctx, props, "DBProxyName");
        String defaultAuthScheme = ctx.resolveOptional(props, "DefaultAuthScheme");
        if (defaultAuthScheme == null) {
            defaultAuthScheme = "NONE";
        } else if (defaultAuthScheme.isBlank()) {
            throw new AwsException("InvalidParameterValue", "DefaultAuthScheme must be NONE or IAM_AUTH.", 400);
        }
        String authScheme = defaultAuthScheme;
        String endpointNetworkType = ctx.resolveOptional(props, "EndpointNetworkType");
        String targetConnectionNetworkType = ctx.resolveOptional(props, "TargetConnectionNetworkType");
        requireNetworkType(endpointNetworkType, "EndpointNetworkType", true, "IPV4, IPV6, or DUAL");
        requireNetworkType(targetConnectionNetworkType, "TargetConnectionNetworkType", false, "IPV4 or IPV6");
        boolean requireTls = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "RequireTLS"));
        boolean debugLogging = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "DebugLogging"));
        Integer declaredTimeout = ctx.resolveOptionalInt(props, "IdleClientTimeout");
        int idleClientTimeout = declaredTimeout != null ? declaredTimeout : DEFAULT_IDLE_CLIENT_TIMEOUT;
        String roleArn = ctx.resolveOptional(props, "RoleArn");
        List<String> subnetIds = ctx.resolveStringList(props, "VpcSubnetIds");
        if (subnetIds.stream().distinct().count() < 2) {
            throw new AwsException("InvalidParameterValue",
                    "AWS::RDS::DBProxy VpcSubnetIds must contain at least two distinct subnet IDs.", 400);
        }
        List<String> securityGroupIds = ctx.resolveStringList(props, "VpcSecurityGroupIds");
        List<DbProxyAuth> auth = auth(props, ctx.engine());
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        boolean stub = isStub(r, ctx);
        NamedChange change = ctx.changes(TYPE, props, explicitName, r.getLogicalId(), NAME_MAX_LENGTH, false,
                UnaryOperator.identity(), stub);
        String name = change.name();
        if (ctx.isUpdate() && !change.replaces()) {
            DbProxy before = rds.getDbProxy(name, region);
            updateInPlace(r, ctx, name, before.getDbProxyArn(), new HashMap<>(before.getTags()), tags,
                    () -> record(r, rds.modifyDbProxy(name, authScheme, auth, requireTls, idleClientTimeout, debugLogging,
                    roleArn, securityGroupIds, null, region)));
        } else {
            boolean iamAuth = "IAM_AUTH".equalsIgnoreCase(authScheme) || auth.stream().anyMatch(entry ->
                    "REQUIRED".equalsIgnoreCase(entry.getIamAuth()) || "ENABLED".equalsIgnoreCase(entry.getIamAuth()));
            create(r, ctx, stub, () -> record(r, rds.createDbProxy(name, ctx.resolveOptional(props, "EngineFamily"),
                    requireTls, iamAuth, authScheme, roleArn, subnetIds, securityGroupIds, auth, idleClientTimeout,
                    debugLogging, tags, region, endpointNetworkType, targetConnectionNetworkType)));
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    private static void record(StackResource r, DbProxy proxy) {
        r.setPhysicalId(proxy.getDbProxyName());
        r.getAttributes().put("Endpoint", proxy.getEndpoint());   // the bare host
        r.getAttributes().put("DBProxyArn", proxy.getDbProxyArn());
        if (proxy.getVpcId() != null) {
            r.getAttributes().put("VpcId", proxy.getVpcId());
        } else {
            r.getAttributes().remove("VpcId");
        }
    }

    private static List<DbProxyAuth> auth(JsonNode props, CloudFormationTemplateEngine engine) {
        List<DbProxyAuth> auth = new ArrayList<>();
        if (props != null && props.path("Auth").isArray()) {
            for (JsonNode declared : props.get("Auth")) {
                DbProxyAuth entry = new DbProxyAuth();
                entry.setAuthScheme(text(declared, "AuthScheme", engine));
                entry.setSecretArn(text(declared, "SecretArn", engine));
                entry.setIamAuth(text(declared, "IAMAuth", engine));
                entry.setClientPasswordAuthType(text(declared, "ClientPasswordAuthType", engine));
                entry.setDescription(text(declared, "Description", engine));
                entry.setUserName(text(declared, "UserName", engine));
                auth.add(entry);
            }
        }
        return auth;
    }

    private static String text(JsonNode node, String name, CloudFormationTemplateEngine engine) {
        return node.hasNonNull(name) ? engine.resolve(node.get(name)) : null;
    }

    private static void requireNetworkType(String value, String propertyName, boolean dualAllowed,
                                           String validValues) {
        if (value == null || "IPV4".equalsIgnoreCase(value) || "IPV6".equalsIgnoreCase(value)
                || (dualAllowed && "DUAL".equalsIgnoreCase(value))) {
            return;
        }
        throw new AwsException("InvalidParameterValue", propertyName + " must be " + validValues + ".", 400);
    }

    @Override
    void recordSettings(String name, String region, ObjectNode snapshot) {
        DbProxy held = rds.getDbProxy(name, region);
        snapshot.put("defaultAuthScheme", held.getDefaultAuthScheme()).put("requireTls", held.isRequireTls())
                .put("idleClientTimeout", held.getIdleClientTimeout()).put("debugLogging", held.isDebugLogging())
                .put("roleArn", held.getRoleArn());
        snapshot.set("auth", MAPPER.valueToTree(held.getAuth()));
        snapshot.set("securityGroupIds", MAPPER.valueToTree(held.getVpcSecurityGroupIds()));
    }

    @Override
    String restoreSettings(String name, String region, JsonNode snapshot) {
        List<DbProxyAuth> auth = new ArrayList<>();
        snapshot.path("auth").forEach(entry -> auth.add(MAPPER.convertValue(entry, DbProxyAuth.class)));
        return rds.modifyDbProxy(name, CfnRollback.snapshotText(snapshot, "defaultAuthScheme"), auth,
                snapshot.path("requireTls").booleanValue(), snapshot.path("idleClientTimeout").intValue(),
                snapshot.path("debugLogging").booleanValue(), CfnRollback.snapshotText(snapshot, "roleArn"),
                texts(snapshot.path("securityGroupIds")), null, region).getDbProxyArn();
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("DB proxy", physicalId, () -> rds.deleteDbProxy(physicalId, region),
                "DBProxyNotFoundFault");
    }
}
