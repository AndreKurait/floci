package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ecs.model.AwsVpcConfiguration;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkConfiguration;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.UpdateServiceRequest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What CreateService and UpdateService refuse of a request before anything of it is stored, in Amazon ECS's words.
 * What a service has stored already is not checked again: an update is held to the members it changes. One that names
 * every member each time, as a stack's does, may repeat what the service took before a rule was there.
 */
final class ServiceRules {

    private static final int MAX_STRATEGIES = 5;
    private static final int MAX_CONSTRAINTS = 10;
    private static final int MAX_SUBNETS = 16;
    private static final int MAX_ROLLING_BAKE_MINUTES = 1440;
    private static final String CODE_DEPLOY = "CODE_DEPLOY";
    private static final String ROLLING = "ROLLING";
    private static final Set<String> STRATEGIES = Set.of(ROLLING, "BLUE_GREEN", "LINEAR", "CANARY");
    /** The Linux versions AWS has published; a Windows task has {@link #WINDOWS_PLATFORM} alone. */
    private static final Set<String> LINUX_PLATFORMS = Set.of("1.0.0", "1.1.0", "1.2.0", "1.3.0", "1.4.0");
    private static final String WINDOWS_PLATFORM = "1.0.0";

    private ServiceRules() {
    }

    static void checkCreate(CreateServiceRequest request, TaskDefinition definition) {
        if (request.getDesiredCount() < 0) {
            throw invalid("DesiredCount can not be lesser than 0");
        }
        if (request.getLaunchType() != null && !orEmpty(request.getCapacityProviderStrategy()).isEmpty()) {
            throw invalid("Specifying both a launch type and capacity provider strategy is not supported. Remove one"
                    + " and try again.");
        }
        LaunchType launchType = request.getLaunchType();
        checkController(request.getDeploymentConfiguration(), request.getDeploymentControllerType());
        checkLaunchType(launchType, definition);
        if (launchType == LaunchType.FARGATE && EcsService.SCHEDULING_DAEMON.equals(request.getSchedulingStrategy())) {
            throw invalid("The daemon scheduling strategy does not support the FARGATE launch type. Change the launch"
                    + " type and try again");
        }
        checkPlacement(request.getUnparsed(), 0, launchType);
        if (launchType == LaunchType.EC2 && !isBlank(request.getPlatformVersion())) {
            throw invalid("The platform version must be null when specifying an EC2 launch type.");
        }
        checkPlatform(request.getPlatformVersion(), launchType, definition);
        checkNetwork(request.getNetworkConfiguration(), launchType, definition);
        checkDeployment(request.getDeploymentConfiguration(), null);
        checkGracePeriod(request.getHealthCheckGracePeriodSeconds());
        orEmpty(request.getLoadBalancers()).forEach(entry -> checkLoadBalancer(entry, launchType, definition));
        orEmpty(request.getServiceRegistries()).forEach(entry -> checkRegistry(entry, definition));
    }

    /**
     * @param definition the definition {@code request} names, or {@code held} when it names none
     * @param held       the definition {@code service} runs, null when it has none
     */
    static void checkUpdate(UpdateServiceRequest request, EcsServiceModel service, TaskDefinition definition,
                            TaskDefinition held) {
        Integer desiredCount = request.getDesiredCount();
        if (desiredCount != null && desiredCount < 0 && desiredCount != service.getDesiredCount()) {
            throw invalid("Task count can not be lesser than 0");
        }
        if (CODE_DEPLOY.equals(service.getDeploymentController())) {
            checkCodeDeploy(request, service, definition);
        }
        if (service.getTaskDefinition() == null && request.getTaskDefinition() != null) {
            throw invalid("Unable to update task definition on services with an EXTERNAL deployment controller. Create"
                    + " a new task set.");
        }
        // A service placed by a capacity provider strategy has no launch type of its own.
        LaunchType heldType = orEmpty(service.getCapacityProviderStrategy()).isEmpty() ? service.getLaunchType() : null;
        LaunchType launchType = orEmpty(request.getCapacityProviderStrategy()).isEmpty() ? heldType : null;
        checkController(changed(request.getDeploymentConfiguration(), service.getDeploymentConfiguration()),
                service.getDeploymentController());
        if (request.getTaskDefinition() != null) {
            unlessKept(true, () -> checkLaunchType(launchType, definition), () -> checkLaunchType(heldType, held));
        }
        checkPlacement(changed(request.getUnparsed(), service.getUnparsed()), 0, launchType);
        unlessKept(Objects.equals(request.getPlatformVersion(), service.getPlatformVersion()),
                () -> checkPlatform(request.getPlatformVersion(), launchType, definition),
                () -> checkPlatform(service.getPlatformVersion(), heldType, held));
        if (request.getNetworkConfiguration() != null) {
            unlessKept(!EcsService.networkConfigurationChanged(service.getNetworkConfiguration(),
                            request.getNetworkConfiguration()),
                    () -> checkNetwork(request.getNetworkConfiguration(), launchType, definition),
                    () -> checkNetwork(service.getNetworkConfiguration(), heldType, held));
        }
        checkDeployment(request.getDeploymentConfiguration(), service.getDeploymentConfiguration());
        if (!Objects.equals(request.getHealthCheckGracePeriodSeconds(), service.getHealthCheckGracePeriodSeconds())) {
            checkGracePeriod(request.getHealthCheckGracePeriodSeconds());
        }
        List<String> balancers = EcsService.loadBalancerKeys(service.getLoadBalancers());
        for (EcsLoadBalancer entry : orEmpty(request.getLoadBalancers())) {
            unlessKept(balancers.contains(EcsService.loadBalancerKey(entry)),
                    () -> checkLoadBalancer(entry, launchType, definition),
                    () -> checkLoadBalancer(entry, heldType, held));
        }
        for (Map<String, Object> entry : orEmpty(request.getServiceRegistries())) {
            unlessKept(orEmpty(service.getServiceRegistries()).contains(entry),
                    () -> checkRegistry(entry, definition), () -> checkRegistry(entry, held));
        }
    }

