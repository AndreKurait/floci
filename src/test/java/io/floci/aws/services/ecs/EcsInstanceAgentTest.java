package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.ecs.model.Attribute;
import io.floci.aws.services.ecs.model.RegisterContainerInstanceRequest;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.InstanceProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
    private final IamService iam = mock(IamService.class);
    private final ServiceRoleAuthorizer roles = mock(ServiceRoleAuthorizer.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private EcsInstanceAgent agent;

    @BeforeEach
    void startAgent() {
        agent = new EcsInstanceAgent(ecs, ec2, new Ec2InstanceTypeCatalog(), iam, roles, config);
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
        verify(ecs).connectInstance(eq(instance), registration.capture(), any());
        return registration.getValue();
    }

    /** The agent of the ECS-optimized AMI starts after the user data, which sets up what its tasks mount. */
    @Test
    void anInstanceInAContainerRegistersOnceItHasBooted() {
        Instance instance = instance(CLOUD_CONFIG + "- echo 'ECS_INSTANCE_ATTRIBUTES={\"stack\":\"blue\"}' >> /etc/ecs/ecs.config\n");
        agent.onInstanceLaunched(ACCOUNT, REGION, instance);
        verifyNoInteractions(ecs);

        instance.setDockerContainerId("guest");
        when(ec2.isLaunching(instance)).thenReturn(true);
        agent.instanceNetworkReady(instance, "10.0.0.2");
        verifyNoInteractions(ecs);
        agent.onInstanceBooted(ACCOUNT, REGION, instance);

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

    /** Its author needs iam:PassRole for the profile of the instance, and would not have been asked about this one. */
    @Test
    void userDataCannotGiveTheTasksAnotherInstanceProfile() {
        Instance instance = instance(CLOUD_CONFIG + "- echo 'ECS_INSTANCE_ATTRIBUTES={\"stack\":\"blue\","
                + "\"floci.iam-instance-profile\":\"arn:aws:iam::" + ACCOUNT + ":instance-profile/admin\"}'"
                + " >> /etc/ecs/ecs.config\n");

        agent.instanceNetworkReady(instance, null);

        List<String> names = registrationOf(instance).getAttributes().stream().map(Attribute::name).toList();
        assertTrue(names.contains("stack"), names.toString());
        assertFalse(names.contains(EcsService.IAM_INSTANCE_PROFILE_ATTRIBUTE), names.toString());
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
    void anInstanceThatStartsAgainConnectsAtOnce() {
        Instance started = instance(CLOUD_CONFIG);

        agent.instanceNetworkReady(started, null);

        assertEquals("blue", registrationOf(started).getCluster());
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
        agent.onInstanceBooted(ACCOUNT, REGION, instance);

        verifyNoInteractions(ecs, ec2);
    }

    /** The agent has no rights but those of the instance's role. */
    @Test
    void theRoleOfTheInstanceDecidesWhetherItMayJoin() {
        String clusterArn = "arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":cluster/blue";
        String profileArn = "arn:aws:iam::" + ACCOUNT + ":instance-profile/hosts";
        Instance instance = instance(CLOUD_CONFIG);
        agent.onInstanceBooted(ACCOUNT, REGION, instance);
        ArgumentCaptor<Function<String, Optional<String>>> refusal = ArgumentCaptor.captor();
        verify(ecs).connectInstance(eq(instance), any(), refusal.capture());
        assertEquals(Optional.empty(), refusal.getValue().apply(clusterArn), "IAM is not enforced");

        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        assertEquals(Optional.of("The instance has no instance profile with a role."), refusal.getValue().apply(clusterArn));

        InstanceProfile profile = new InstanceProfile("AIPA1", "hosts", "/", profileArn);
        profile.setRoleNames(List.of("host"));
        instance.setIamInstanceProfileId("AIPA1");
        IamRole role = new IamRole();
        role.setArn("arn:aws:iam::" + ACCOUNT + ":role/host");
        instance.setIamInstanceProfileArn(profileArn);
        when(iam.findInstanceProfile(ACCOUNT, "hosts")).thenReturn(Optional.of(profile));
        when(iam.findRole(ACCOUNT, "host")).thenReturn(Optional.of(role));
        when(roles.refusal(role.getArn(), ACCOUNT, "ec2.amazonaws.com",
                "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":instance/i-0123456789abcdef0",
                List.of(new ServiceRoleAuthorizer.Permission("ecs:RegisterContainerInstance", clusterArn))))
                .thenReturn(Optional.of("not authorized"));
        assertEquals(Optional.of("not authorized"), refusal.getValue().apply(clusterArn));

        // Another profile has the name now; the instance's own is gone.
        instance.setIamInstanceProfileId("AIPA0");
        assertEquals(Optional.of("The instance has no instance profile with a role."), refusal.getValue().apply(clusterArn));
    }

    @Test
    void theAgentGoesWithItsInstance() {
        Instance instance = instance(CLOUD_CONFIG);

        agent.instanceNetworkGone(instance);
        verify(ecs).disconnectInstance(instance, false);

        agent.instanceNetworkRestarting(instance);
        verify(ecs, times(2)).disconnectInstance(instance, false);

        agent.onInstanceTerminating(ACCOUNT, REGION, instance);
        verify(ecs).disconnectInstance(instance, true);
    }
}
