package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.SecretsManagerService.RotationSettings;
import io.floci.aws.services.secretsmanager.model.Secret;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Set;

/**
 * Provisions {@code AWS::SecretsManager::RotationSchedule}, the rotation of one secret, whose ARN is {@code Ref}. A
 * create and an update that changes a property are a {@code RotateSecret} request, a delete is
 * {@code CancelRotateSecret}: each needs what the direct request needs, {@code lambda:InvokeFunction} on the rotation
 * function among it.
 */
@ApplicationScoped
public class SecretRotationScheduleCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(SecretRotationScheduleCfnProvisioner.class);
    private static final String TYPE = "AWS::SecretsManager::RotationSchedule";
    private static final String SNAPSHOT_ATTR = "__FlociRotationScheduleUpdateSnapshot";
    private static final String EXTERNAL_ROLE = "ExternalSecretRotationRoleArn";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final SecretsManagerService secrets;
    private final CfnResourceAccess access;

    @Inject
    public SecretRotationScheduleCfnProvisioner(SecretsManagerService secrets, CfnResourceAccess access) {
        this.secrets = secrets;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        String secretId = ctx.resolveOptional(props, "SecretId");
        if (secretId == null || secretId.isBlank()) {
            throw invalid("SecretId is required.");
        }
        Secret secret = secrets.describeSecret(secretId, ctx.region());
        String arn = secret.getArn();
        boolean update = ctx.isUpdate() && arn.equals(ctx.priorPhysicalId());
        if (update && ctx.changes(TYPE, props).byName().values().stream()
                .allMatch(change -> change.kind() == PropertyChanges.Kind.UNCHANGED)) {
            return;
        }
        String function = ctx.resolveOptional(props, "RotationLambdaARN");
        if (function == null && props.has("HostedRotationLambda")) {
            LOG.warnv("{0} {1}: Floci creates no hosted rotation function, so {2} is not rotated", TYPE,
                    r.getLogicalId(), secret.getName());
        } else {
            // A service-managed secret rotates from its creation on; its schedule only takes new rules.
            if (!update && secret.isRotationEnabled() && secret.getOwningService() == null) {
                throw CfnExceptions.alreadyExists(TYPE, arn);
            }
            RotationSettings earlier = RotationSettings.of(secret);
            rotate(arn, function, props, ctx);
            if (update) {
                ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region());
                if (ctx.priorProperties() != null) {
                    snapshot.set("immediately", ctx.deployedEngine().resolveNodeOmittingNoValue(
                            ctx.priorProperties().get("RotateImmediatelyOnUpdate")));
                    snapshot.set("role", ctx.deployedEngine().resolveNodeOmittingNoValue(
                            ctx.priorProperties().get(EXTERNAL_ROLE)));
                }
                snapshot.set("settings", MAPPER.valueToTree(earlier));
                r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
            }
        }
        r.setPhysicalId(arn);
        r.getAttributes().put("Id", arn);
    }

    private void rotate(String arn, String function, JsonNode props, ProvisionContext ctx) {
        Secret.RotationRules rules = null;
        if (props.has("RotationRules")) {
            JsonNode written = ctx.engine().resolvePropertyShape(props.get("RotationRules"));
            String days = ctx.resolveOptional(written, "AutomaticallyAfterDays");
            rules = new Secret.RotationRules(days == null ? null : days(days),
                    ctx.resolveOptional(written, "Duration"), ctx.resolveOptional(written, "ScheduleExpression"));
        }
        String immediately = ctx.resolveOptional(props, "RotateImmediatelyOnUpdate");
        requireRotate(arn, function, rules, immediately, ctx.resolveOptional(props, EXTERNAL_ROLE), ctx.region());
        secrets.rotateSecret(arn, null, function, rules, immediately == null || Boolean.parseBoolean(immediately),
                ctx.region(), functionArn -> access.require("lambda:Invoke",
                        MAPPER.createObjectNode().put("FunctionName", functionArn), ctx.region()));
    }

    private static int days(String days) {
        try {
            return Integer.parseInt(days);
        } catch (NumberFormatException e) {
            throw invalid("AutomaticallyAfterDays must be a number.");
        }
    }

    private void requireRotate(String arn, String function, Secret.RotationRules rules, String immediately,
                               String role, String region) {
        ObjectNode request = secretRequest(arn);
        if (function != null) {
            request.put("RotationLambdaARN", function);
        }
        if (rules != null) {
            request.set("RotationRules", MAPPER.valueToTree(rules));
        }
        if (immediately != null) {
            request.put("RotateImmediately", Boolean.parseBoolean(immediately));
        }
        if (role != null) {
            request.put(EXTERNAL_ROLE, role);
        }
        access.require("secretsmanager:RotateSecret", request, region);
    }

    private static ObjectNode secretRequest(String arn) {
        return MAPPER.createObjectNode().put("SecretId", arn);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    /** Turns the rotation off. That of a service-managed secret is its service's, which no request can turn off. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("rotation schedule", physicalId, () -> {
            Secret secret = secrets.describeSecret(physicalId, region);
            if (secret.isRotationEnabled() && secret.getOwningService() == null) {
                access.require("secretsmanager:CancelRotateSecret", secretRequest(secret.getArn()), region);
                secrets.cancelRotateSecret(secret.getArn(), region);
            }
        }, "ResourceNotFoundException");
    }

    /** A rotation the update started runs to its end; the schedule is as it was. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot != null) {
            String region = CfnRollback.snapshotText(snapshot, "region");
            RotationSettings earlier = MAPPER.treeToValue(snapshot.path("settings"), RotationSettings.class);
            requireRotate(resource.getPhysicalId(), earlier.functionArn(), earlier.rules(),
                    CfnRollback.snapshotText(snapshot, "immediately"), CfnRollback.snapshotText(snapshot, "role"),
                    region);
            secrets.restoreRotation(resource.getPhysicalId(), earlier, region);
            resource.getAttributes().remove(SNAPSHOT_ATTR);
        }
        return true;
    }

    @Override
    public boolean takesParentPhysicalId(String resourceType) {
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }
}
