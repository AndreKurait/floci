package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.applicationautoscaling.ApplicationAutoScalingService;
import io.floci.aws.services.applicationautoscaling.ScalingConfigurationParser;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.ScalableTarget;
import io.floci.aws.services.applicationautoscaling.model.ScalingPolicy;
import io.floci.aws.services.applicationautoscaling.model.StepScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.SuspendedState;
import io.floci.aws.services.applicationautoscaling.model.TargetTrackingConfiguration;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::ApplicationAutoScaling::ScalableTarget} and
 * {@code AWS::ApplicationAutoScaling::ScalingPolicy}.
 *
 * <p>A target is identified by the triple (service namespace, resource id, scalable dimension)
 * rather than by a name of its own, and CloudFormation's {@code Ref} is those three joined by
 * {@code |}. That composite is this provisioner's physical id, which is also what a policy's
 * {@code ScalingTargetId} carries when a template points one at the other with {@code Ref}.
 */
@ApplicationScoped
public class ApplicationAutoScalingCfnProvisioner extends UntaggedCfnLifecycle {

    static final String SCALABLE_TARGET = "AWS::ApplicationAutoScaling::ScalableTarget";
    static final String SCALING_POLICY = "AWS::ApplicationAutoScaling::ScalingPolicy";

    private static final Logger LOG = Logger.getLogger(ApplicationAutoScalingCfnProvisioner.class);

    private final ApplicationAutoScalingService service;
    private final ObjectMapper objectMapper;

