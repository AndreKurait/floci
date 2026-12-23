package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.UserDataPipeline;
import io.floci.aws.services.ec2.Ec2InstanceLaunchListener;
import io.floci.aws.services.ec2.Ec2InstanceNetworkListener;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ecs.model.Attribute;
import io.floci.aws.services.ecs.model.RegisterContainerInstanceRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Stands for the ECS agent of every EC2 instance whose user data names a cluster in {@code ECS_CLUSTER}
 * ({@link EcsAgentConfig}): the instance registers as a container instance once it runs, its agent is disconnected while
 * it is stopped, and it is deregistered when it is terminated.
 */
@ApplicationScoped
public class EcsInstanceAgent implements Ec2InstanceLaunchListener, Ec2InstanceNetworkListener {

    /** What the agent keeps for the host: SSH, Docker and itself. */
    private static final List<String> RESERVED_PORTS = List.of("22", "2375", "2376", "51678", "51679");

    private final EcsService ecs;
    private final Ec2Service ec2;
    private final Ec2InstanceTypeCatalog instanceTypes;
    private final EmulatorConfig config;

    @Inject
    public EcsInstanceAgent(EcsService ecs, Ec2Service ec2, Ec2InstanceTypeCatalog instanceTypes,
                            EmulatorConfig config) {
        this.ecs = ecs;
        this.ec2 = ec2;
        this.instanceTypes = instanceTypes;
        this.config = config;
    }

    /** An instance in a container registers when its network is ready; the others have none to wait for. */
    @Override
    public void onInstanceLaunched(String accountId, String region, Instance instance) {
        boolean runs = instance.getState() != null
                && InstanceState.running().getName().equals(instance.getState().getName());
        if (config.services().ec2().mock() || runs && instance.getDockerContainerId() == null) {
            connect(instance, EcsAgentConfig.of(instance.getUserData()));
        }
    }

    @Override
    public void instanceNetworkReady(Instance instance, String flociHost) {
        EcsAgentConfig agent = EcsAgentConfig.of(instance.getUserData());
        if (agent.cluster().isEmpty()) {
            return;
        }
        // The ECS-optimized AMI brings the file empty, and user data appends to it. Floci runs the shell scripts of
        // user data itself; what other parts of it would have written comes from here.
        boolean scriptWritesIt = UserDataPipeline.extractShellScripts(instance.getUserData()).stream()
                .anyMatch(script -> EcsAgentConfig.of(script).cluster().isPresent());
        ec2.provideGuestFile(instance, EcsAgentConfig.FILE, scriptWritesIt ? "" : agent.text());
        connect(instance, agent);
    }

    @Override
    public void instanceNetworkGone(Instance instance) {
        asOwner(instance, () -> ecs.disconnectInstance(instance, false));
    }

    @Override
    public void onInstanceTerminating(String accountId, String region, Instance instance) {
        asOwner(instance, () -> ecs.disconnectInstance(instance, true));
    }

    private void connect(Instance instance, EcsAgentConfig agent) {
        agent.cluster().ifPresent(cluster -> {
            RegisterContainerInstanceRequest registration = new RegisterContainerInstanceRequest();
            registration.setCluster(cluster);
            registration.setInstanceIdentityDocument(Ec2MetadataServer.instanceIdentityDocument(instance,
                    instance.getOwnerId(), instance.getRegion() + "a"));
            registration.setTotalResources(resources(instance));
            registration.setAttributes(attributes(instance, agent));
            asOwner(instance, () -> ecs.connectInstance(instance, registration));
        });
    }

    private List<Map<String, Object>> resources(Instance instance) {
        List<Map<String, Object>> resources = new ArrayList<>();
        instanceTypes.find(instance.getInstanceType()).ifPresent(type -> {
            resources.add(Map.of("name", "CPU", "type", "INTEGER", "integerValue", type.vcpu * 1024));
            resources.add(Map.of("name", "MEMORY", "type", "INTEGER", "integerValue", type.memoryMib));
        });
        resources.add(Map.of("name", "PORTS", "type", "STRINGSET", "stringSetValue", RESERVED_PORTS));
        resources.add(Map.of("name", "PORTS_UDP", "type", "STRINGSET", "stringSetValue", List.of()));
        return resources;
    }

    private static List<Attribute> attributes(Instance instance, EcsAgentConfig agent) {
        List<Attribute> attributes = new ArrayList<>(agent.attributes());
        attributes.add(new Attribute("ecs.os-type", "linux", null, null));
        attributes.add(new Attribute("ecs.cpu-architecture",
                instance.getArchitecture() == null ? "x86_64" : instance.getArchitecture(), null, null));
        attributes.add(new Attribute("ecs.ami-id", instance.getImageId(), null, null));
        if (instance.getVpcId() != null) {
            attributes.add(new Attribute("ecs.vpc-id", instance.getVpcId(), null, null));
            attributes.add(new Attribute("ecs.subnet-id", instance.getSubnetId(), null, null));
        }
        return attributes;
    }

    private static void asOwner(Instance instance, Runnable action) {
        RequestScopes.runAs(instance.getOwnerId(), instance.getRegion(), action);
    }
}
