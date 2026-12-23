package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.ecs.model.Attribute;
import io.floci.aws.services.ecs.model.RegisterContainerInstanceRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Which EC2 instances join an ECS cluster, when, and what their agent registers. */
class EcsInstanceAgentTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "eu-west-1";
    private static final String CLOUD_CONFIG = """
            #cloud-config
            runcmd:
            - echo ECS_CLUSTER=blue >> /etc/ecs/ecs.config
            """;

    private final EcsService ecs = mock(EcsService.class);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private EcsInstanceAgent agent;

    @BeforeEach
    void startAgent() {
        agent = new EcsInstanceAgent(ecs, ec2, new Ec2InstanceTypeCatalog(), config);
    }

    private static Instance instance(String userData) {
        Instance instance = new Instance();
        instance.setInstanceId("i-0123456789abcdef0");
        instance.setOwnerId(ACCOUNT);
        instance.setRegion(REGION);
        instance.setImageId("ami-ecs");
        instance.setInstanceType("m5.large");
        instance.setVpcId("vpc-1");
        instance.setSubnetId("subnet-1");
        instance.setPlacement(new Placement("eu-west-1b"));
        instance.setState(InstanceState.pending());
        instance.setUserData(userData);
        return instance;
    }

    private RegisterContainerInstanceRequest registrationOf(Instance instance) {
        ArgumentCaptor<RegisterContainerInstanceRequest> registration =
                ArgumentCaptor.forClass(RegisterContainerInstanceRequest.class);
        verify(ecs).connectInstance(eq(instance), registration.capture());
        return registration.getValue();
    }

    @Test
    void anInstanceInAContainerRegistersOnceItsNetworkIsReady() {
        Instance instance = instance(CLOUD_CONFIG + "- echo 'ECS_INSTANCE_ATTRIBUTES={\"stack\":\"blue\"}' >> /etc/ecs/ecs.config\n");
        agent.onInstanceLaunched(ACCOUNT, REGION, instance);
        verifyNoInteractions(ecs);

        instance.setDockerContainerId("guest");
        agent.instanceNetworkReady(instance, "10.0.0.2");

        RegisterContainerInstanceRequest registration = registrationOf(instance);
        assertEquals("blue", registration.getCluster());
        assertEquals(Optional.of("i-0123456789abcdef0"),
                EcsService.identityDocumentInstanceId(registration.getInstanceIdentityDocument()));
        Map<String, Object> identity = EcsService.parseInstanceIdentityDocument(registration.getInstanceIdentityDocument());
        assertEquals(List.of("eu-west-1b", "m5.large", REGION, ACCOUNT), List.of(identity.get("availabilityZone"),
                identity.get("instanceType"), identity.get("region"), identity.get("accountId")));
        assertEquals(Set.of(new Attribute("stack", "blue", null, null), new Attribute("ecs.os-type", "linux", null, null),
                        new Attribute("ecs.cpu-architecture", "x86_64", null, null),
                        new Attribute("ecs.ami-id", "ami-ecs", null, null), new Attribute("ecs.vpc-id", "vpc-1", null, null),
                        new Attribute("ecs.subnet-id", "subnet-1", null, null)),
                new HashSet<>(registration.getAttributes()));
        assertEquals(List.of(Map.of("name", "CPU", "type", "INTEGER", "integerValue", 2048),
                        Map.of("name", "MEMORY", "type", "INTEGER", "integerValue", 8192)),
                registration.getTotalResources().subList(0, 2));
    }

    @Test
    void anInstanceWithoutAContainerRegistersAtItsLaunch() {
        when(config.services().ec2().mock()).thenReturn(true);
        Instance mocked = instance(CLOUD_CONFIG);

        agent.onInstanceLaunched(ACCOUNT, REGION, mocked);

        assertEquals("blue", registrationOf(mocked).getCluster());
        verify(ec2, never()).provideGuestFile(any(), any(), any());
    }

    @Test
    void aRunningInstanceWithoutDockerRegistersAtItsLaunch() {
        Instance running = instance(CLOUD_CONFIG);
        running.setState(InstanceState.running());

        agent.onInstanceLaunched(ACCOUNT, REGION, running);

        assertEquals("blue", registrationOf(running).getCluster());
    }

    @Test
    void theGuestHasTheAgentsFileUnlessItsOwnScriptWritesIt() {
        Instance cloudConfig = instance(CLOUD_CONFIG);
        agent.instanceNetworkReady(cloudConfig, null);
        verify(ec2).provideGuestFile(cloudConfig, "/etc/ecs/ecs.config", "ECS_CLUSTER=blue\n");

        Instance script = instance("#!/bin/bash\necho ECS_CLUSTER=blue >> /etc/ecs/ecs.config\n");
        agent.instanceNetworkReady(script, null);
        verify(ec2).provideGuestFile(script, "/etc/ecs/ecs.config", "");
    }

    @Test
    void anInstanceThatNamesNoClusterStaysOutOfEcs() {
        Instance instance = instance("#!/bin/bash\nyum install -y httpd\n");

        agent.instanceNetworkReady(instance, null);

        verifyNoInteractions(ecs, ec2);
    }

    @Test
    void theAgentGoesWithItsInstance() {
        Instance instance = instance(CLOUD_CONFIG);

        agent.instanceNetworkGone(instance);
        verify(ecs).disconnectInstance(instance, false);

        agent.onInstanceTerminating(ACCOUNT, REGION, instance);
        verify(ecs).disconnectInstance(instance, true);
    }
}
