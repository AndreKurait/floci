package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.ContainerDependency;
import io.floci.aws.services.ecs.model.HealthCheck;
import io.floci.aws.services.ecs.model.LogConfiguration;
import io.floci.aws.services.ecs.model.MountPoint;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.PortMapping;
import io.floci.aws.services.ecs.model.RegisterTaskDefinitionRequest;
import io.floci.aws.services.ecs.model.Volume;
import io.floci.aws.services.ecs.model.VolumeFrom;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * What RegisterTaskDefinition refuses of a definition with a {@code ClientException}, in Amazon ECS's words: a request
 * it refuses adds no revision to the family. A definition that is stored already is not checked again.
 */
final class TaskDefinitionRules {

    private static final int MAX_CONTAINERS = 10;
    private static final int MAX_PLACEMENT_CONSTRAINTS = 10;
    private static final int MIN_FARGATE_STOP_TIMEOUT = 2;
    private static final int MAX_FARGATE_STOP_TIMEOUT = 120;
    private static final String AGENT_LABEL_PREFIX = "com.amazonaws.ecs";
    private static final String STREAM_PREFIX = "awslogs-stream-prefix";
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9_-]{1,255}");
    private static final String PORT_NAME = "^[a-z0-9_][a-z0-9_-]{0,63}$";
    private static final Pattern PORT_NAME_PATTERN = Pattern.compile(PORT_NAME);
    /** The kernel parameters of the IPC namespace a container may set, besides {@code fs.mqueue.} and {@code net.}. */
    private static final List<String> IPC_CONTROLS = List.of("kernel.msgmax", "kernel.msgmnb", "kernel.msgmni",
            "kernel.sem", "kernel.shmall", "kernel.shmmax", "kernel.shmmni", "kernel.shm_rmid_forced");

    private TaskDefinitionRules() {
    }

    /** The rules of every definition, whatever launch type it is for. */
    static void check(RegisterTaskDefinitionRequest request, String accountId) {
        List<ContainerDefinition> containers = request.getContainerDefinitions();
        requireValid(request.getFamily(), "Family");
        if (containers == null || containers.isEmpty()) {
            throw refused("Container list cannot be empty.");
        }
        if (containers.size() > MAX_CONTAINERS) {
            throw refused("Too many containers.");
        }
        checkRequestMembers(request);
        checkRole(request.getTaskRoleArn(), accountId);
        checkRole(request.getExecutionRoleArn(), accountId);
        containers.forEach(TaskDefinitionRules::checkIdentity);
        Map<String, ContainerDefinition> byName = byName(containers);
        if (containers.stream().noneMatch(ContainerDefinition::isEssential)) {
            throw refused("Task definition doesn't have any essential container.");
        }
        NetworkMode mode = request.getNetworkMode() == null ? NetworkMode.bridge : request.getNetworkMode();
        Set<String> volumes = volumeNames(request.getVolumes());
        for (ContainerDefinition container : containers) {
            checkResources(container);
            checkHealthCheck(container);
            checkReferences(container, byName, volumes);
            checkLabels(container);
            checkLimits(container);
            checkNetwork(container, mode);
        }
        checkFirelensRouter(containers);
        checkExecutionRole(request);
    }

    /**
     * What Fargate needs besides: the execution role it pulls an image from ECR and writes a log with, a prefix for the
     * streams of that log, and a stop timeout it can keep.
     */
    static void checkFargate(RegisterTaskDefinitionRequest request, Predicate<String> ecrImage) {
        boolean noRole = isBlank(request.getExecutionRoleArn());
        for (ContainerDefinition container : request.getContainerDefinitions()) {
            if (noRole && ecrImage.test(container.getImage())) {
                throw refused("Fargate requires task definition to have execution role ARN to support ECR images.");
            }
            LogConfiguration log = container.getLogConfiguration();
            if (log != null && "awslogs".equals(log.logDriver())) {
                if (noRole) {
                    throw refused("Fargate requires task definition to have execution role ARN to support log driver"
                            + " awslogs.");
                }
                if (log.options() == null || isBlank(log.options().get(STREAM_PREFIX))) {
                    throw refused("Fargate requires log configuration options to include " + STREAM_PREFIX
                            + " to support log driver awslogs.");
                }
            }
            Integer stopTimeout = container.getStopTimeout();
            if (stopTimeout != null && stopTimeout < MIN_FARGATE_STOP_TIMEOUT) {
                throw refused("Granular stop timeout on container '" + container.getName() + "' must be at least "
                        + MIN_FARGATE_STOP_TIMEOUT + " seconds.");
            }
            if (stopTimeout != null && stopTimeout > MAX_FARGATE_STOP_TIMEOUT) {
                throw refused("Tasks using the Fargate launch type must have a container stop timeout of less than "
                        + MAX_FARGATE_STOP_TIMEOUT + " seconds.");
            }
        }
    }

    /** The members of the task the containers share: its volumes, constraints and fault injection. */
    private static void checkRequestMembers(RegisterTaskDefinitionRequest request) {
        if (hasEntries(request.getUnparsed(), "inferenceAccelerators")) {
            throw refused("Unsupported field 'inferenceAccelerators'.");
        }
        if (request.getVolumes() != null) {
            request.getVolumes().forEach(volume -> requireValid(volume.name(), "volume.name"));
        }
        if (list(request.getUnparsed(), "placementConstraints").size() > MAX_PLACEMENT_CONSTRAINTS) {
            throw refused("maximum number of constraints is " + MAX_PLACEMENT_CONSTRAINTS + ".");
        }
        Object faultInjection = member(request.getUnparsed(), "enableFaultInjection");
        if (Boolean.TRUE.equals(faultInjection) && request.getNetworkMode() != NetworkMode.awsvpc
                && request.getNetworkMode() != NetworkMode.host) {
            throw refused("Only AWSVPC and HOST Network Modes are supported for enabling Fault Injection.");
        }
    }

    /** A role given by its ARN is one of the account the definition is registered in. A short name always is. */
    private static void checkRole(String role, String accountId) {
        if (isBlank(role) || !AwsArnUtils.looksLikeArn(role)) {
            return;
        }
        boolean own;
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(role);
            own = AwsArnShapes.roleName(arn).isPresent() && arn.accountId().equals(accountId);
        } catch (IllegalArgumentException malformed) {
            own = false;
        }
        if (!own) {
            throw refused("Role is not valid");
        }
    }

    private static void checkIdentity(ContainerDefinition container) {
        if (isBlank(container.getName())) {
            throw refused("Container.name should not be null or empty.");
        }
        requireValid(container.getName(), "Container.name");
        if (isBlank(container.getImage())) {
            throw refused("Container.image should not be null or empty.");
        }
    }

    private static Map<String, ContainerDefinition> byName(List<ContainerDefinition> containers) {
        Map<String, ContainerDefinition> byName = new LinkedHashMap<>();
        for (ContainerDefinition container : containers) {
            if (byName.put(container.getName(), container) != null) {
                throw refused("Container names must be unique within a task definition.");
            }
        }
        return byName;
    }

    private static Set<String> volumeNames(List<Volume> volumes) {
        return volumes == null ? Set.of()
                : volumes.stream().map(Volume::name).collect(Collectors.toCollection(HashSet::new));
    }

    private static void checkResources(ContainerDefinition container) {
        if (container.getCpu() != null && container.getCpu() < 0) {
            throw refused("Invalid 'cpu' setting for container '" + container.getName() + "'.");
        }
        if (container.getMemory() != null && container.getMemoryReservation() != null
                && container.getMemory() < container.getMemoryReservation()) {
            throw refused("Invalid setting for container '" + container.getName()
                    + "'. 'memory' must be greater than or equal to 'memoryReservation'.");
        }
    }

    private static void checkHealthCheck(ContainerDefinition container) {
        HealthCheck check = container.getHealthCheck();
        if (check == null) {
            return;
        }
        checkBounds("interval", check.interval(), 5, 300, container);
        checkBounds("timeout", check.timeout(), 2, 60, container);
        checkBounds("retries", check.retries(), 1, 10, container);
        checkBounds("startPeriod", check.startPeriod(), 0, 300, container);
    }

    private static void checkBounds(String member, Integer value, int min, int max, ContainerDefinition container) {
        if (value != null && (value < min || value > max)) {
            throw refused("Health check " + member + " must be " + (value < min
                    ? "greater than or equal to the minimum allowed value " + min
                    : "less than or equal to the maximum allowed value " + max)
                    + " for container '" + container.getName() + "'");
        }
    }

    /** The volumes and the other containers a container names. */
    private static void checkReferences(ContainerDefinition container, Map<String, ContainerDefinition> byName,
                                        Set<String> volumes) {
        for (MountPoint mount : orEmpty(container.getMountPoints())) {
            if (!isBlank(mount.sourceVolume()) && !volumes.contains(mount.sourceVolume())) {
                throw refused("Unknown volume '" + mount.sourceVolume() + "'.");
            }
        }
        for (VolumeFrom source : orEmpty(container.getVolumesFrom())) {
            if (!isBlank(source.sourceContainer()) && !byName.containsKey(source.sourceContainer())) {
                throw refused("Invalid 'volumesFrom' setting. Unknown container: '" + source.sourceContainer() + "'.");
            }
        }
        for (ContainerDependency dependency : orEmpty(container.getDependsOn())) {
            ContainerDefinition awaited = byName.get(dependency.containerName());
            if (awaited == null) {
                continue;
            }
            if (ContainerDependency.HEALTHY.equals(dependency.condition()) && awaited.getHealthCheck() == null) {
                throw refused("A dependency container with HEALTHY condition must have health check configured");
            }
            boolean exits = ContainerDependency.SUCCESS.equals(dependency.condition())
                    || ContainerDependency.COMPLETE.equals(dependency.condition());
            if (exits && awaited.isEssential()) {
                throw refused("A dependency container with SUCCESS or COMPLETE condition cannot be an essential"
                        + " container");
            }
        }
    }

    private static void checkLabels(ContainerDefinition container) {
        if (container.getDockerLabels() == null) {
            return;
        }
        for (String key : container.getDockerLabels().keySet()) {
            if (key.startsWith(AGENT_LABEL_PREFIX)) {
                throw refused("Docker label key " + key + " must not start with Amazon ECS Agent prefix "
                        + AGENT_LABEL_PREFIX);
            }
        }
    }

    /** The limits and kernel parameters a container sets for itself. */
    private static void checkLimits(ContainerDefinition container) {
        for (Object entry : list(container.getUnparsed(), "ulimits")) {
            if (entry instanceof Map<?, ?> limit && limit.get("softLimit") instanceof Number soft
                    && limit.get("hardLimit") instanceof Number hard && hard.longValue() >= 0
                    && soft.longValue() > hard.longValue()) {
                throw refused("Soft limit exceeds hard limit for ulimit " + limit.get("name"));
            }
        }
        for (Object entry : list(container.getUnparsed(), "systemControls")) {
            if (entry instanceof Map<?, ?> control && control.get("namespace") instanceof String namespace
                    && !namespace.startsWith("fs.mqueue.") && !namespace.startsWith("net.")
                    && !IPC_CONTROLS.contains(namespace)) {
                throw refused("The 'systemControls' namespace " + namespace + " must start with ipc prefix"
                        + " 'fs.mqueue.' or network prefix 'net.' or be one of: " + IPC_CONTROLS
                        + "'. Change the value and try again.");
            }
        }
    }

    private static void checkNetwork(ContainerDefinition container, NetworkMode mode) {
        if (mode == NetworkMode.awsvpc) {
            if (!orEmpty(container.getLinks()).isEmpty()) {
                throw refused("Links are not supported when networkMode=awsvpc.");
            }
            if (!isBlank(container.getHostname())) {
                throw refused("hostname is not supported on container when networkMode=awsvpc.");
            }
            if (!orEmpty(container.getDnsServers()).isEmpty()) {
                throw refused("DNS servers are not supported on container when networkMode=awsvpc.");
            }
            if (hasEntries(container.getUnparsed(), "extraHosts")) {
                throw refused("Extra hosts are not supported on container when networkMode=awsvpc.");
            }
        }
        boolean ownPorts = mode == NetworkMode.awsvpc || mode == NetworkMode.host;
        for (PortMapping mapping : orEmpty(container.getPortMappings())) {
            if (ownPorts && mapping.hostPort() != 0 && mapping.hostPort() != mapping.containerPort()) {
                throw refused("When networkMode=" + mode
                        + ", the host ports and container ports in port mappings must match.");
            }
            if (mapping.name() != null && !PORT_NAME_PATTERN.matcher(mapping.name()).matches()) {
                throw refused("When networkMode=" + mode + ", port mapping name must match the expected pattern "
                        + PORT_NAME);
            }
        }
    }

    private static void checkFirelensRouter(List<ContainerDefinition> containers) {
        boolean routed = containers.stream().map(ContainerDefinition::getLogConfiguration)
                .anyMatch(log -> log != null && "awsfirelens".equals(log.logDriver()));
        if (routed && containers.stream().allMatch(container -> container.getFirelensConfiguration() == null)) {
            throw refused("When awsfirelens log driver is specified in log configuration, a firelens configuration"
                    + " object must be configured in one of the containers.");
        }
    }

    /** What a container is given with the task's execution role: its secrets and a private registry's credentials. */
    private static void checkExecutionRole(RegisterTaskDefinitionRequest request) {
        if (!isBlank(request.getExecutionRoleArn())) {
            return;
        }
        for (ContainerDefinition container : request.getContainerDefinitions()) {
            if (!isBlank(container.getRepositoryCredentialsParameter())) {
                throw refused("Private repository authentication requires that the task definition specify a value for"
                        + " executionRoleArn.");
            }
            if (!orEmpty(container.getSecrets()).isEmpty()) {
                throw refused("When you are specifying container secrets, you must also specify a value for"
                        + " 'executionRoleArn'.");
            }
        }
    }

    private static void requireValid(String name, String member) {
        if (name != null && !NAME.matcher(name).matches()) {
            throw refused(member + " contains invalid characters.");
        }
    }

    private static boolean hasEntries(Map<String, Object> members, String key) {
        return !list(members, key).isEmpty();
    }

    private static Collection<?> list(Map<String, Object> members, String key) {
        return member(members, key) instanceof Collection<?> values ? values : List.of();
    }

    private static Object member(Map<String, Object> members, String key) {
        return members == null ? null : members.get(key);
    }

    private static <T> List<T> orEmpty(List<T> values) {
        return values == null ? List.of() : values;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static AwsException refused(String message) {
        return new AwsException("ClientException", message, 400);
    }
}
