package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.BlockStorage;
import io.floci.aws.services.eks.model.CertificateAuthority;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterIdentity;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.ComputeConfig;
import io.floci.aws.services.eks.model.ControlPlaneScalingConfig;
import io.floci.aws.services.eks.model.CreateClusterRequest;
import io.floci.aws.services.eks.model.ElasticLoadBalancing;
import io.floci.aws.services.eks.model.ErrorDetail;
import io.floci.aws.services.eks.model.KubeApiServerConfig;
import io.floci.aws.services.eks.model.KubeApiServerConfig.ServiceNodePortRange;
import io.floci.aws.services.eks.model.KubeControllerManagerConfig;
import io.floci.aws.services.eks.model.KubeSchedulerConfig;
import io.floci.aws.services.eks.model.KubernetesNetworkConfig;
import io.floci.aws.services.eks.model.Logging;
import io.floci.aws.services.eks.model.Nodegroup;
import io.floci.aws.services.eks.model.NodegroupStatus;
import io.floci.aws.services.eks.model.OidcIdentity;
import io.floci.aws.services.eks.model.RemoteNetworkConfig;
import io.floci.aws.services.eks.model.RemoteNetworkConfig.RemoteNetwork;
import io.floci.aws.services.eks.model.ResourcesVpcConfig;
import io.floci.aws.services.eks.model.RollbackConfig;
import io.floci.aws.services.eks.model.StorageConfig;
import io.floci.aws.services.eks.model.Update;
import io.floci.aws.services.eks.model.UpdateClusterConfigRequest;
import io.floci.aws.services.eks.model.UpdateClusterVersionRequest;
import io.floci.aws.services.eks.model.UpdateParam;
import io.floci.aws.services.eks.model.UpgradePolicy;
import io.floci.aws.services.eks.model.ZonalShiftConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The EKS control-plane types in isolation: the physical id (Ref) and Fn::GetAtt keys each
 * publishes, the cluster name flowing into a nodegroup delete, and the already-gone tolerance.
 */
class EksCfnProvisionerTest {

    private final EksService eks = mock(EksService.class);
    private final CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
    private final EksCfnProvisioner provisioner = new EksCfnProvisioner(eks, operationCaller);

    private static final String PROD_ROLE = "{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", ";
    private static final String NODE_ROLE = "arn:aws:iam::000000000000:role/eks-auto-node";
    /** EKS Auto Mode on: both built-in pools with their node role, block storage and load balancing. */
    private static final String AUTO_MODE = "\"ComputeConfig\": {\"Enabled\": true, "
            + "\"NodePools\": [\"general-purpose\", \"system\"], \"NodeRoleArn\": \"" + NODE_ROLE + "\"}, "
            + "\"StorageConfig\": {\"BlockStorage\": {\"Enabled\": true}}, "
            + "\"KubernetesNetworkConfig\": {\"ElasticLoadBalancing\": {\"Enabled\": true}}";

    @Test
    void clusterRefIsItsNameAndItPublishesTheResolvableReadOnlyAttributes() throws Exception {
        Cluster created = activeCluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        created.setEndpoint("https://prod.eks.amazonaws.com");
        created.setCertificateAuthority(new CertificateAuthority("LS0tLS1CRUdJTg=="));
        ClusterIdentity identity = new ClusterIdentity();
        identity.setOidc(new OidcIdentity("https://oidc.eks.us-east-1.amazonaws.com/id/ABC"));
        created.setIdentity(identity);
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(created);
        when(eks.stackEndpoint(created)).thenReturn("https://ABC.gr7.us-east-1.eks.amazonaws.com");

        StackResource r = resource("AWS::EKS::Cluster", "Control");
        provisioner.provision(r, props("""
                {"Name": "prod", "RoleArn": "arn:aws:iam::000000000000:role/eks", "Version": "1.31"}
                """), ctx());

        assertEquals("prod", r.getPhysicalId());
        assertEquals(Set.of("Arn", "Endpoint", "CertificateAuthorityData", "OpenIdConnectIssuerUrl",
                        "__FlociEksClusterTagKeys"),
                r.getAttributes().keySet());
        assertEquals("arn:aws:eks:us-east-1:000000000000:cluster/prod", r.getAttributes().get("Arn"));
        // The endpoint the service gives a stack: the endpoint name while every caller is given it.
        assertEquals("https://ABC.gr7.us-east-1.eks.amazonaws.com", r.getAttributes().get("Endpoint"));
        assertEquals("LS0tLS1CRUdJTg==", r.getAttributes().get("CertificateAuthorityData"));
        assertEquals("https://oidc.eks.us-east-1.amazonaws.com/id/ABC",
                r.getAttributes().get("OpenIdConnectIssuerUrl"));
    }