    /**
     * Refuses what {@code asked} does, unless the request repeats the member the service has ({@code kept}) and
     * {@code stored}, the same rule for the service as it is, refuses that in the same words.
     */
    private static void unlessKept(boolean kept, Runnable asked, Runnable stored) {
        try {
            asked.run();
        } catch (AwsException refused) {
            if (!kept || !refused.getMessage().equals(refusalOf(stored))) {
                throw refused;
            }
        }
    }

    private static String refusalOf(Runnable rule) {
        try {
            rule.run();
            return null;
        } catch (AwsException refused) {
            return refused.getMessage();
        }
    }

    /** Those of the members {@code asked} that are not in {@code held} as they are. */
    private static Map<String, Object> changed(Map<String, Object> asked, Map<String, Object> held) {
        Map<String, Object> changed = new LinkedHashMap<>(asked == null ? Map.of() : asked);
        if (held != null) {
            changed.entrySet().removeAll(held.entrySet());
        }
        return changed;
    }

    /** CodeDeploy alone changes what such a service runs; a request may repeat what the service has. */
    private static void checkCodeDeploy(UpdateServiceRequest request, EcsServiceModel service,
                                        TaskDefinition definition) {
        if (request.getTaskDefinition() != null && definition != null
                && !Objects.equals(definition.getTaskDefinitionArn(), service.getTaskDefinition())) {
            throw invalid("Unable to update task definition on services with a CODE_DEPLOY deployment controller. Use"
                    + " AWS CodeDeploy to trigger a new deployment.");
        }
        if (request.getNetworkConfiguration() != null && EcsService.networkConfigurationChanged(
                service.getNetworkConfiguration(), request.getNetworkConfiguration())) {
            throw invalid("Unable to update network parameters on services with a CODE_DEPLOY deployment controller."
                    + " Use AWS CodeDeploy to trigger a new deployment.");
        }
    }

    /** What only a rolling update of Amazon ECS's own does. */
    private static void checkController(Map<String, Object> deployment, String controller) {
        if (deployment == null || controller == null || EcsService.DEFAULT_DEPLOYMENT_CONTROLLER.equals(controller)) {
            return;
        }
        if (isEnabled(deployment.get("deploymentCircuitBreaker"))) {
            throw invalid("Deployment circuit breaker feature is only supported with ECS (rolling update) deployment"
                    + " controller. Update to ECS deployment controller and try again.");
        }
        if (isEnabled(deployment.get("alarms"))) {
            throw invalid("Alarm based rollback feature is only supported with ECS deployment controller. Update to"
                    + " ECS deployment controller and try again.");
        }
    }

    private static boolean isEnabled(Object setting) {
        return setting instanceof Map<?, ?> values && Boolean.parseBoolean(String.valueOf(values.get("enable")));
    }

    /**
     * A definition registered for other launch types alone is not for Fargate. One that names none is launched there,
     * where Amazon ECS asks whether it could have named Fargate.
     */
    static void checkLaunchType(LaunchType launchType, TaskDefinition definition) {
        if (launchType == LaunchType.FARGATE && definition != null && !definition.isFargateCompatible()
                && !orEmpty(definition.getRequiresCompatibilities()).isEmpty()) {
            throw invalid("Task definition does not support launch_type " + launchType + ".");
        }
    }

