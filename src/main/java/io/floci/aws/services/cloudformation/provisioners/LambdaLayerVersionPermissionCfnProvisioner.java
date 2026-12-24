package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaLayerPolicyService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Provisions {@code AWS::Lambda::LayerVersionPermission}, one statement of the resource policy of a layer version.
 * {@code Ref} and {@code Id} are {@code <layer version ARN>#<statement id>} with a generated statement id. Every
 * property is create-only: a change adds a new statement and removes the old one once the update commits.
 *
 * <p>The statement says who may use the layer, so it is added and removed only where the stack's service role, or the
 * caller of the operation, may do so through Lambda ({@link CfnResourceAccess}).
 */
@ApplicationScoped
public class LambdaLayerVersionPermissionCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Lambda::LayerVersionPermission";
    /** The layer's ARN and its version, and in a physical id the statement id. */
    private static final Pattern LAYER_VERSION = Pattern.compile("(.+:layer:[^:#]+):(\\d{1,18})(?:#(.+))?");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final LambdaLayerPolicyService policies;
    private final CfnResourceAccess access;

    @Inject
    public LambdaLayerVersionPermissionCfnProvisioner(LambdaLayerPolicyService policies, CfnResourceAccess access) {
        this.policies = policies;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        if (ctx.isUpdate() && !stub && !ctx.changes(TYPE, props).requiresReplacement()) {
            return;
        }
        String layerVersionArn = ctx.resolveOptional(props, "LayerVersionArn");
        Matcher layer = LAYER_VERSION.matcher(layerVersionArn == null ? "" : layerVersionArn);
        if (!layer.matches() || layer.group(3) != null) {
            throw new AwsException("ValidationError", TYPE + " requires the ARN of a layer version as LayerVersionArn.",
                    400);
        }
        String statementId = UUID.randomUUID().toString();
        Map<String, Object> request = new HashMap<>();
        request.put("StatementId", statementId);
        request.put("Action", ctx.resolveOptional(props, "Action"));
        request.put("Principal", ctx.resolveOptional(props, "Principal"));
        String organization = ctx.resolveOptionalLimit(props, "OrganizationId", TYPE);
        if (organization != null) {
            request.put("OrganizationId", organization);
        }
        long version = Long.parseLong(layer.group(2));
        ObjectNode body = MAPPER.valueToTree(request);
        access.require("lambda:AddLayerVersionPermission", body.put("LayerName", layer.group(1))
                .put("VersionNumber", version), ctx.region());
        policies.addLayerVersionPermission(ctx.region(), layer.group(1), version, request, null);

        String id = layerVersionArn + "#" + statementId;
        r.setPhysicalId(id);
        r.getAttributes().put("Id", id);
    }

    /** A statement, or a layer version, that is gone has nothing left to delete; a refusal keeps the resource. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        Matcher id = LAYER_VERSION.matcher(physicalId == null ? "" : physicalId);
        if (!id.matches() || id.group(3) == null) {
            return;
        }
        long version = Long.parseLong(id.group(2));
        CfnDeletes.safeDelete("Lambda layer version permission", physicalId, () -> {
            access.require("lambda:RemoveLayerVersionPermission", MAPPER.createObjectNode()
                    .put("LayerName", id.group(1)).put("VersionNumber", version).put("StatementId", id.group(3)),
                    region);
            policies.removeLayerVersionPermission(region, id.group(1), version, id.group(3), null);
        }, "ResourceNotFoundException");
    }
}
