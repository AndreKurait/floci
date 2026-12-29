package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerOverride;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.TaskOverride;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** What RunTask and StartTask refuse of a request before any task of it is placed, in Amazon ECS's words. */
final class TaskRules {

    private TaskRules() {
    }

    /** What both refuse of the definition and of the overrides the tasks are started with. */
    static void check(RunTaskRequest request, TaskDefinition definition) {
        if (EcsService.STATUS_INACTIVE.equals(definition.getStatus())) {
            throw ServiceRules.invalid("TaskDefinition is inactive");
        }
        checkOverrides(request, definition);
        checkVolumes(request, definition);
    }

    /**
     * What RunTask refuses besides, where the caller names no instance.
     *
     * @param launchType where the tasks go: {@code FARGATE} as soon as one of them runs there
     */
    static void checkRun(RunTaskRequest request, LaunchType launchType, TaskDefinition definition) {
        ServiceRules.checkLaunchType(launchType, definition);
        ServiceRules.checkPlacement(request.getUnparsed(),
                ServiceRules.entries(definition.getUnparsed(), "placementConstraints").size(), launchType);
        ServiceRules.checkPlatform(request.getPlatformVersion(), launchType, definition);
        ServiceRules.checkNetwork(request.getNetworkConfiguration(), launchType, definition);
    }

    /** The containers fit in the task as they are overridden; a request without overrides is not checked again. */
    private static void checkOverrides(RunTaskRequest request, TaskDefinition definition) {
        TaskOverride overrides = request.getOverrides();
        if (overrides == null || definition.getContainerDefinitions() == null) {
            return;
        }
        String taskCpu = overrides.getCpu() != null ? overrides.getCpu() : definition.getCpu();
        String taskMemory = overrides.getMemory() != null ? overrides.getMemory() : definition.getMemory();
        Integer memoryLimit = EcsContainerManager.parseTaskMemoryMb(taskMemory);
        Integer cpuLimit = EcsContainerManager.parseTaskCpuUnits(taskCpu);
        long reserved = 0;
        for (ContainerDefinition container : definition.getContainerDefinitions()) {
            ContainerOverride override = overrideOf(request, container.getName());
            Integer cpu = override != null && override.getCpu() != null ? override.getCpu() : container.getCpu();
            reserved += cpu == null ? 0 : cpu;
            if (override == null) {
                continue;
            }
            Integer memory = override.getMemory() != null ? override.getMemory() : container.getMemory();
            Integer reservation = override.getMemoryReservation() != null
                    ? override.getMemoryReservation() : container.getMemoryReservation();
            if (memory != null && reservation != null && memory < reservation) {
                throw ServiceRules.invalid("Invalid setting for container '" + container.getName()
                        + "'. 'memory' must be greater than or equal to 'memoryReservation'.");
            }
            if (memoryLimit != null && memory != null && memory > memoryLimit) {
                throw ServiceRules.invalid("'memory' setting for container '" + container.getName()
                        + "' is greater than for task.");
            }
        }
        if (cpuLimit != null && reserved > cpuLimit) {
            throw ServiceRules.invalid("Sum of container 'cpu' greater than task 'cpu'.");
        }
    }

    private static ContainerOverride overrideOf(RunTaskRequest request, String container) {
        List<ContainerOverride> overrides = request.getContainerOverrides();
        return overrides == null ? null : overrides.stream()
                .filter(override -> Objects.equals(container, override.getName())).findFirst().orElse(null);
    }

    /** A request configures only the volumes the definition leaves to the launch. */
    private static void checkVolumes(RunTaskRequest request, TaskDefinition definition) {
        for (Object entry : ServiceRules.entries(request.getUnparsed(), "volumeConfigurations")) {
            Object name = entry instanceof Map<?, ?> configuration ? configuration.get("name") : null;
            boolean atLaunch = definition.getVolumes() != null && definition.getVolumes().stream()
                    .anyMatch(volume -> volume.name() != null && volume.name().equals(name)
                            && volume.configuredAtLaunch());
            if (!atLaunch) {
                throw ServiceRules.invalid("The volume name '" + name + "' in your request does not have a matching"
                        + " volume in your Task Definition that is configurable at launch.");
            }
        }
    }
}