    /** @param declared how many constraints the task definition adds to the request's */
    static void checkPlacement(Map<String, Object> members, int declared, LaunchType launchType) {
        List<?> strategies = entries(members, "placementStrategy");
        List<?> constraints = entries(members, "placementConstraints");
        if (launchType == LaunchType.FARGATE && !strategies.isEmpty()) {
            throw invalid("Placement strategies are not supported with FARGATE launch type.");
        }
        if (launchType == LaunchType.FARGATE && !constraints.isEmpty()) {
            throw invalid("Placement constraints are not supported with FARGATE launch type.");
        }
        if (strategies.size() > MAX_STRATEGIES) {
            throw invalid("Maximum number of strategies is " + MAX_STRATEGIES + ".");
        }
        if (!constraints.isEmpty() && declared + constraints.size() > MAX_CONSTRAINTS) {
            throw invalid("Maximum number of constraints is " + MAX_CONSTRAINTS + ".");
        }
        for (Object entry : strategies) {
            if (entry instanceof Map<?, ?> strategy && "binpack".equals(strategy.get("type"))
                    && strategy.get("field") instanceof String field
                    && !"cpu".equalsIgnoreCase(field) && !"memory".equalsIgnoreCase(field)) {
                throw invalid("binpack field '" + field + "' is invalid.");
            }
        }
    }

    static void checkPlatform(String version, LaunchType launchType, TaskDefinition definition) {
        if (launchType != LaunchType.FARGATE || isBlank(version)
                || EcsService.PLATFORM_VERSION_LATEST.equalsIgnoreCase(version)) {
            return;
        }
        boolean linux = EcsService.DEFAULT_PLATFORM_FAMILY.equals(EcsService.platformFamilyOf(definition));
        if (linux ? !LINUX_PLATFORMS.contains(version) : !WINDOWS_PLATFORM.equals(version)) {
            throw new AwsException("PlatformUnknownException", "The specified platform does not exist.", 400);
        }
    }

    static void checkNetwork(NetworkConfiguration network, LaunchType launchType, TaskDefinition definition) {
        AwsVpcConfiguration vpc = network == null ? null : network.getAwsvpcConfiguration();
        if (definition != null && definition.getNetworkMode() != NetworkMode.awsvpc) {
            if (vpc != null) {
                throw invalid("Network Configuration is not valid for the given networkMode of this task definition.");
            }
            return;
        }
        if (vpc == null && definition == null) {
            return;
        }
        if (vpc == null) {
            throw invalid("Network Configuration must be provided when networkMode 'awsvpc' is specified.");
        }
        if (orEmpty(vpc.getSubnets()).isEmpty()) {
            throw invalid("subnets can not be empty.");
        }
        if (vpc.getSubnets().stream().anyMatch(Objects::isNull)) {
            throw invalid("subnets can not be null or have null elements.");
        }
        if (vpc.getSubnets().size() > MAX_SUBNETS) {
            throw invalid("subnets can have at most " + MAX_SUBNETS + " items.");
        }
        if (orEmpty(vpc.getSecurityGroups()).stream().anyMatch(Objects::isNull)) {
            throw invalid("security group cannot be blank.");
        }
        if (launchType == LaunchType.EC2 && "ENABLED".equals(vpc.getAssignPublicIp())) {
            throw invalid("Assign public IP is not supported for this launch type.");
        }
    }

    /** @param held the configuration the service has, whose values an update may repeat; null for a new service */
    private static void checkDeployment(Map<String, Object> deployment, Map<String, Object> held) {
        if (deployment == null) {
            return;
        }
        Map<String, Object> changed = changed(deployment, held);
        Integer maximum = number(deployment.get("maximumPercent"));
        Integer minimum = number(deployment.get("minimumHealthyPercent"));
        boolean newMaximum = changed.containsKey("maximumPercent");
        boolean newMinimum = changed.containsKey("minimumHealthyPercent");
        if (newMaximum && maximum != null && maximum < 100) {
            throw invalid("maximumPercent must be at least 100");
        }
        if (newMinimum && minimum != null && minimum < 0) {
            throw invalid("minimumHealthyPercent must be at least 0");
        }
        if (newMinimum && minimum != null && minimum > 100) {
            throw invalid("minimumHealthyPercent must be at most 100");
        }
        if ((newMaximum || newMinimum) && maximum != null && minimum != null && maximum == 100 && minimum == 100) {
            throw invalid("Both maximumPercent and minimumHealthyPercent cannot be 100 as this will block"
                    + " deployments.");
        }
        Object strategy = deployment.get("strategy");
        boolean newStrategy = changed.containsKey("strategy");
        if (newStrategy && strategy != null && !STRATEGIES.contains(strategy.toString())) {
            throw invalid("Invalid deployment configuration strategy.");
        }
        Integer bake = number(deployment.get("bakeTimeInMinutes"));
        if ((newStrategy || changed.containsKey("bakeTimeInMinutes")) && ROLLING.equals(strategy) && bake != null
                && (bake < 0 || bake > MAX_ROLLING_BAKE_MINUTES)) {
            throw invalid("The bake time must be between 0 and " + MAX_ROLLING_BAKE_MINUTES
                    + " for ROLLING deployment strategy.");
        }
    }

