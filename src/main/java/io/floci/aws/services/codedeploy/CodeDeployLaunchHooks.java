package io.floci.aws.services.codedeploy;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import io.floci.aws.services.codedeploy.model.DeploymentGroup;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What CodeDeploy does to the Auto Scaling groups of a deployment group with the group's service role: its launch hooks,
 * and the processes that a deployment suspends.
 */
@ApplicationScoped
public class CodeDeployLaunchHooks {
    private static final int LAUNCH_HEARTBEAT_TIMEOUT_SECONDS = 600;
    private static final Set<String> SUSPENDABLE =
            Set.of("Terminate", "AZRebalance", "InstanceRefresh", "ScheduledActions");
    private final AutoScalingService scaling;
    private final ServiceRoleCallAuthorizer authorizer;
    private final RegionResolver regionResolver;

    @Inject
    public CodeDeployLaunchHooks(AutoScalingService scaling, ServiceRoleCallAuthorizer authorizer,
                                 RegionResolver regionResolver) {
        this.scaling = scaling;
        this.authorizer = authorizer;
        this.regionResolver = regionResolver;
    }

    List<Map<String, Object>> configure(String region, DeploymentGroup previous, DeploymentGroup desired) {
        List<Map<String, Object>> requested = groups(desired);
        if (!requested.isEmpty() && !"Server".equals(desired.getComputePlatform())) {
            throw new AwsException("InvalidAutoScalingGroupException",
                    "Auto Scaling groups require the Server compute platform", 400);
        }
        Map<String, AutoScalingGroup> selected = new LinkedHashMap<>();
        for (Map<String, Object> reference : requested) {
            if (!(reference.get("name") instanceof String name) || name.isBlank()) {
                throw new AwsException("InvalidAutoScalingGroupException", "An Auto Scaling group name is required", 400);
            }
            AutoScalingGroup group = find(region, name);
            if (group == null) {
                throw new AwsException("InvalidAutoScalingGroupException", "Auto Scaling group not found: " + name, 400);
            }
            requirePermission(region, desired, group, "PutLifecycleHook");
            selected.put(name, group);
        }
        List<Map<String, Object>> removed = groups(previous).stream()
                .filter(reference -> !selected.containsKey(reference.get("name"))).toList();
        String hook = hookName(desired);
        List<String> installed = new ArrayList<>();
        Map<String, HookSettings> overwritten = new LinkedHashMap<>();
        try {
            for (String name : selected.keySet()) {
                List<LifecycleHook> existing = scaling.describeLifecycleHooks(region, name, List.of(hook));
                if (existing.isEmpty()) {
                    installed.add(name);
                } else {
                    LifecycleHook previousHook = existing.getFirst();
                    overwritten.put(name, new HookSettings(previousHook.getLifecycleTransition(),
                            previousHook.getHeartbeatTimeout(), previousHook.getDefaultResult()));
                }
                scaling.putLifecycleHook(region, name, hook, "autoscaling:EC2_INSTANCE_LAUNCHING",
                        null, null, null, LAUNCH_HEARTBEAT_TIMEOUT_SECONDS, "ABANDON");
            }
        } catch (RuntimeException failure) {
            for (String name : installed) {
                try {
                    scaling.deleteLifecycleHook(region, name, hook);
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            for (Map.Entry<String, HookSettings> entry : overwritten.entrySet()) {
                HookSettings settings = entry.getValue();
                try {
                    scaling.putLifecycleHook(region, entry.getKey(), hook, settings.transition(),
                            null, null, null, settings.heartbeatTimeout(), settings.defaultResult());
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
        desired.setAutoScalingGroups(selected.keySet().stream()
                .map(name -> Map.<String, Object>of("name", name, "hook", hook)).toList());
        return delete(region, desired, removed);
    }

    List<Map<String, Object>> delete(String region, DeploymentGroup group) {
        return delete(region, group, groups(group));
    }

    private List<Map<String, Object>> delete(String region, DeploymentGroup group,
                                              List<Map<String, Object>> references) {
        List<Map<String, Object>> remaining = new ArrayList<>();
        for (Map<String, Object> reference : references) {
            AutoScalingGroup scalingGroup = find(region, (String) reference.get("name"));
            if (scalingGroup == null || scaling.describeLifecycleHooks(region, scalingGroup.getAutoScalingGroupName(),
                    List.of(hookName(group))).isEmpty()) {
                continue;
            }
            if (!allowed(region, group, scalingGroup, "DeleteLifecycleHook")) {
                remaining.add(Map.of("name", scalingGroup.getAutoScalingGroupName(), "hook", hookName(group)));
                continue;
            }
            try {
                delete(region, group, reference);
            } catch (AwsException failure) {
                if (find(region, (String) reference.get("name")) != null) {
                    remaining.add(Map.of("name", scalingGroup.getAutoScalingGroupName(), "hook", hookName(group)));
                }
            }
        }
        return List.copyOf(remaining);
    }

    void heartbeat(String region, DeploymentGroup group, String scalingGroup, String instance, String token) {
        AutoScalingGroup selected = requireGroup(region, scalingGroup);
        requirePermission(region, group, selected, "RecordLifecycleActionHeartbeat");
        scaling.recordLifecycleActionHeartbeat(region, scalingGroup, hookName(group), instance, token);
    }

    void complete(String region, DeploymentGroup group, String scalingGroup,
                  String instance, String token, String result) {
        AutoScalingGroup selected = requireGroup(region, scalingGroup);
        requirePermission(region, group, selected, "CompleteLifecycleAction");
        scaling.completeLifecycleAction(region, scalingGroup, hookName(group), instance, result, token);
    }

    /** The {@code autoScalingGroupProcessesToSuspend} of the group's {@code ec2DeploymentOptions}. */
    private static List<String> processesToSuspend(DeploymentGroup group) {
        Object processes = group.getEc2DeploymentOptions() == null ? null
                : group.getEc2DeploymentOptions().get("autoScalingGroupProcessesToSuspend");
        return processes instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of();
    }

    /** Refuses processes that cannot be suspended, and any for a group whose deployments do not update Auto Scaling groups. */
    static void requireSuspendable(DeploymentGroup group) {
        List<String> processes = processesToSuspend(group);
        if (!SUSPENDABLE.containsAll(processes)) {
            throw new AwsException("InvalidAutoScalingGroupProcessToSuspendException",
                    "The autoScalingGroupProcessesToSuspend list in ec2DeploymentOptions contains a process that is not "
                            + "valid. Valid values are Terminate, AZRebalance, InstanceRefresh, and ScheduledActions. "
                            + "Process names are case sensitive.", 400);
        }
        boolean inPlace = group.getDeploymentStyle() == null
                || !"BLUE_GREEN".equals(group.getDeploymentStyle().get("deploymentType"));
        if (!processes.isEmpty() && (!inPlace || groups(group).isEmpty())) {
            throw new AwsException("InvalidAutoScalingGroupProcessToSuspendException",
                    "autoScalingGroupProcessesToSuspend applies only to in-place deployments to Amazon EC2 instances in "
                            + "Auto Scaling groups.", 400);
        }
    }

    /**
     * Suspends the processes that {@code owner} names in each of its Auto Scaling groups, as a deployment does before it
     * reaches an instance.
     *
     * @return resumes them, as the deployment does when it ends
     */
    Runnable suspendProcesses(String region, DeploymentGroup owner) {
        List<String> processes = processesToSuspend(owner);
        List<AutoScalingGroup> suspended = new ArrayList<>();
        Runnable resume = () -> suspended.forEach(group -> resumeProcesses(region, owner, group, processes));
        // Auto Scaling takes an empty list for all processes.
        for (String name : processes.isEmpty() ? Set.<String>of() : groupNames(owner)) {
            try {
                AutoScalingGroup group = requireGroup(region, name);
                requirePermission(region, owner, group, "SuspendProcesses");
                scaling.suspendProcesses(region, name, processes);
                suspended.add(group);
            } catch (RuntimeException failure) {
                resume.run();
                throw failure;
            }
        }
        return resume;
    }

    /** Resumes what a deployment had suspended that did not live to do so itself. */
    void resumeProcesses(String region, DeploymentGroup owner) {
        List<String> processes = processesToSuspend(owner);
        for (String name : processes.isEmpty() ? Set.<String>of() : groupNames(owner)) {
            AutoScalingGroup group = find(region, name);
            if (group != null) {
                resumeProcesses(region, owner, group, processes);
            }
        }
    }

    private void resumeProcesses(String region, DeploymentGroup owner, AutoScalingGroup group,
                                 List<String> processes) {
        requirePermission(region, owner, group, "ResumeProcesses");
        scaling.resumeProcesses(region, group.getAutoScalingGroupName(), processes);
    }

    private void delete(String region, DeploymentGroup group, Map<String, Object> reference) {
        String name = (String) reference.get("name");
        if (find(region, name) != null) {
            scaling.deleteLifecycleHook(region, name, hookName(group));
        }
    }

    private AutoScalingGroup requireGroup(String region, String name) {
        AutoScalingGroup group = find(region, name);
        if (group == null) {
            throw new AwsException("InvalidAutoScalingGroupException", "Auto Scaling group not found: " + name, 400);
        }
        return group;
    }

    private AutoScalingGroup find(String region, String name) {
        return scaling.describeAutoScalingGroups(region, List.of(name)).stream().findFirst().orElse(null);
    }

    private void requirePermission(String region, DeploymentGroup owner, AutoScalingGroup group, String action) {
        if (!allowed(region, owner, group, action)) {
            throw new AwsException("InvalidRoleException",
                    "The CodeDeploy service role cannot perform autoscaling:" + action
                            + " for " + group.getAutoScalingGroupName(), 400);
        }
    }

    private boolean allowed(String region, DeploymentGroup owner, AutoScalingGroup group, String action) {
        Map<String, List<String>> tags = new HashMap<>();
        group.getTags().forEach((key, value) -> {
            tags.put("aws:ResourceTag/" + key, List.of(value));
            tags.put("autoscaling:ResourceTag/" + key, List.of(value));
        });
        String account = regionResolver.getAccountId();
        String groupArn = CodeDeployService.deploymentGroupArn(region, account, owner.getApplicationName(),
                owner.getDeploymentGroupName());
        return authorizer.authorizeWithResourceContext("codedeploy", owner.getServiceRoleArn(),
                "autoscaling:" + action, group.getAutoScalingGroupArn(), groupArn, account, tags) == Decision.ALLOW;
    }

    private record HookSettings(String transition, int heartbeatTimeout, String defaultResult) {}

    static String hookName(DeploymentGroup group) {
        return "CodeDeploy-managed-automatic-launch-deployment-hook-" + group.getDeploymentGroupId();
    }

    static Set<String> groupNames(DeploymentGroup group) {
        return groups(group).stream().map(reference -> (String) reference.get("name")).collect(Collectors.toSet());
    }

    private static List<Map<String, Object>> groups(DeploymentGroup group) {
        return group == null || group.getAutoScalingGroups() == null ? List.of() : group.getAutoScalingGroups();
    }
}