    public ApplicationAutoScalingCfnProvisioner(ApplicationAutoScalingService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SCALABLE_TARGET, SCALING_POLICY);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (SCALABLE_TARGET.equals(r.getResourceType())) {
            provisionTarget(r, props, ctx);
        } else {
            provisionPolicy(r, props, ctx);
        }
    }

    private void provisionTarget(StackResource r, JsonNode props, ProvisionContext ctx) {
        begin(r, ctx);
        Triple triple = Triple.fromProperties(props, ctx);
        // Required by the resource schema, so a template missing either is refused here rather
        // than registering a target with no bounds that silently never scales.
        Integer min = requiredInteger(props, "MinCapacity", ctx);
        Integer max = requiredInteger(props, "MaxCapacity", ctx);
        String roleArn = ctx.resolveOptional(props, "RoleARN");
        if (props.hasNonNull("ScheduledActions")) {
            // Floci's Application Auto Scaling has no scheduled actions, and silently dropping them
            // would let a template that scales on a clock look provisioned while nothing is scheduled.
            LOG.warnv("ScalableTarget {0} declares ScheduledActions, which Floci does not run; "
                    + "the target itself is registered", r.getLogicalId());
        }
        SuspendedState suspended = suspendedState(props, ctx);
        // RegisterScalableTarget merges into a target that is there and the stack would then count it as its
        // own: a target the resource does not already hold is refused while one is registered.
        boolean holdsTarget = ctx.isUpdate() && triple.composite().equals(ctx.priorPhysicalId());
        boolean registered = !service.describeScalableTargets(triple.serviceNamespace(),
                List.of(triple.resourceId()), triple.scalableDimension(), ctx.region()).isEmpty();
        if (!holdsTarget && registered) {
            throw CfnExceptions.alreadyExists(SCALABLE_TARGET, triple.composite());
        }
        Runnable register = () -> service.registerScalableTarget(triple.serviceNamespace(), triple.resourceId(),
                triple.scalableDimension(), min, max, roleArn, suspended,
                registered ? Map.of() : ctx.resolveTags(props, "Tags"), ctx.region());
        if (registered) {
            change(r, ctx, () -> {
                if (!ctx.leavesAllBut(SCALABLE_TARGET, props, "Tags", "ScheduledActions")) {
                    register.run();
                }
                // RegisterScalableTarget takes no tag away.
            }, () -> MovedTags.move(r, props, ctx, service.describeScalableTargets(triple.serviceNamespace(),
                    List.of(triple.resourceId()), triple.scalableDimension(), ctx.region()).getFirst()
                    .getScalableTargetArn(), this::tagCalls));
        } else {
            // A target that was deregistered outside the stack is registered again from the whole template.
            ctx.requireCreate(r, props);
            if (holdsTarget) {
                makeAgain(r, ctx, register);
            } else {
                register.run();
            }
        }
        r.setPhysicalId(triple.composite());
        r.getAttributes().put("Id", triple.composite());
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> service.listTagsForResource(arn, region),
                keys -> service.untagResource(arn, keys, region), tags -> service.tagResource(arn, tags, region));
    }

    private void provisionPolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        // PolicyName and PolicyType are both required by the resource schema: a generated name
        // or a defaulted type would accept a template that CloudFormation itself rejects.
        String policyName = Triple.required(ctx.resolveOptional(props, "PolicyName"), "PolicyName");
        String policyType = Triple.required(ctx.resolveOptional(props, "PolicyType"), "PolicyType");
        Triple triple = Triple.forPolicy(props, ctx);
        // Through the engine first: these blocks are nested objects, so an intrinsic inside
        // one is still a non-null node and would read as 0, "" or false rather than failing.
        TargetTrackingConfiguration targetTracking = ScalingConfigurationParser.parseTargetTracking(
                ctx.engine().resolveNode(props.path("TargetTrackingScalingPolicyConfiguration")), objectMapper);
        StepScalingConfiguration stepScaling = ScalingConfigurationParser.parseStepScaling(
                ctx.engine().resolveNode(props.path("StepScalingPolicyConfiguration")));
        PredictiveScalingConfiguration predictiveScaling = ScalingConfigurationParser.parsePredictiveScaling(
                ctx.engine().resolveNode(props.path("PredictiveScalingPolicyConfiguration")), objectMapper);
        // PutScalingPolicy rewrites a policy of that name and the stack would then count it as its own. The
        // policy's ARN is its physical id and is minted anew for every policy, so a policy the resource does
        // not hold by that ARN, one made again by somebody after this one went, is refused rather than written
        // over, on a rollback's replay as on a create or a move.
        List<ScalingPolicy> held = service.describeScalingPolicies(triple.serviceNamespace(), triple.resourceId(),
                triple.scalableDimension(), List.of(policyName), ctx.region());
        if (!held.isEmpty() && !(ctx.isUpdate() && held.getFirst().getPolicyArn().equals(ctx.priorPhysicalId()))) {
            throw CfnExceptions.alreadyExists(SCALING_POLICY, held.getFirst().getPolicyArn());
        }
        ScalingPolicy policy = service.putScalingPolicy(policyName, policyType,
                triple.serviceNamespace(), triple.resourceId(), triple.scalableDimension(),
                targetTracking, stepScaling, predictiveScaling, ctx.region());
        // Ref on a scaling policy is its ARN, so the ARN is the physical id rather than the name.
        r.setPhysicalId(policy.getPolicyArn());
        r.getAttributes().put("Arn", policy.getPolicyArn());
    }

    private SuspendedState suspendedState(JsonNode props, ProvisionContext ctx) {
        JsonNode node = ctx.engine().resolveNode(props.path("SuspendedState"));
        if (node == null || !node.isObject()) {
            // RegisterScalableTarget leaves what it does not get, so a dropped state is sent with nothing suspended.
            return ctx.previouslyDeclared("SuspendedState") ? new SuspendedState() : null;
        }
        SuspendedState state = new SuspendedState();
        if (node.hasNonNull("DynamicScalingInSuspended")) {
            state.setDynamicScalingInSuspended(JsonNodes.asBoolean(node.get("DynamicScalingInSuspended"), false));
        }
        if (node.hasNonNull("DynamicScalingOutSuspended")) {
            state.setDynamicScalingOutSuspended(JsonNodes.asBoolean(node.get("DynamicScalingOutSuspended"), false));
        }
        if (node.hasNonNull("ScheduledScalingSuspended")) {
            state.setScheduledScalingSuspended(JsonNodes.asBoolean(node.get("ScheduledScalingSuspended"), false));
        }
        return state;
    }

    private Integer requiredInteger(JsonNode props, String name, ProvisionContext ctx) {
        String value = Triple.required(ctx.resolveOptional(props, name), name);
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationException", name + " must be an integer, got: " + value, 400);
        }
    }

    /** The (namespace, resource id, dimension) a target is keyed by, and CloudFormation's {@code |} form of it. */
    private record Triple(String serviceNamespace, String resourceId, String scalableDimension) {

        static Triple fromProperties(JsonNode props, ProvisionContext ctx) {
            return new Triple(required(ctx.resolveOptional(props, "ServiceNamespace"), "ServiceNamespace"),
                    required(ctx.resolveOptional(props, "ResourceId"), "ResourceId"),
                    required(ctx.resolveOptional(props, "ScalableDimension"), "ScalableDimension"));
        }

        /**
         * A policy names its target either by the three properties or by {@code ScalingTargetId},
         * which is a {@code Ref} to the target and therefore already the composite.
         */
        static Triple forPolicy(JsonNode props, ProvisionContext ctx) {
            String targetId = ctx.resolveOptional(props, "ScalingTargetId");
            if (targetId == null || targetId.isBlank()) {
                return fromProperties(props, ctx);
            }
            return parse(targetId);
        }

        static Triple parse(String targetId) {
            String[] parts = targetId.split("\\|", -1);
            if (parts.length != 3) {
                throw new AwsException("ValidationException",
                        "ScalingTargetId must be resourceId|scalableDimension|serviceNamespace, got: " + targetId, 400);
            }
            return new Triple(parts[2], parts[0], parts[1]);
        }

        String composite() {
            return resourceId + "|" + scalableDimension + "|" + serviceNamespace;
        }

        static String required(String value, String name) {
            if (value == null || value.isBlank()) {
                throw new AwsException("ValidationException", name + " is required.", 400);
            }
            return value;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        if (SCALABLE_TARGET.equals(resourceType)) {
            String[] parts = physicalId.split("\\|", -1);
            if (parts.length == 3) {
                // Deregistering takes the target's policies and their alarms with it, as on AWS.
                CfnDeletes.safeDelete("Scalable target", physicalId,
                        () -> service.deregisterScalableTarget(parts[2], parts[0], parts[1], region),
                        "ObjectNotFoundException");
            }
            return;
        }
        deletePolicyByArn(physicalId, region);
    }

    /**
     * A policy's physical id is its ARN, and the service deletes by the triple plus the name, so the
     * policy is looked up by ARN rather than parsed out of it. A policy already gone, which
     * deregistering its target does, is not an error: the stack is being torn down either way.
     */
    private void deletePolicyByArn(String policyArn, String region) {
        service.findPolicyByArn(policyArn, region).ifPresent(policy ->
                CfnDeletes.safeDelete("Scaling policy", policyArn,
                        () -> service.deleteScalingPolicy(policy.getPolicyName(), policy.getServiceNamespace(),
                                policy.getResourceId(), policy.getScalableDimension(), region),
                        "ObjectNotFoundException"));
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        Triple triple = Triple.parse(physicalId);
        return service.describeScalableTargets(triple.serviceNamespace(), List.of(triple.resourceId()),
                triple.scalableDimension(), region).stream().findFirst().orElse(null);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (held.isNull()) {
            // It was deregistered outside the stack, and the update registered it again.
            delete(resourceType, physicalId, region);
        } else {
            service.restoreScalableTarget(objectMapper.convertValue(held, ScalableTarget.class), region);
        }
    }

    /** Only a target has a snapshot: the engine provisions a policy again with what it had. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (!SCALABLE_TARGET.equals(resource.getResourceType())) {
            return ReplacementCleanup.rollback(resource, this::delete);
        }
        MovedTags.restore(resource, this::tagCalls);
        return undoUpdate(resource);
    }
}
