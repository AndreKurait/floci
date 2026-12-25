package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Set;

/**
 * CloudFormation provisioning for {@code AWS::AutoScaling::LifecycleHook}, backed by
 * {@link AutoScalingService}. The physical id is the hook name, as in AWS.
 */
@ApplicationScoped
public class AutoScalingLifecycleHookCfnProvisioner extends UntaggedCfnLifecycle {

    private static final String TYPE = "AWS::AutoScaling::LifecycleHook";
    private static final int DEFAULT_HEARTBEAT_TIMEOUT = 3600;
    private static final String DEFAULT_RESULT = "ABANDON";

    private final AutoScalingService autoScalingService;

    @Inject
    public AutoScalingLifecycleHookCfnProvisioner(AutoScalingService autoScalingService) {
        this.autoScalingService = autoScalingService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        begin(r, ctx);
        String existingName = r.getPhysicalId();
        String hookName = ctx.resolveOptional(props, "LifecycleHookName");
        if (hookName == null || hookName.isBlank()) {
            // An unnamed hook keeps the name its first execution generated. Minting a fresh one on
            // every update leaves the previous hook on the group with nothing referencing it.
            hookName = existingName != null && !existingName.isBlank()
                    ? existingName
                    : ctx.generatePhysicalName(r.getLogicalId(), 255, false);
        }
        Integer heartbeat = ctx.resolveOptionalInt(props, "HeartbeatTimeout");
        String defaultResult = ctx.resolveOptional(props, "DefaultResult");
        // PutLifecycleHook leaves what it does not get, so a dropped setting is sent with its default.
        if (heartbeat == null && ctx.previouslyDeclared("HeartbeatTimeout")) {
            heartbeat = DEFAULT_HEARTBEAT_TIMEOUT;
        }
        if (defaultResult == null && ctx.previouslyDeclared("DefaultResult")) {
            defaultResult = DEFAULT_RESULT;
        }
        String asgName = ctx.resolveOptional(props, "AutoScalingGroupName");
        String existingAsg = r.getAttributes() == null ? null : r.getAttributes().get("AutoScalingGroupName");
        // LifecycleHookName and AutoScalingGroupName are both createOnly, so a change to either is a
        // replacement. Provisioning through it would put the new hook in place and overwrite the id
        // that delete uses, leaving the previous hook on its group and still firing. Reported the
        // same way EcsCapacityCfnProvisioner reports a changed Name.
        requireUnchanged("LifecycleHookName", existingName, hookName);
        requireUnchanged("AutoScalingGroupName", existingAsg, asgName);
        // PutLifecycleHook overwrites the hook of that name on the group, so a create refuses one the stack
        // did not make. A resource that already holds the name is the stack's own, and an unnamed hook gets a
        // fresh generated name.
        boolean held = existingName != null && !existingName.isBlank();
        if (!held && asgName != null && !asgName.isBlank()
                && !autoScalingService.describeLifecycleHooks(ctx.region(), asgName, List.of(hookName)).isEmpty()) {
            throw CfnExceptions.alreadyExists(TYPE, asgName + "|" + hookName);
        }
        // Recorded so delete can scope to the owning group: hook names are unique only within one.
        if (asgName != null && !asgName.isBlank()) {
            r.getAttributes().put("AutoScalingGroupName", asgName);
        }
        String name = hookName;
        Integer timeout = heartbeat;
        String result = defaultResult;
        Runnable put = () -> autoScalingService.putLifecycleHook(ctx.region(),
                asgName,
                name,
                ctx.resolveOptional(props, "LifecycleTransition"),
                ctx.resolveOptional(props, "NotificationTargetARN"),
                ctx.resolveOptional(props, "RoleARN"),
                ctx.resolveOptional(props, "NotificationMetadata"),
                timeout,
                result);
        if (held) {
            change(r, ctx, put);
        } else {
            put.run();
        }
        r.setPhysicalId(hookName);
    }

    /** The hook with the group that has it: the physical ID names a hook only within its group. */
    @Override
    Object heldOf(StackResource owner, String region) {
        String group = owner.getAttributes().get("AutoScalingGroupName");
        LifecycleHook hook = autoScalingService.describeLifecycleHooks(region, group, List.of(owner.getPhysicalId()))
                .stream().findFirst().orElse(null);
        return MAPPER.createObjectNode().put("group", group).set("hook", MAPPER.valueToTree(hook));
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        throw new UnsupportedOperationException("A hook is found by its group: heldOf");
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (held.path("hook").isNull()) {
            // It was gone, and the update made it again.
            autoScalingService.deleteLifecycleHook(region, text(held, "group"), physicalId);
        } else {
            autoScalingService.restoreLifecycleHook(region,
                    MAPPER.convertValue(held.path("hook"), LifecycleHook.class));
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    /** Rejects a change to a createOnly property rather than stranding the resource it names. */
    private void requireUnchanged(String property, String existing, String requested) {
        if (existing == null || existing.isBlank() || requested == null || requested.isBlank()) {
            return;
        }
        if (!existing.equals(requested)) {
            throw new AwsException("ValidationError",
                    "Updating " + property + " requires resource replacement, which is not supported.", 400);
        }
    }

    /**
     * Deletes the hook on the group that owns it. Hook names are unique only within an Auto Scaling
     * group, so deleting by name alone takes out an identically named hook on an unrelated group
     * and stops its lifecycle action.
     */
    @Override
    public void delete(StackResource resource, String region) {
        String hookName = resource.getPhysicalId();
        if (hookName == null || hookName.isBlank()) {
            return;
        }
        String asgName = resource.getAttributes() == null
                ? null : resource.getAttributes().get("AutoScalingGroupName");
        if (asgName != null && !asgName.isBlank()) {
            autoScalingService.deleteLifecycleHook(region, asgName, hookName);
            return;
        }
        delete(resource.getResourceType(), hookName, region);
    }

    /**
     * Fallback for resources provisioned before the group was recorded. The hook still has to go —
     * it may sit on a group that outlives the stack — but without the owner this can only match by
     * name within the region.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        autoScalingService.deleteLifecycleHookByName(region, physicalId);
    }
}