    @Test
    void aTagsOnlyUpdateRollsBackNoClusterConfig() throws Exception {
        // A tags-only update saves no cluster config, so its rollback writes none back over another caller's.
        Cluster created = activeCluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        provisioner.provision(r, props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\"}"),
                ctx());
        created.setTags(new HashMap<>(Map.of("team", "a")));
        created.setLogging(new Logging());
        when(eks.describeCluster("prod")).thenReturn(created);
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"a\"}]}");
        JsonNode after = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"b\"}]}");
        ProvisionContext update = new ProvisionContext(ctx().engine(), "us-east-1", "000000000000", "my-stack",
                "prod", event -> { }, before, PropertyChanges.between("AWS::EKS::Cluster", true, before, after));
        provisioner.provision(r, after, update);
        assertTrue(provisioner.rollbackUpdate(r));
        verify(eks, never()).restoreClusterConfig(any(), any(), any(), any(), any());
    }

    @Test
    void anUpdateOfASettingLeavesTagsGivenOutsideTheStack() throws Exception {
        Cluster created = activeCluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        created.setTags(new HashMap<>(Map.of("team", "outside")));
        when(eks.describeCluster("prod")).thenReturn(created);
        String declared = "{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"a\"}]";
        JsonNode before = props(declared + "}");
        JsonNode after = props(declared + ", \"UpgradePolicy\": {\"SupportType\": \"STANDARD\"}}");
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        r.setPhysicalId("prod");

        provisioner.provision(r, after, update(before, after));

        verify(eks).updateClusterConfig("prod",
                new UpdateClusterConfigRequest(null, null, null, new UpgradePolicy("STANDARD"), null));
        verify(eks, never()).tagResource(any(), any());
        verify(eks, never()).untagResource(any(), any());
    }

    // Catches: a cluster a stack creates recorded with no creator, as the stack's work runs after its request, so its
    // creator gets no access entry; CloudFormation acts for the caller of the stack operation.
    @Test
    void aClusterIsCreatedForTheCallerTheStackOperationActsFor() throws Exception {
        Cluster created = activeCluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(created);
        when(operationCaller.principalArn()).thenReturn("arn:aws:iam::000000000000:role/deployer");

        provisioner.provision(resource("AWS::EKS::Cluster", "Control"),
                props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\"}"), ctx());

        verify(eks).createClusterFor(any(CreateClusterRequest.class), any(),
                eq("arn:aws:iam::000000000000:role/deployer"));
    }

    @Test
    void aDroppedUpgradePolicyReturnsTheClusterToExtendedSupportAndARollbackRestoresIt() throws Exception {
        Cluster created = activeCluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"UpgradePolicy\": {\"SupportType\": \"STANDARD\"}}");
        provisioner.provision(r, before, ctx());
        ArgumentCaptor<CreateClusterRequest> create = ArgumentCaptor.forClass(CreateClusterRequest.class);
        verify(eks).createClusterFor(create.capture(), any(), any());
        assertEquals(new UpgradePolicy("STANDARD"), create.getValue().getUpgradePolicy());

        created.setUpgradePolicy(new UpgradePolicy("STANDARD"));
        when(eks.describeCluster("prod")).thenReturn(created);
        JsonNode after = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\"}");
        ProvisionContext update = new ProvisionContext(ctx().engine(), "us-east-1", "000000000000", "my-stack",
                "prod", event -> { }, before, PropertyChanges.between("AWS::EKS::Cluster", true, before, after));
        provisioner.provision(r, after, update);

        verify(eks).updateClusterConfig("prod",
                new UpdateClusterConfigRequest(null, null, null, new UpgradePolicy("EXTENDED"), null));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(eks).restoreClusterConfig("prod", null, null, null, new UpgradePolicy("STANDARD"));
    }

    @Test
    void aClusterIsCreatedWithItsDeletionProtectionAndAnUpdateTurnsItOffUntilItRollsBack() throws Exception {
        // Catches: a protection the template turns off that stays on, and one a rolled back update leaves off.
        Cluster live = activeCluster();
        live.setName("prod");
        live.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(live);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        String role = "{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\"";
        JsonNode on = props(role + ", \"DeletionProtection\": \"true\"}");
        provisioner.provision(r, on, ctx());
        ArgumentCaptor<CreateClusterRequest> create = ArgumentCaptor.forClass(CreateClusterRequest.class);
        verify(eks).createClusterFor(create.capture(), any(), any());
        assertEquals(true, create.getValue().getDeletionProtection());

        live.setDeletionProtection(true);
        when(eks.describeCluster("prod")).thenReturn(live);
        JsonNode dropped = props(role + "}");
        provisioner.provision(r, dropped, update(on, dropped));
        verify(eks, never()).updateClusterConfig(any(), any());

        JsonNode off = props(role + ", \"DeletionProtection\": false}");
        provisioner.provision(r, off, update(on, off));
        verify(eks).updateClusterConfig("prod",
                new UpdateClusterConfigRequest(null, null, null, null, null, null, null, null, false, null, null,
                        null));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(eks).restoreDeletionProtection("prod", true);
        verify(eks, never()).restoreClusterConfig(any(), any(), any(), any(), any());
    }

    @Test
    void aChangedVersionIsSentWithItsForceAndRollbackConfigAndStaysAfterARollback() throws Exception {
        // Catches: a version that never reaches the cluster, one sent for another property's change, a policy sent
        // when the version it allows is not there yet, and a stack rollback that moves the version back.
        Cluster live = activeCluster();
        live.setName("prod");
        live.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        live.setVersion("1.31");
        live.setUpgradePolicy(new UpgradePolicy("EXTENDED"));
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(live);
        when(eks.describeCluster("prod")).thenReturn(live);
        when(eks.updateClusterVersion(any(), any())).thenReturn(versionUpdate("InProgress"));
        when(eks.describeClusterUpdate("prod", "u-1")).thenReturn(versionUpdate("Successful"));
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        JsonNode before = props(PROD_ROLE + "\"Version\": \"1.31\"}");
        provisioner.provision(r, before, ctx());

        JsonNode modifiers = props(PROD_ROLE + "\"Version\": \"1.31\", \"Force\": true, "
                + "\"RollbackConfig\": {\"TimeoutMinutes\": 120}}");
        provisioner.provision(r, modifiers, update(before, modifiers));
        JsonNode dropped = props(PROD_ROLE + "\"Force\": true}");
        provisioner.provision(r, dropped, update(before, dropped));
        verify(eks, never()).updateClusterVersion(any(), any());

        JsonNode up = props(PROD_ROLE + "\"Version\": \"1.32\", "
                + "\"UpgradePolicy\": {\"SupportType\": \"STANDARD\"}}");
        provisioner.provision(r, up, update(before, up));
        InOrder upgrade = inOrder(eks);
        upgrade.verify(eks).updateClusterVersion("prod", new UpdateClusterVersionRequest("1.32", null, null, null));
        upgrade.verify(eks).updateClusterConfig("prod",
                new UpdateClusterConfigRequest(null, null, null, new UpgradePolicy("STANDARD"), null));
        live.setVersion("1.32");
        assertTrue(provisioner.rollbackUpdate(r));
        provisioner.provision(r, up, update(before, up));
        verify(eks, times(1)).updateClusterVersion(any(), any());

        live.setUpgradePolicy(new UpgradePolicy("STANDARD"));
        JsonNode back = props(PROD_ROLE + "\"Version\": \"1.31\", \"Force\": \"true\", "
                + "\"RollbackConfig\": {\"TimeoutMinutes\": \"240\"}, "
                + "\"UpgradePolicy\": {\"SupportType\": \"EXTENDED\"}}");
        provisioner.provision(r, back, update(up, back));
        InOrder rollback = inOrder(eks);
        rollback.verify(eks).updateClusterConfig("prod",
                new UpdateClusterConfigRequest(null, null, null, new UpgradePolicy("EXTENDED"), null));
        rollback.verify(eks).updateClusterVersion("prod",
                new UpdateClusterVersionRequest("1.31", null, true, new RollbackConfig(240)));
    }

    @Test
    void aChangedVersionWaitsForItsUpdateAndFailsWithItsErrors() throws Exception {
        // Catches: a policy sent while the cluster is still UPDATING, which refuses it, and a stack that ends its
        // update on a cluster whose node never came up on the new version.
        Cluster live = activeCluster();
        live.setName("prod");
        live.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        live.setVersion("1.31");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(live);
        when(eks.describeCluster("prod")).thenReturn(live);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        JsonNode before = props(PROD_ROLE + "\"Version\": \"1.31\"}");
        provisioner.provision(r, before, ctx());
        JsonNode up = props(PROD_ROLE
                + "\"Version\": \"1.32\", \"UpgradePolicy\": {\"SupportType\": \"STANDARD\"}}");
        when(eks.updateClusterVersion(any(), any())).thenReturn(versionUpdate("InProgress"));
        when(eks.describeClusterUpdate("prod", "u-1")).thenReturn(versionUpdate("InProgress"),
                versionUpdate("InProgress"), versionUpdate("Successful"));

        provisioner.provision(r, up, update(before, up));

        InOrder waited = inOrder(eks);
        waited.verify(eks).updateClusterVersion(eq("prod"), any());
        waited.verify(eks, times(3)).describeClusterUpdate("prod", "u-1");
        waited.verify(eks).updateClusterConfig(eq("prod"), any());

        when(eks.describeClusterUpdate("prod", "u-1")).thenReturn(versionUpdate("Failed"));
        AwsException failed = assertThrows(AwsException.class, () -> provisioner.provision(r, up, update(before, up)));
        assertEquals("NotStabilized", failed.getErrorCode());
        assertTrue(failed.getMessage().contains("the node did not come up"), failed.getMessage());
        verify(eks, times(1)).updateClusterConfig(any(), any());
    }

    private static Update versionUpdate(String status) {
        return new Update("u-1", status, "VersionUpdate", List.of(new UpdateParam("Version", "1.32")), 0,
                "Failed".equals(status)
                        ? List.of(new ErrorDetail("Unknown", "the node did not come up", List.of("prod"))) : List.of());
    }

    @Test
    void zonalShiftHybridNodeNetworksAndTheControlPlaneTierFollowTheTemplateAndARollback() throws Exception {
        // Catches: a setting the template changes that is not sent, dropped networks that stay, another dropped
        // setting that is reset, and a rollback that leaves the update's values.
        Cluster live = activeCluster();
        live.setName("prod");
        live.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(live);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        String role = "{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\"";
        JsonNode before = props(role + ", \"ZonalShiftConfig\": {\"Enabled\": \"true\"}, \"RemoteNetworkConfig\": "
                + "{\"RemoteNodeNetworks\": [{\"Cidrs\": [\"10.8.0.0/16\"]}]}, "
                + "\"ControlPlaneScalingConfig\": {\"Tier\": \"tier-xl\"}}");
        provisioner.provision(r, before, ctx());
        ArgumentCaptor<CreateClusterRequest> create = ArgumentCaptor.forClass(CreateClusterRequest.class);
        verify(eks).createClusterFor(create.capture(), any(), any());
        RemoteNetworkConfig networks =
                new RemoteNetworkConfig(List.of(new RemoteNetwork(List.of("10.8.0.0/16"))), null);
        assertEquals(new ZonalShiftConfig(true), create.getValue().getZonalShiftConfig());
        assertEquals(networks, create.getValue().getRemoteNetworkConfig());
        assertEquals(new ControlPlaneScalingConfig("tier-xl"), create.getValue().getControlPlaneScalingConfig());

        live.setZonalShiftConfig(new ZonalShiftConfig(true));
        live.setRemoteNetworkConfig(networks);
        when(eks.describeCluster("prod")).thenReturn(live);
        JsonNode dropped = props(role + "}");
        provisioner.provision(r, dropped, update(before, dropped));
        verify(eks).updateClusterConfig("prod", new UpdateClusterConfigRequest(null, null, null, null, null, null,
                null, null, null, null, RemoteNetworkConfig.REMOVED, null));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(eks).restoreRemoteNetworks("prod", networks);
        verify(eks, never()).restoreZonalShift(any(), any());
        verify(eks, never()).restoreControlPlaneScaling(any(), any());

        JsonNode after = props(role + ", \"ZonalShiftConfig\": {\"Enabled\": false}, \"RemoteNetworkConfig\": "
                + "{\"RemoteNodeNetworks\": [{\"Cidrs\": [\"10.8.0.0/16\"]}], \"RemotePodNetworks\": []}, "
                + "\"ControlPlaneScalingConfig\": {\"Tier\": \"tier-2xl\"}}");
        provisioner.provision(r, after, update(before, after));
        verify(eks).updateClusterConfig("prod", new UpdateClusterConfigRequest(null, null, null, null, null, null,
                null, null, null, new ZonalShiftConfig(false), null, new ControlPlaneScalingConfig("tier-2xl")));
        assertTrue(provisioner.rollbackUpdate(r));
        verify(eks).restoreZonalShift("prod", new ZonalShiftConfig(true));
        // The live cluster had no tier stored, so none is what goes back.
        verify(eks).restoreControlPlaneScaling("prod", null);
    }

    @Test
    void theControlPlaneSettingsFollowTheTemplateAndARollback() throws Exception {
        // Catches: a setting the template names that is not sent, a dropped one that is reset, and a rollback that
        // leaves the update's values.
        Cluster live = activeCluster();
        live.setName("prod");
        live.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(live);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        String role = "{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\"";
        JsonNode before = props(role + ", \"KubeApiServerConfig\": {\"EventTtl\": \"10m\", "
                + "\"ServiceNodePortRange\": {\"MinPort\": \"20000\"}}, \"KubeSchedulerConfig\": "
                + "{\"NodeResourcesFit\": {\"ScoringStrategy\": {\"Type\": \"MostAllocated\", \"Resources\": "
                + "[{\"Name\": \"nvidia.com/gpu\", \"Weight\": 10}]}}}, \"KubeControllerManagerConfig\": "
                + "{\"PodGcControllerConfig\": {\"TerminatedPodGcThreshold\": 10000}, "
                + "\"HorizontalPodAutoscalerControllerConfig\": {\"HorizontalPodAutoscalerSyncPeriod\": \"10s\"}}}");
        provisioner.provision(r, before, ctx());
        ArgumentCaptor<CreateClusterRequest> create = ArgumentCaptor.forClass(CreateClusterRequest.class);
        verify(eks).createClusterFor(create.capture(), any(), any());
        KubeSchedulerConfig packing = KubeSchedulerConfig.scoring("MostAllocated",
                List.of(new KubeSchedulerConfig.ResourceWeight("nvidia.com/gpu", 10)));
        KubeControllerManagerConfig faster = KubeControllerManagerConfig.settings("10s", 10000);
        assertEquals(new KubeApiServerConfig("10m", new ServiceNodePortRange(20000, null)),
                create.getValue().getKubeApiServerConfig());
        assertEquals(packing, create.getValue().getKubeSchedulerConfig());
        assertEquals(faster, create.getValue().getKubeControllerManagerConfig());

        KubeApiServerConfig stored = new KubeApiServerConfig("10m", new ServiceNodePortRange(20000, 32767));
        live.setKubeApiServerConfig(stored);
        live.setKubeSchedulerConfig(packing);
        when(eks.describeCluster("prod")).thenReturn(live);
        JsonNode dropped = props(role + "}");
        provisioner.provision(r, dropped, update(before, dropped));
        verify(eks, never()).updateClusterConfig(any(), any());

        JsonNode after = props(role + ", \"KubeApiServerConfig\": {\"EventTtl\": \"30m\"}, "
                + "\"KubeSchedulerConfig\": {\"NodeResourcesFit\": {\"ScoringStrategy\": "
                + "{\"Type\": \"MostAllocated\"}}}}");
        provisioner.provision(r, after, update(before, after));
        // The strategy the template still names is the cluster's own, so only the API server's setting is sent.
        verify(eks).updateClusterConfig("prod", new UpdateClusterConfigRequest(null, null, null, null, null, null,
                null, null, null, null, null, null, new KubeApiServerConfig("30m", null), null, null));
        assertTrue(provisioner.rollbackUpdate(r));
        // The live cluster had no controller manager setting stored, so none is what goes back.
        verify(eks).restoreControlPlaneComponents("prod", stored, packing, null);
    }

    @Test
    void aRollbackRestoresTheSubnetsAndSecurityGroupsTheUpdateChanged() throws Exception {
        Cluster created = activeCluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setSubnetIds(List.of("subnet-a", "subnet-b"));
        vpc.setSecurityGroupIds(List.of("sg-1"));
        vpc.setEndpointPublicAccess(true);
        vpc.setEndpointPrivateAccess(false);
        vpc.setPublicAccessCidrs(List.of("0.0.0.0/0"));
        created.setResourcesVpcConfig(vpc);
        created.setLogging(new Logging());
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-a\", \"subnet-b\"], "
                + "\"SecurityGroupIds\": [\"sg-1\"]}}");
        provisioner.provision(r, before, ctx());
        when(eks.describeCluster("prod")).thenReturn(created);
        JsonNode after = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-b\", \"subnet-c\"], "
                + "\"SecurityGroupIds\": [\"sg-2\"]}}");
        ProvisionContext update = new ProvisionContext(ctx().engine(), "us-east-1", "000000000000", "my-stack",
                "prod", event -> { }, before, PropertyChanges.between("AWS::EKS::Cluster", true, before, after));
        provisioner.provision(r, after, update);

        assertTrue(provisioner.rollbackUpdate(r));
        ArgumentCaptor<ResourcesVpcConfig> restored = ArgumentCaptor.forClass(ResourcesVpcConfig.class);
        verify(eks).restoreClusterConfig(eq("prod"), restored.capture(), any(), any(), any());
        assertEquals(List.of("subnet-a", "subnet-b"), restored.getValue().getSubnetIds());
        assertEquals(List.of("sg-1"), restored.getValue().getSecurityGroupIds());
    }

    /** A cluster with subnets, groups and endpoint access as {@code vpc}, created and ready to be updated. */
    private StackResource clusterWithVpc(ResourcesVpcConfig vpc, JsonNode before) throws Exception {
        Cluster created = activeCluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        created.setResourcesVpcConfig(vpc);
        created.setLogging(new Logging());
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        provisioner.provision(r, before, ctx());
        when(eks.describeCluster("prod")).thenReturn(created);
        return r;
    }

    private static ResourcesVpcConfig openVpc() {
        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setSubnetIds(List.of("subnet-a"));
        vpc.setSecurityGroupIds(List.of("sg-1"));
        vpc.setEndpointPublicAccess(true);
        vpc.setEndpointPrivateAccess(false);
        vpc.setPublicAccessCidrs(List.of("0.0.0.0/0"));
        return vpc;
    }

    /**
     * An IPv6 cluster naming no PublicAccessCidrs holds EKS's default for it, 0.0.0.0/0 and ::/0: a template update
     * changing only its subnets reads that default, so its request names no publicAccessCidrs, which would otherwise
     * replace the stored list with 0.0.0.0/0 alone.
     */
    @Test
    void aListOnlyUpdateOfAnIpv6ClusterKeepsItsDefaultPublicAccessCidrs() throws Exception {
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"KubernetesNetworkConfig\": {\"IpFamily\": \"ipv6\"}, "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-a\"], \"SecurityGroupIds\": [\"sg-1\"]}}");
        ResourcesVpcConfig vpc = openVpc();
        vpc.setPublicAccessCidrs(List.of("0.0.0.0/0", "::/0"));
        StackResource r = clusterWithVpc(vpc, before);
        KubernetesNetworkConfig network = new KubernetesNetworkConfig();
        network.setIpFamily("ipv6");
        eks.describeCluster("prod").setKubernetesNetworkConfig(network);
        JsonNode listsOnly = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"KubernetesNetworkConfig\": {\"IpFamily\": \"ipv6\"}, "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-b\"], \"SecurityGroupIds\": [\"sg-1\"]}}");

        provisioner.provision(r, listsOnly, update(before, listsOnly));

        ArgumentCaptor<UpdateClusterConfigRequest> sent = ArgumentCaptor.forClass(UpdateClusterConfigRequest.class);
        verify(eks).updateClusterConfig(eq("prod"), sent.capture());
        assertEquals(List.of("subnet-b"), sent.getValue().resourcesVpcConfig().getSubnetIds());
        assertNull(sent.getValue().resourcesVpcConfig().getPublicAccessCidrs());
    }

    /**
     * The Endpoint a stack reads follows the cluster's endpoint access: an update turning public access off publishes
     * it again once the update applied, and the update's rollback publishes it again once public access is restored.
     */
    @Test
    void theEndpointFollowsAnUpdateOfPublicAccessAndItsRollback() throws Exception {
        String name = "https://ABC.gr7.us-east-1.eks.amazonaws.com";
        String published = "https://floci.test:6440";
        when(eks.stackEndpoint(any())).thenAnswer(inv -> Boolean.FALSE.equals(
                ((Cluster) inv.getArgument(0)).getResourcesVpcConfig().getEndpointPublicAccess()) ? published : name);
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-a\"], \"SecurityGroupIds\": [\"sg-1\"], "
                + "\"EndpointPublicAccess\": true, \"EndpointPrivateAccess\": true}}");
        ResourcesVpcConfig vpc = openVpc();
        vpc.setEndpointPrivateAccess(true);
        StackResource r = clusterWithVpc(vpc, before);
        Cluster cluster = eks.describeCluster("prod");
        cluster.setEndpoint(published);
        doAnswer(inv -> {
            ResourcesVpcConfig sent = ((UpdateClusterConfigRequest) inv.getArgument(1)).resourcesVpcConfig();
            if (sent != null && sent.getEndpointPublicAccess() != null) {
                vpc.setEndpointPublicAccess(sent.getEndpointPublicAccess());
            }
            return List.of();
        }).when(eks).updateClusterConfig(eq("prod"), any());
        doAnswer(inv -> {
            ResourcesVpcConfig restored = inv.getArgument(1);
            if (restored != null && restored.getEndpointPublicAccess() != null) {
                vpc.setEndpointPublicAccess(restored.getEndpointPublicAccess());
            }
            return null;
        }).when(eks).restoreClusterConfig(eq("prod"), any(), any(), any(), any());
        JsonNode off = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-a\"], \"SecurityGroupIds\": [\"sg-1\"], "
                + "\"EndpointPublicAccess\": false, \"EndpointPrivateAccess\": true}}");

        provisioner.provision(r, off, update(before, off));
        assertEquals(published, r.getAttributes().get("Endpoint"), "public access is off after the update");

        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals(name, r.getAttributes().get("Endpoint"), "public access is restored");
    }

    @Test
    void aListOnlyUpdateNamesNoEndpointMemberAndABothKindsUpdateIsTwoRequests() throws Exception {
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-a\"], \"SecurityGroupIds\": [\"sg-1\"]}}");
        StackResource r = clusterWithVpc(openVpc(), before);
        JsonNode listsOnly = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-b\"], \"SecurityGroupIds\": [\"sg-1\"]}}");
        provisioner.provision(r, listsOnly, update(before, listsOnly));

        ArgumentCaptor<UpdateClusterConfigRequest> sent = ArgumentCaptor.forClass(UpdateClusterConfigRequest.class);
        verify(eks).updateClusterConfig(eq("prod"), sent.capture());
        ResourcesVpcConfig vpc = sent.getValue().resourcesVpcConfig();
        assertEquals(List.of("subnet-b"), vpc.getSubnetIds());
        assertNull(vpc.getEndpointPublicAccess());
        assertNull(vpc.getEndpointPrivateAccess());
        assertNull(vpc.getPublicAccessCidrs());

        clearInvocations(eks);
        JsonNode both = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [\"subnet-b\"], \"SecurityGroupIds\": [\"sg-1\"], "
                + "\"EndpointPrivateAccess\": true}}");
        provisioner.provision(r, both, update(before, both));

        verify(eks, times(2)).updateClusterConfig(eq("prod"), sent.capture());
        List<UpdateClusterConfigRequest> requests = sent.getAllValues().subList(1, 3);
        assertEquals(Boolean.TRUE, requests.get(0).resourcesVpcConfig().getEndpointPrivateAccess());
        assertNull(requests.get(0).resourcesVpcConfig().getSubnetIds());
        assertEquals(List.of("subnet-b"), requests.get(1).resourcesVpcConfig().getSubnetIds());
        assertNull(requests.get(1).resourcesVpcConfig().getEndpointPublicAccess());
    }

    @Test
    void aClusterCreatedWithAutoModeAsksForItsComputeStorageAndLoadBalancing() throws Exception {
        Cluster created = activeCluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(created);

        provisioner.provision(resource("AWS::EKS::Cluster", "Control"), props(PROD_ROLE + AUTO_MODE + "}"), ctx());

        ArgumentCaptor<CreateClusterRequest> create = ArgumentCaptor.forClass(CreateClusterRequest.class);
        verify(eks).createClusterFor(create.capture(), any(), any());
        assertEquals(new ComputeConfig(true, List.of("general-purpose", "system"),
                NODE_ROLE), create.getValue().getComputeConfig());
        assertEquals(new StorageConfig(new BlockStorage(true)), create.getValue().getStorageConfig());
        assertEquals(new ElasticLoadBalancing(true),
                create.getValue().getKubernetesNetworkConfig().getElasticLoadBalancing());
    }

    @Test
    void anUpdateTurningAutoModeOnSendsItsThreeMembersAndARollbackRestoresTheConfigurationBefore() throws Exception {
        Cluster created = activeCluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        created.setKubernetesNetworkConfig(new KubernetesNetworkConfig());
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\"}");
        provisioner.provision(r, before, ctx());
        when(eks.describeCluster("prod")).thenReturn(created);
        JsonNode after = props(PROD_ROLE + AUTO_MODE + "}");
        provisioner.provision(r, after, update(before, after));

        ArgumentCaptor<UpdateClusterConfigRequest> request = ArgumentCaptor.forClass(UpdateClusterConfigRequest.class);
        verify(eks).updateClusterConfig(eq("prod"), request.capture());
        assertEquals(new ComputeConfig(true, List.of("general-purpose", "system"), NODE_ROLE),
                request.getValue().computeConfig());
        assertEquals(new StorageConfig(new BlockStorage(true)), request.getValue().storageConfig());
        assertEquals(new ElasticLoadBalancing(true),
                request.getValue().kubernetesNetworkConfig().getElasticLoadBalancing());
        assertTrue(provisioner.rollbackUpdate(r));
        verify(eks).restoreAutoMode("prod", null, null, null);
    }

    @Test
    void aRollbackTakesBackTheNodeRolesAccessEntryOnlyWhenTheRoleHadNoneBeforeTheUpdate() throws Exception {
        Cluster created = activeCluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(created);
        when(eks.describeCluster("prod")).thenReturn(created);
        JsonNode before = props(PROD_ROLE + "\"Tags\": []}");
        JsonNode after = props(PROD_ROLE + "\"Tags\": [], " + AUTO_MODE + "}");
        for (boolean hadOne : new boolean[]{false, true}) {
            clearInvocations(eks);
            when(eks.hasAccessEntry("prod", NODE_ROLE)).thenReturn(hadOne);
            StackResource r = resource("AWS::EKS::Cluster", "Control");
            provisioner.provision(r, before, ctx());
            provisioner.provision(r, after, update(before, after));
            assertTrue(provisioner.rollbackUpdate(r));

            InOrder order = inOrder(eks);
            order.verify(eks).hasAccessEntry("prod", NODE_ROLE);
            order.verify(eks).updateClusterConfig(eq("prod"), any());
            order.verify(eks).restoreAutoMode("prod", null, null, null);
            order.verify(eks, hadOne ? never() : times(1)).undoAutoModeNodeEntry("prod", NODE_ROLE);
        }
    }

    @Test
    void anUpdateThatOnlyLeavesOutTheNodeRoleChangesNoAutoMode() throws Exception {
        StackResource r = autoModeCluster();
        JsonNode before = props(PROD_ROLE + AUTO_MODE + "}");
        // The same pools in another order, and no node role: the live one is kept.
        JsonNode after = props(PROD_ROLE + AUTO_MODE.replace("[\"general-purpose\", \"system\"], \"NodeRoleArn\": \""
                + NODE_ROLE + "\"", "[\"system\", \"general-purpose\"]") + "}");

        provisioner.provision(r, after, update(before, after));

        verify(eks, never()).updateClusterConfig(any(), any());
    }

    @Test
    void anUpdateChangingTheNodePoolsWithoutTheNodeRoleSendsTheLiveRole() throws Exception {
        StackResource r = autoModeCluster();
        JsonNode before = props(PROD_ROLE + AUTO_MODE + "}");
        JsonNode after = props(PROD_ROLE + AUTO_MODE.replace("[\"general-purpose\", \"system\"], \"NodeRoleArn\": \""
                + NODE_ROLE + "\"", "[\"general-purpose\"]") + "}");

        provisioner.provision(r, after, update(before, after));

        ArgumentCaptor<UpdateClusterConfigRequest> request = ArgumentCaptor.forClass(UpdateClusterConfigRequest.class);
        verify(eks).updateClusterConfig(eq("prod"), request.capture());
        assertEquals(new ComputeConfig(true, List.of("general-purpose"), NODE_ROLE), request.getValue().computeConfig());
    }

    @Test
    void aNetworkChangeOtherThanLoadBalancingLeavesAutoModeTheStackNeverDeclaredAlone() throws Exception {
        // Auto Mode was turned on outside the stack, whose template never declares it.
        StackResource r = autoModeCluster();
        JsonNode before = props(PROD_ROLE + "\"KubernetesNetworkConfig\": {\"IpFamily\": \"ipv6\"}}");
        JsonNode after = props(PROD_ROLE + "\"KubernetesNetworkConfig\": {\"IpFamily\": \"ipv6\", "
                + "\"ServiceIpv6Cidr\": \"fd00::/108\"}}");

        provisioner.provision(r, after, update(before, after));

        verify(eks, never()).updateClusterConfig(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"StorageConfig\": {\"BlockStorage\": {\"Enabled\": true}}",
            "\"KubernetesNetworkConfig\": {\"ElasticLoadBalancing\": {\"Enabled\": true}}"})
    void anUpdateTurningOnOneCapabilityAloneIsRefusedAsUpdateClusterConfigRefusesIt(String capability)
            throws Exception {
        Cluster created = activeCluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        created.setKubernetesNetworkConfig(new KubernetesNetworkConfig());
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        JsonNode before = props("{\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\"}");
        provisioner.provision(r, before, ctx());
        when(eks.describeCluster("prod")).thenReturn(created);
        JsonNode after = props(PROD_ROLE + capability + "}");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(r, after, update(before, after)));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals("For EKS Auto Mode, please ensure that all required configs, including computeConfig, "
                + "kubernetesNetworkConfig, and blockStorage are all either fully enabled or fully disabled.",
                refused.getMessage());
        verify(eks, never()).updateClusterConfig(any(), any());
    }

    /** A cluster the stack created, now running EKS Auto Mode with both built-in pools. */
    private StackResource autoModeCluster() throws Exception {
        Cluster created = activeCluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        provisioner.provision(r, props(PROD_ROLE + AUTO_MODE + "}"), ctx());
        created.setComputeConfig(new ComputeConfig(true, List.of("general-purpose", "system"), NODE_ROLE));
        created.setStorageConfig(new StorageConfig(new BlockStorage(true)));
        KubernetesNetworkConfig network = new KubernetesNetworkConfig();
        network.setElasticLoadBalancing(new ElasticLoadBalancing(true));
        created.setKubernetesNetworkConfig(network);
        when(eks.describeCluster("prod")).thenReturn(created);
        return r;
    }

    @Test
    void anUnrelatedUpdateStoresThePolicyTheTemplateDeclaresForAClusterThatHoldsNone() throws Exception {
        Cluster created = activeCluster();
        created.setName("prod");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(created);
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        String declared = "\"Name\": \"prod\", \"RoleArn\": \"arn:aws:iam::000000000000:role/eks\", "
                + "\"UpgradePolicy\": {\"SupportType\": \"STANDARD\"}, ";
        JsonNode first = props("{" + declared + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"a\"}]}");
        provisioner.provision(r, first, ctx());
        // A cluster created before Floci kept the policy holds none, and reports EXTENDED.
        created.setTags(new HashMap<>(Map.of("team", "a")));
        when(eks.describeCluster("prod")).thenReturn(created);

        JsonNode second = props("{" + declared + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"b\"}]}");
        provisioner.provision(r, second, update(first, second));
        verify(eks).restoreClusterConfig("prod", null, null, null, new UpgradePolicy("STANDARD"));
        verify(eks, never()).updateClusterConfig(any(), any());

        // A cluster that holds a policy keeps it, as it keeps one changed outside the stack.
        created.setUpgradePolicy(new UpgradePolicy("EXTENDED"));
        JsonNode third = props("{" + declared + "\"Tags\": [{\"Key\": \"team\", \"Value\": \"c\"}]}");
        provisioner.provision(r, third, update(second, third));
        verify(eks, times(1)).restoreClusterConfig(any(), any(), any(), any(), any());
        verify(eks, never()).updateClusterConfig(any(), any());
    }

    private ProvisionContext update(JsonNode before, JsonNode after) {
        return new ProvisionContext(ctx().engine(), "us-east-1", "000000000000", "my-stack",
                "prod", event -> { }, before, PropertyChanges.between("AWS::EKS::Cluster", true, before, after));
    }

    @Test
    void absentClusterNameIsGeneratedFromStackAndLogicalId() throws Exception {
        Cluster created = activeCluster();
        created.setName("my-stack-Control-abc123");
        created.setArn("arn:aws:eks:us-east-1:000000000000:cluster/generated");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(created);

        StackResource r = resource("AWS::EKS::Cluster", "Control");
        provisioner.provision(r, props("{}"), ctx());

        ArgumentCaptor<CreateClusterRequest> request = ArgumentCaptor.forClass(CreateClusterRequest.class);
        verify(eks).createClusterFor(request.capture(), any(), any());
        assertTrue(request.getValue().getName().matches("my-stack-Control-[0-9a-f]{12}"),
                request.getValue().getName());
    }

    @Test
    void nodegroupRefIsTheCompositeIdAndItStoresNamesForDelete() throws Exception {
        when(eks.createNodeGroup(eq("prod"), any(Nodegroup.class))).thenReturn(workers());

        StackResource r = resource("AWS::EKS::Nodegroup", "Workers");
        provisioner.provision(r, props("""
                {"ClusterName": "prod", "NodegroupName": "workers",
                 "NodeRole": "arn:aws:iam::000000000000:role/nodes", "Subnets": ["subnet-1", "subnet-2"]}
                """), ctx());

        // Ref and Id are the composite clusterName/nodegroupName, matching AWS.
        assertEquals("prod/workers", r.getPhysicalId());
        assertEquals("prod/workers", r.getAttributes().get("Id"));
        assertEquals("prod", r.getAttributes().get("ClusterName"));
        assertEquals("workers", r.getAttributes().get("NodegroupName"));
        assertEquals("arn:aws:eks:us-east-1:000000000000:nodegroup/prod/workers/uuid",
                r.getAttributes().get("Arn"));
        ArgumentCaptor<Nodegroup> request = ArgumentCaptor.forClass(Nodegroup.class);
        verify(eks).createNodeGroup(eq("prod"), request.capture());
        assertEquals(List.of("subnet-1", "subnet-2"), request.getValue().getSubnets());
    }

    private static final String NODES = "{\"ClusterName\": \"prod\", \"NodegroupName\": \"workers\", "
            + "\"NodeRole\": \"arn:aws:iam::000000000000:role/nodes\", \"Subnets\": [\"subnet-1\"], ";

    @Test
    void aNodegroupIsCreatedWithTheSettingsItsTemplateDeclares() throws Exception {
        // Catches: a setting the create leaves out, a label key whose case is changed as a member name's is, and a
        // count given as text, as a parameter's value is, that DescribeNodegroup would return as text.
        when(eks.createNodeGroup(eq("prod"), any(Nodegroup.class))).thenReturn(workers());
        provisioner.provision(resource("AWS::EKS::Nodegroup", "Workers"), props(NODES + """
                "AmiType": "AL2023_x86_64_STANDARD", "CapacityType": "SPOT", "DiskSize": "50",
                "InstanceTypes": ["m5.large", "m5a.large"], "Version": "1.31", "ReleaseVersion": "1.31.4-20250116",
                "RemoteAccess": {"Ec2SshKey": "key", "SourceSecurityGroups": ["sg-1"]},
                "ScalingConfig": {"MinSize": 1, "DesiredSize": 2, "MaxSize": "3"},
                "Labels": {"Team": "a", "example.com/Role": "web"},
                "Taints": [{"Key": "Dedicated", "Value": "gpu", "Effect": "NO_SCHEDULE"}],
                "UpdateConfig": {"MaxUnavailable": "2"}, "NodeRepairConfig": {"Enabled": true},
                "WarmPoolConfig": {"Enabled": true, "MinSize": 1, "PoolState": "STOPPED"},
                "LaunchTemplate": {"Id": "lt-1", "Version": 4}}
                """), ctx());

        ArgumentCaptor<Nodegroup> request = ArgumentCaptor.forClass(Nodegroup.class);
        verify(eks).createNodeGroup(eq("prod"), request.capture());
        Nodegroup created = request.getValue();
        assertEquals("AL2023_x86_64_STANDARD", created.getAmiType());
        assertEquals("SPOT", created.getCapacityType());
        assertEquals(50, created.getDiskSize());
        assertEquals(List.of("m5.large", "m5a.large"), created.getInstanceTypes());
        assertEquals("1.31", created.getVersion());
        assertEquals("1.31.4-20250116", created.getReleaseVersion());
        assertEquals(Map.of("ec2SshKey", "key", "sourceSecurityGroups", List.of("sg-1")), created.getRemoteAccess());
        assertEquals(List.of(1, 2, 3), List.of(created.getScalingConfig().getMinSize(),
                created.getScalingConfig().getDesiredSize(), created.getScalingConfig().getMaxSize()));
        assertEquals(Map.of("Team", "a", "example.com/Role", "web"), created.getLabels());
        assertEquals(List.of(Map.of("key", "Dedicated", "value", "gpu", "effect", "NO_SCHEDULE")), created.getTaints());
        assertEquals(Map.of("maxUnavailable", 2), created.getUpdateConfig());
        assertEquals(Map.of("enabled", true), created.getNodeRepairConfig());
        assertEquals(Map.of("enabled", true, "minSize", 1, "poolState", "STOPPED"), created.getWarmPoolConfig());
        assertEquals(Map.of("id", "lt-1", "version", "4"), created.getLaunchTemplate());
    }

    @Test
    void aNodegroupUpdateSendsTheChangedSettingsAloneAndARollbackRestoresTheNodegroupBefore() throws Exception {
        // Catches: an update that sends a setting the template did not change, or resets one it dropped, and a
        // rollback that leaves the changed ones.
        Nodegroup live = workers();
        live.setLabels(new HashMap<>(Map.of("team", "a")));
        when(eks.createNodeGroup(eq("prod"), any(Nodegroup.class))).thenReturn(live);
        when(eks.describeNodeGroup("prod", "workers")).thenReturn(live);
        StackResource r = resource("AWS::EKS::Nodegroup", "Workers");
        String kept = NODES + "\"NodeRepairConfig\": {\"Enabled\": true}, \"Version\": \"1.31\", ";
        JsonNode before = props(kept + "\"Labels\": {\"team\": \"a\"}, \"ReleaseVersion\": \"one\", "
                + "\"Taints\": [{\"Key\": \"a\", \"Effect\": \"NO_EXECUTE\"}]}");
        provisioner.provision(r, before, ctx());

        JsonNode dropped = props(kept + "\"Labels\": {\"team\": \"a\"}, \"ForceUpdateEnabled\": \"true\"}");
        provisioner.provision(r, dropped, nodegroupUpdate(before, dropped));
        verify(eks, never()).updateNodeGroup(any(), any(), any());

        JsonNode after = props(kept + "\"Labels\": {\"team\": \"b\"}, \"ReleaseVersion\": \"two\"}");
        provisioner.provision(r, after, nodegroupUpdate(before, after));
        ArgumentCaptor<Nodegroup> request = ArgumentCaptor.forClass(Nodegroup.class);
        verify(eks).updateNodeGroup(eq("prod"), eq("workers"), request.capture());
        assertEquals(Map.of("team", "b"), request.getValue().getLabels());
        assertEquals("two", request.getValue().getReleaseVersion());
        assertEquals("1.31", request.getValue().getVersion());
        assertNull(request.getValue().getTaints());
        assertNull(request.getValue().getNodeRepairConfig());
        assertNull(request.getValue().getScalingConfig());

        live.setLabels(new HashMap<>(Map.of("team", "b")));
        assertTrue(provisioner.rollbackUpdate(r));
        ArgumentCaptor<Nodegroup> restored = ArgumentCaptor.forClass(Nodegroup.class);
        verify(eks).restoreNodeGroup(eq("prod"), eq("workers"), restored.capture());
        assertEquals(Map.of("team", "a"), restored.getValue().getLabels());
        assertNull(restored.getValue().getTaints());
    }

    @Test
    void aLaunchTemplateTheNodegroupWasCreatedWithoutIsNotSentUnlessTheUpdateAddsIt() throws Exception {
        // Catches: a stack from before Floci applied LaunchTemplate that can no longer update its nodegroup.
        Nodegroup live = workers();
        when(eks.createNodeGroup(eq("prod"), any(Nodegroup.class))).thenReturn(live);
        when(eks.describeNodeGroup("prod", "workers")).thenReturn(live);
        StackResource r = resource("AWS::EKS::Nodegroup", "Workers");
        JsonNode none = props(NODES + "\"ReleaseVersion\": \"one\"}");
        provisioner.provision(r, none, ctx());
        String template = "\"LaunchTemplate\": {\"Id\": \"lt-1\", \"Version\": \"%s\"}, \"ReleaseVersion\": \"%s\"}";
        JsonNode first = props(NODES + template.formatted("1", "one"));
        JsonNode second = props(NODES + template.formatted("2", "one"));
        provisioner.provision(r, second, nodegroupUpdate(first, second));
        verify(eks, never()).updateNodeGroup(any(), any(), any());

        JsonNode released = props(NODES + template.formatted("2", "two"));
        provisioner.provision(r, released, nodegroupUpdate(second, released));
        provisioner.provision(r, first, nodegroupUpdate(none, first));
        ArgumentCaptor<Nodegroup> request = ArgumentCaptor.forClass(Nodegroup.class);
        verify(eks, times(2)).updateNodeGroup(eq("prod"), eq("workers"), request.capture());
        assertNull(request.getAllValues().get(0).getLaunchTemplate());
        assertEquals("two", request.getAllValues().get(0).getReleaseVersion());
        assertEquals(Map.of("id", "lt-1", "version", "1"), request.getAllValues().get(1).getLaunchTemplate());
    }

    private static Nodegroup workers() {
        Nodegroup workers = new Nodegroup();
        workers.setNodegroupName("workers");
        workers.setClusterName("prod");
        workers.setNodegroupArn("arn:aws:eks:us-east-1:000000000000:nodegroup/prod/workers/uuid");
        workers.setStatus(NodegroupStatus.ACTIVE);
        return workers;
    }

    private static Cluster activeCluster() {
        Cluster cluster = new Cluster();
        cluster.setStatus(ClusterStatus.ACTIVE);
        return cluster;
    }

    @Test
    void aClusterIsCompleteOnceItsControlPlaneAnswers() {
        // Catches: a cluster reported complete while it starts, with an empty certificate authority in its outputs.
        Cluster starting = activeCluster();
        starting.setName("prod");
        starting.setStatus(ClusterStatus.CREATING);
        starting.setCertificateAuthority(new CertificateAuthority(""));
        Cluster ready = starting.copy();
        ready.setStatus(ClusterStatus.ACTIVE);
        ready.setCertificateAuthority(new CertificateAuthority("LS0t"));
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(starting);
        when(eks.describeCluster("prod")).thenReturn(starting, ready);
        StackResource r = resource("AWS::EKS::Cluster", "Control");

        provisioner.provision(r, props(PROD_ROLE + "\"Version\": \"1.33\"}"), ctx());

        verify(eks, times(2)).describeCluster("prod");
        assertEquals("LS0t", r.getAttributes().get("CertificateAuthorityData"));
        verify(eks, never()).deleteCluster(any());
    }

    @Test
    void aClusterThatFailedFailsItsResourceWithItsReasonAndIsDeleted() {
        // Catches: a stack complete with a cluster that never came up, or one that fails without saying why.
        Cluster failed = activeCluster();
        failed.setName("prod");
        failed.fail("The control plane never became ready: its node exited with code 1");
        when(eks.createClusterFor(any(CreateClusterRequest.class), any(), any())).thenReturn(failed);
        StackResource r = resource("AWS::EKS::Cluster", "Control");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(r, props(PROD_ROLE + "\"Version\": \"1.33\"}"), ctx()));

        assertEquals("NotStabilized", failure.getErrorCode());
        assertEquals("Resource of type 'AWS::EKS::Cluster' with identifier 'prod' did not stabilize: it is FAILED. "
                + "[Issue(Code=InternalFailure, Message=The control plane never became ready: its node exited with "
                + "code 1, ResourceIds=[prod])]", failure.getMessage());
        verify(eks).deleteCreated(failed);
    }

    @Test
    void aNodegroupIsCompleteOnceItIsActiveAndFailsWithTheReasonItGives() {
        // Catches: a node group reported complete while its node is replaced, or after its user data failed.
        Nodegroup creating = workers();
        creating.setStatus(NodegroupStatus.CREATING);
        Nodegroup failed = workers();
        failed.setStatus(NodegroupStatus.CREATE_FAILED);
        failed.setHealth(Map.of("issues", List.of(Map.of("code", "NodeCreationFailure", "message", "exit 1",
                "resourceIds", List.of("workers")))));
        when(eks.createNodeGroup(eq("prod"), any(Nodegroup.class))).thenReturn(creating);
        when(eks.describeNodeGroup("prod", "workers")).thenReturn(creating, workers(), failed);

        provisioner.provision(resource("AWS::EKS::Nodegroup", "Workers"), props(NODES + "\"DiskSize\": 20}"), ctx());
        verify(eks, times(2)).describeNodeGroup("prod", "workers");
        verify(eks, never()).deleteNodeGroup(any(), any());

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::EKS::Nodegroup", "Workers"), props(NODES + "\"DiskSize\": 20}"), ctx()));
        assertEquals("Resource of type 'AWS::EKS::Nodegroup' with identifier 'prod/workers' did not stabilize: it is "
                + "CREATE_FAILED. [Issue(Code=NodeCreationFailure, Message=exit 1, ResourceIds=[workers])]",
                failure.getMessage());
        verify(eks).deleteNodeGroup("prod", "workers");
    }

    private ProvisionContext nodegroupUpdate(JsonNode before, JsonNode after) {
        return new ProvisionContext(ctx().engine(), "us-east-1", "000000000000", "my-stack", "prod/workers",
                event -> { }, before, PropertyChanges.between("AWS::EKS::Nodegroup", true, before, after));
    }

    @Test
    void deleteRemovesTheClusterByPhysicalId() {
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        r.setPhysicalId("prod");

        provisioner.delete(r, "us-east-1");

        verify(eks).deleteCluster("prod");
    }

    @Test
    void deleteRemovesTheNodegroupUsingTheStoredNames() {
        StackResource r = resource("AWS::EKS::Nodegroup", "Workers");
        r.setPhysicalId("prod/workers");
        r.getAttributes().put("ClusterName", "prod");
        r.getAttributes().put("NodegroupName", "workers");

        provisioner.delete(r, "us-east-1");

        verify(eks).deleteNodeGroup("prod", "workers");
    }

    @Test
    void deleteToleratesAClusterAlreadyGone() {
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        r.setPhysicalId("prod");
        doThrow(new AwsException("ResourceNotFoundException", "gone", 404))
                .when(eks).deleteCluster("prod");

        assertDoesNotThrow(() -> provisioner.delete(r, "us-east-1"));
    }

    @Test
    void deletePropagatesAnUnexpectedClusterError() {
        StackResource r = resource("AWS::EKS::Cluster", "Control");
        r.setPhysicalId("prod");
        doThrow(new AwsException("ResourceInUseException", "in use", 409))
                .when(eks).deleteCluster("prod");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.delete(r, "us-east-1"));
        assertEquals("ResourceInUseException", failure.getErrorCode());
    }

    @Test
    void deleteSkipsANodegroupWithNoStoredClusterName() {
        StackResource r = resource("AWS::EKS::Nodegroup", "Workers");
        r.setPhysicalId("workers");

        provisioner.delete(r, "us-east-1");

        verify(eks, never()).deleteNodeGroup(any(), any());
    }

    private ProvisionContext ctx() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.omitNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveStringList(any())).thenAnswer(inv -> strings(inv.getArgument(0)));
        when(engine.resolveLiteralList(any())).thenAnswer(inv -> strings(inv.getArgument(0)));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack");
    }

    private static List<String> strings(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(element -> out.add(element.asString()));
        }
        return out;
    }
}
