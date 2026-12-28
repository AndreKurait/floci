package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Provisions {@code AWS::Lambda::ResourcePolicy}, attaching a complete JSON resource-based policy
 * to a Lambda function, version, or alias.
 *
 * <p>{@code ResourceArn} is both create-only and the registry primary identifier, so {@code Ref}
 * returns the target ARN, which Lambda takes in full only (measured on AWS: REP5). Replacing
 * {@code ResourceArn} writes the policy on the new target and leaves the displaced policy to
 * {@link ReplacementCleanup}, which deletes it once the stack update commits. A rollback instead
 * puts back the new target's previous policy, or deletes the policy when it had none (measured on AWS: REP1,
 * REP2, REP4).
 *
 * <p>{@code PolicyDocument} updates in place by replacing the target's full resource-based policy.
 * Creating a resource policy on a function that already carries statements (such as retained
 * {@code AWS::Lambda::Permission} statements during a migration) overwrites those statements, as
 * AWS's handler does. The validation before a stack operation refuses such a create where it knows the
 * target ({@link #existing}), so this is for {@code DisableValidation} and a target another resource gives
 * (measured on AWS: V1, V2, V4). What a write overwrote is kept so a rollback puts it back rather than deleting it:
 * an in-place update (measured on AWS: B6) or a replacement keeps it for {@link #rollbackUpdate}, and a
 * create keeps it in {@link CfnRollback#CREATE_UNDO_SNAPSHOT_ATTR} until the stack operation commits, so deleting
 * the resource as the rollback of its create restores the retained grants (measured on AWS: V8). Only that
 * rollback restores: on AWS, a create that failed with rollback disabled keeps the new policy, and a later
 * DeleteStack deletes it (measured on AWS: B13+DV). Deviation from AWS (docs/services/cloudformation.md): Floci ignores
 * rollback being disabled, so a failed create rolls back. A create that fails after its resources succeeded (an
 * export name conflict) ends {@code CREATE_FAILED} with the snapshot kept, so a later DeleteStack restores;
 * unmeasured on AWS. Deviation from AWS (docs/services/cloudformation.md): the rollback of an in-place update puts
 * back the live policy, as other provisioners put back what an update overwrote; AWS writes the previous template's
 * document, which drops a grant added outside the stack since (measured on AWS: B6O).
 *
 * <p>A statement must name exactly its target in {@code Resource}, as on AWS, which refuses
 * {@code *}, another target and {@code NotResource}. AWS also accepts {@code <function>:*} on a
 * function policy; Floci refuses it, because it tells a function's policies apart by
 * {@code Resource} (see {@code LambdaService.putResourcePolicy}).
 *
 * <p>Each write is first asked for as the stack's service role, or else the caller of the operation, would be for
 * the same direct request ({@link CfnResourceAccess}): {@code lambda:PutResourcePolicy} on the target a create or an
 * update writes, {@code lambda:DeleteResourcePolicy} on the target it displaces, which an update that moves
 * {@code ResourceArn} leaves without a policy, and the same action on the target for each delete or put-back of a
 * rollback. All of an operation's asks are made before it reads or writes any policy.
 *
 * <p>The schema declares no read-only properties, so there is nothing for {@code Fn::GetAtt}.
 */
@ApplicationScoped
public class LambdaResourcePolicyCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Lambda::ResourcePolicy";
    private static final String SNAPSHOT = CfnRollback.LAMBDA_RESOURCE_POLICY_UPDATE_SNAPSHOT_ATTR;
    private static final String CREATE_UNDO = CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final LambdaService lambdaService;
    private final CfnResourceAccess access;

    @Inject
    public LambdaResourcePolicyCfnProvisioner(LambdaService lambdaService, CfnResourceAccess access) {
        this.lambdaService = lambdaService;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return properties.identifying(id -> readCurrentPolicy(region, id.getFirst()) != null);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        resource.getAttributes().remove(SNAPSHOT);
        resource.getAttributes().remove(CREATE_UNDO);
        JsonNode resolved = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        String resourceArn = JsonNodes.asText(resolved.path("ResourceArn"));
        String policyDocument = ctx.engine().resolveJsonAttributeStrict(props.path("PolicyDocument"));
        if (policyDocument == null || policyDocument.isBlank()) {
            throw CfnPropertyTypes.modelValidation("#: required key [PolicyDocument] not found)");
        }
        LambdaService.requireResourcePolicyArn(resourceArn);
        String region = ctx.region();
        // Lambda takes only a full ARN, which is the physical id a create records, so the same target is the same
        // text (measured on AWS: REP5). A stub's id from before this type had a provisioner is a replacement.
        boolean inPlace = ctx.isUpdate() && Objects.equals(ctx.priorPhysicalId(), resourceArn);
        requirePut(resourceArn, policyDocument, region);
        if (ctx.isUpdate() && !inPlace
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), resource.getAttributes())) {
            requireDelete(ctx.priorPhysicalId(), region);
        }
        if (inPlace) {
            // The engine calls an update only for a resource that changed, and PutResourcePolicy replaces the whole
            // document, so it is written as a whole.
            String priorPolicy = readCurrentPolicy(region, resourceArn);
            lambdaService.putResourcePolicy(region, resourceArn, policyDocument);
            saveSnapshot(resource, SNAPSHOT, region, resourceArn, priorPolicy);
            resource.setPhysicalId(resourceArn);
        } else {
            String priorDestinationPolicy = readCurrentPolicy(region, resourceArn);
            String canonicalArn = lambdaService.putResourcePolicy(region, resourceArn, policyDocument);
            if (priorDestinationPolicy != null) {
                saveSnapshot(resource, ctx.isUpdate() ? SNAPSHOT : CREATE_UNDO, region, canonicalArn,
                        priorDestinationPolicy);
            }
            resource.setPhysicalId(canonicalArn);
        }
    }

    /**
     * Deleting a create the stack is rolling back puts back the policy that create overwrote. A stub from before
     * this type had a provisioner names no policy, so it touches none.
     */
    @Override
    public void delete(StackResource resource, String region) {
        if (CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            return;
        }
        restoreOrDelete(resource, CREATE_UNDO, resource.getPhysicalId(), region);
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        UpdateCleanupResult replaced = ReplacementCleanup.complete(resource, this::delete);
        if (replaced.applicable()) {
            resource.getAttributes().remove(SNAPSHOT);
            return replaced;
        }
        if (resource.getAttributes().containsKey(SNAPSHOT)) {
            return new UpdateCleanupResult(true, true, null, 0, null);
        }
        return replaced;
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
        resource.getAttributes().remove(SNAPSHOT);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        try {
            if (ReplacementCleanup.rollback(resource,
                    (type, id, reg) -> restoreOrDelete(resource, SNAPSHOT, id, reg))) {
                return true;
            }
        } catch (RuntimeException failure) {
            JsonNode kept = CfnRollback.updateSnapshot(resource, SNAPSHOT);
            if (kept != null && CfnRollback.snapshotText(kept, "policy") != null) {
                // The target's own policy, which the update wrote over, is not back.
                ReplacementCleanup.failRollback(resource);
            }
            throw failure;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot != null) {
            restoreOrDelete(resource, SNAPSHOT, JsonNodes.asText(snapshot.path("resourceArn")),
                    JsonNodes.asText(snapshot.path("region")));
        }
        return true;
    }

    /**
     * Puts back the policy {@code attribute} kept for {@code targetArn}, or deletes the target's policy when it had
     * none before the write, and spends the snapshot.
     */
    private void restoreOrDelete(StackResource resource, String attribute, String targetArn, String region) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, attribute);
        String priorPolicy = snapshot != null && Objects.equals(targetArn, JsonNodes.asText(snapshot.path("resourceArn")))
                ? CfnRollback.snapshotText(snapshot, "policy") : null;
        if (priorPolicy != null) {
            requirePut(targetArn, priorPolicy, region);
            lambdaService.putResourcePolicy(region, targetArn, priorPolicy);
        } else {
            delete(TYPE, targetArn, region);
        }
        resource.getAttributes().remove(attribute);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        requireDelete(physicalId, region);
        CfnDeletes.safeDelete("Lambda resource policy", physicalId,
                () -> lambdaService.deleteResourcePolicy(region, physicalId), "ResourceNotFoundException");
    }

    /**
     * Requires that the stack's service role, or the caller of the operation, may put {@code policy} on
     * {@code targetArn}, a function, version or alias of any account, whose own policy decides there.
     *
     * @throws AwsException {@code AccessDenied} when it may not
     */
    private void requirePut(String targetArn, String policy, String region) {
        access.require("lambda:PutResourcePolicy",
                MAPPER.createObjectNode().put("ResourceArn", targetArn).put("Policy", policy), region);
    }

    /**
     * Requires that the stack's service role, or the caller of the operation, may delete the policy of
     * {@code targetArn}.
     *
     * @throws AwsException {@code AccessDenied} when it may not
     */
    private void requireDelete(String targetArn, String region) {
        access.require("lambda:DeleteResourcePolicy", MAPPER.createObjectNode().put("ResourceArn", targetArn), region);
    }

    private String readCurrentPolicy(String region, String targetArn) {
        try {
            Map<String, Object> data = lambdaService.getPolicy(region, targetArn, null);
            Object policy = data == null ? null : data.get("policy");
            return policy == null ? null : MAPPER.writeValueAsString(policy);
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not serialize Lambda resource policy snapshot", e);
        }
    }

    private static void saveSnapshot(StackResource resource, String attribute, String region, String targetArn,
                                     String priorPolicy) {
        ObjectNode snapshot = MAPPER.createObjectNode()
                .put("region", region)
                .put("resourceArn", targetArn)
                .put("policy", priorPolicy);
        resource.getAttributes().put(attribute, snapshot.toString());
    }
}