    private static void checkGracePeriod(Integer seconds) {
        if (seconds != null && seconds < 0) {
            throw invalid("healthCheckGracePeriod must be at least 0");
        }
    }

    /** The container and port a load balancer sends to are the definition's. */
    private static void checkLoadBalancer(EcsLoadBalancer loadBalancer, LaunchType launchType,
                                          TaskDefinition definition) {
        boolean classic = !isBlank(loadBalancer.getLoadBalancerName());
        if (classic && !isBlank(loadBalancer.getTargetGroupArn())) {
            throw new AwsException("ClientException", "loadBalancerName and targetGroupArn cannot both be"
                    + " specified. You must specify either a loadBalancerName or a targetGroupArn in all"
                    + " loadBalancer entries", 400);
        }
        if (classic && launchType == LaunchType.FARGATE) {
            throw invalid("Classic Load Balancers are not supported with Fargate.");
        }
        if (definition == null || loadBalancer.getContainerName() == null) {
            return;
        }
        ContainerDefinition container = containerOf(definition, loadBalancer.getContainerName());
        if (container == null) {
            throw invalid("The container " + loadBalancer.getContainerName()
                    + " does not exist in the task definition.");
        }
        if (loadBalancer.getContainerPort() != null && !hasPort(container, loadBalancer.getContainerPort())) {
            throw invalid("The container " + container.getName() + " did not have a container port "
                    + loadBalancer.getContainerPort() + " defined.");
        }
    }

    /** A task without an address of its own registers a container's host port, so a registry names that container. */
    private static void checkRegistry(Map<String, Object> registry, TaskDefinition definition) {
        if (definition == null) {
            return;
        }
        NetworkMode mode = definition.getNetworkMode();
        if (mode == NetworkMode.none) {
            throw invalid("The task definition must specify either 'awsvpc', 'host', or 'bridge' for networkMode"
                    + " when a value is specified for serviceRegistries. ");
        }
        if (mode == NetworkMode.awsvpc) {
            return;
        }
        String arn = String.valueOf(registry.get("registryArn"));
        if (registry.get("port") != null) {
            throw invalid("When specifying 'host' or 'bridge' for networkMode, you can’t specify a value for"
                    + " 'port'. Instead, specify values for 'containerName' and 'containerPort' from the task"
                    + " definition.  Registry: " + arn);
        }
        Integer port = number(registry.get("containerPort"));
        if (registry.get("containerName") == null || port == null) {
            throw invalid("When specifying 'host' or 'bridge' for networkMode, values for 'containerName' and"
                    + " 'containerPort' must be specified from the task definition. Registry: " + arn);
        }
        String name = registry.get("containerName").toString();
        ContainerDefinition container = containerOf(definition, name);
        if (container == null) {
            throw invalid("The container " + name + " is not valid. The value for 'containerName' must already be"
                    + " specified in the task definition. Registry: " + arn);
        }
        if (!hasPort(container, port)) {
            throw invalid("The container " + name + " with port " + port + " is not valid. The value specified for"
                    + " 'containerPort' must already be specified in the task definition. Registry: " + arn);
        }
    }

    private static ContainerDefinition containerOf(TaskDefinition definition, String name) {
        return orEmpty(definition.getContainerDefinitions()).stream()
                .filter(container -> name.equals(container.getName())).findFirst().orElse(null);
    }

    private static boolean hasPort(ContainerDefinition container, int port) {
        return orEmpty(container.getPortMappings()).stream()
                .anyMatch(mapping -> mapping.containerPort() == port || inRange(mapping.containerPortRange(), port));
    }

    private static boolean inRange(String range, int port) {
        if (range == null) {
            return false;
        }
        String[] ends = range.split("-", 2);
        Integer first = number(ends[0]);
        Integer last = number(ends[ends.length - 1]);
        return first != null && last != null && port >= first && port <= last;
    }

    /** {@code value} as a stack or a request gives it, a number or its text; null for anything else. */
    private static Integer number(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return value instanceof String text ? Integer.valueOf(text.strip()) : null;
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    static List<?> entries(Map<String, Object> members, String name) {
        return members != null && members.get(name) instanceof List<?> values ? values : List.of();
    }

    private static <T> List<T> orEmpty(List<T> values) {
        return values == null ? List.of() : values;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    static AwsException invalid(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }
}
