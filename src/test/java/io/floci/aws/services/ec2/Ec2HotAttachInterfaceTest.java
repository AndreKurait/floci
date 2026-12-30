package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.HostConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.net.AttachedDeviceUnconfirmedException;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.DockerHostResolver;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;


/**
 * Hot attach (EC2 User Guide, "Attach a network interface to an instance"): an interface attached
 * to a running instance becomes a device of the instance with the interface's MAC and primary
 * private IPv4, in the interface's own VPC.
 */
class Ec2HotAttachInterfaceTest {

    private static final String REGION = "us-east-1";
    private static final String MAC = "02:11:22:33:44:55";

    private final DockerClient docker = mock(DockerClient.class);
    private final VpcNetworkManager vpcNetworks = mock(VpcNetworkManager.class);
    private final SecurityGroupFirewallManager firewall = mock(SecurityGroupFirewallManager.class);

    private EmulatorConfig managerConfig;

    private Ec2ContainerManager manager() {
        return manager(true);
    }

    private Ec2ContainerManager manager(boolean physicalAttachment) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().extraLabels()).thenReturn(List.of());
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("hot-attach-unit"));
        managerConfig = config;
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.hotAttachNetworkInterfaces()).thenReturn(physicalAttachment);

        when(ec2.nativePeerDependencies()).thenReturn("[]");
        EmulatorConfig.VpcNetworksConfig networks = mock(EmulatorConfig.VpcNetworksConfig.class);
        when(ec2.vpcNetworks()).thenReturn(networks);
        when(networks.hotAttachEnabled()).thenReturn(physicalAttachment);
        when(vpcNetworks.enabled()).thenReturn(true);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse guest = mock(InspectContainerResponse.class);
        when(guest.getHostConfig()).thenReturn(new HostConfig().withNetworkMode("container:helper-1"));
        when(inspect.exec()).thenReturn(guest);
        when(docker.inspectContainerCmd("guest-1")).thenReturn(inspect);
        InspectContainerCmd helperInspect = mock(InspectContainerCmd.class);
        Map<String, String> labels = Map.of(
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                ContainerStorageHelper.SERVICE_LABEL, "ec2",
                ContainerStorageHelper.RESOURCE_ID_LABEL, "i-0guest",
                ContainerStorageHelper.ACCOUNT_LABEL, "000000000000",
                ContainerStorageHelper.REGION_LABEL, REGION,
                Ec2ContainerManager.METADATA_HELPER_LABEL, "true");
        InspectContainerResponse helper = JacksonConfig.jsonMapper().convertValue(Map.of(
                "Config", Map.of("Labels", labels), "HostConfig", Map.of("NetworkMode", "bridge"), "NetworkSettings",
                Map.of("Networks", Map.of("bridge", Map.of("IPAddress", "172.17.0.2")))), InspectContainerResponse.class);
        when(helperInspect.exec()).thenReturn(helper);
        when(docker.inspectContainerCmd("helper-1")).thenReturn(helperInspect);
        return new Ec2ContainerManager(mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), mock(DockerHostResolver.class),
                docker, mock(PortAllocator.class), config, mock(Ec2MetadataServer.class),
                mock(Ec2PortForwardManager.class), mock(RegionResolver.class),
                mock(ContainerNetworkReachability.class), vpcNetworks, mock(ContainerReachableEndpoint.class),
                firewall);
    }

    private static InstanceNetworkInterface device(String id, int index, String vpcId, String subnetId, String ip,
                                                   String mac) {
        InstanceNetworkInterface eni = new InstanceNetworkInterface();
        eni.setNetworkInterfaceId(id);
        eni.setDeviceIndex(index);
        eni.setVpcId(vpcId);
        eni.setSubnetId(subnetId);
        eni.setPrivateIpAddress(ip);
        eni.setMacAddress(mac);
        return eni;
    }

    private static Instance instanceWith(InstanceNetworkInterface... interfaces) {
        Instance instance = new Instance();
        instance.setInstanceId("i-0guest");
        instance.setOwnerId("000000000000");
        instance.setRegion(REGION);
        instance.setDockerContainerId("guest-1");
        instance.setVpcId("vpc-home");
        instance.setNetworkInterfaces(new ArrayList<>(List.of(interfaces)));
        return instance;
    }

    private static InstanceNetworkInterface primary() {
        return device("eni-0primary", 0, "vpc-home", "subnet-home", "10.1.0.10", "02:aa:aa:aa:aa:aa");
    }

    private static InstanceNetworkInterface customer() {
        return device("eni-0customer", 1, "vpc-customer", "subnet-customer", "172.31.5.9", MAC);
    }

    @ParameterizedTest
    @ValueSource(strings = {"io.floci.owner", "io.floci.account", "io.floci.region", "io.floci.resource-id"})
    void aHelperOutsideTheInstancesScopeCannotReceiveTheInterface(String key) {
        Ec2ContainerManager manager = manager();
        docker.inspectContainerCmd("helper-1").exec().getConfig().getLabels().put(key, "other");
        InstanceNetworkInterface eni = customer();
        assertTrue(manager.plugNetworkInterface(instanceWith(primary(), eni), eni).isPresent());
        verify(vpcNetworks, never()).attachInterface(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void retainedSecurityGroupRulesStillBlockPhysicalAttachmentAfterConfigIsDisabled() {
        Ec2ContainerManager manager = manager();
        docker.inspectContainerCmd("helper-1").exec().getConfig().getLabels()
                .put(ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true");
        InstanceNetworkInterface eni = customer();
        assertTrue(manager.plugNetworkInterface(instanceWith(primary(), eni), eni).isPresent());
        verify(vpcNetworks, never()).attachInterface(any(), any(), any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"host", "container:another"})
    void aHelperSharingAnotherNamespaceCannotReceiveTheInterface(String mode) {
        Ec2ContainerManager manager = manager();
        docker.inspectContainerCmd("helper-1").exec().getHostConfig().withNetworkMode(mode);
        InstanceNetworkInterface eni = customer();
        assertTrue(manager.plugNetworkInterface(instanceWith(primary(), eni), eni).isPresent());
        verify(vpcNetworks, never()).attachInterface(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void recordOnlyAttachmentCannotClaimAnExistingEndpointDuringRestoration() {
        Ec2ContainerManager manager = manager();
        InstanceNetworkInterface attached = customer();
        Instance instance = instanceWith(primary(), attached);
        when(vpcNetworks.attachInterface("000000000000", REGION, "vpc-customer", "subnet-customer",
                "helper-1", "172.31.5.9", MAC)).thenReturn(Optional.empty());

        assertTrue(manager.plugNetworkInterface(instance, attached).isPresent());
        manager.restoreAttachedNetworkInterfaces(instance);

        verify(vpcNetworks, never()).restoreInterface(anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());
    }

    @Test
    void aSuccessfulAttachmentRecordsItsNamespaceOwner() {
        Ec2ContainerManager manager = manager();
        InstanceNetworkInterface attached = customer();
        when(vpcNetworks.attachInterface("000000000000", REGION, "vpc-customer", "subnet-customer",
                "helper-1", "172.31.5.9", MAC)).thenReturn(Optional.of("customer-network"));

        assertEquals(Optional.empty(), manager.plugNetworkInterface(instanceWith(primary(), attached), attached));
        assertEquals("helper-1", attached.getSharedNetworkContainerId());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"helper-1", "different-helper"})
    void restoredMetadataRepairsOnlyItsRecordedNamespace(String owner) throws Exception {
        Ec2ContainerManager manager = manager();
        InstanceNetworkInterface attached = customer();
        attached.setSharedNetworkContainerId(owner);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        InstanceNetworkInterface restored = mapper.readValue(mapper.writeValueAsBytes(attached),
                InstanceNetworkInterface.class);

        manager.restoreAttachedNetworkInterfaces(instanceWith(primary(), restored));

        if ("helper-1".equals(owner)) {
            verify(vpcNetworks).restoreInterface("000000000000", REGION, "vpc-customer",
                    "helper-1", "172.31.5.9", MAC);
        } else {
            verify(vpcNetworks, never()).restoreInterface(anyString(), anyString(), anyString(),
                    anyString(), anyString(), anyString());
        }
    }

    @Test
    void restorationUsesTheInterfaceOwnerAndNeverThePrimaryInterface() {
        Ec2ContainerManager manager = manager();
        InstanceNetworkInterface attached = customer();
        attached.setOwnerId("111122223333");
        Instance instance = instanceWith(primary(), attached);
        when(vpcNetworks.attachInterface("111122223333", REGION, "vpc-customer", "subnet-customer",
                "helper-1", "172.31.5.9", MAC)).thenReturn(Optional.of("foreign-network"));
        assertEquals(Optional.empty(), manager.plugNetworkInterface(instance, attached));
        manager.restoreAttachedNetworkInterfaces(instance);
        verify(vpcNetworks).restoreInterface("111122223333", REGION, "vpc-customer", "helper-1", "172.31.5.9", MAC);
        verify(vpcNetworks, never()).restoreInterface(anyString(), anyString(), eq("vpc-home"),
                anyString(), anyString(), anyString());
    }

    @Test
    void physicalAttachmentRequiresExplicitOptIn() {
        Ec2ContainerManager manager = manager(false);
        InstanceNetworkInterface attached = customer();
        Instance instance = instanceWith(primary(), attached);
        assertEquals(Optional.of("physical network-interface attachment is disabled"
                        + " (FLOCI_SERVICES_EC2_VPC_NETWORKS_HOT_ATTACH_ENABLED is off)"),
                manager.plugNetworkInterface(instance, attached));
        manager.unplugNetworkInterface(instance, attached);
        verify(docker, never()).inspectContainerCmd(anyString());
    }

    @Test
    void permittedForeignInterfaceUsesItsOwnersNetworkOnAttachAndDetach() {
        Ec2ContainerManager manager = manager();
        InstanceNetworkInterface attached = customer();
        attached.setOwnerId("111122223333");
        // Two accounts can have the same default VPC id without sharing a network.
        attached.setVpcId("vpc-home");
        Instance instance = instanceWith(primary(), attached);
        when(vpcNetworks.attachInterface("111122223333", REGION, "vpc-home", "subnet-customer",
                "helper-1", "172.31.5.9", MAC)).thenReturn(Optional.of("foreign-network"));
        assertEquals(Optional.empty(), manager.plugNetworkInterface(instance, attached));
        manager.unplugNetworkInterface(instance, attached);
        verify(vpcNetworks).detachInterface("111122223333", REGION, "vpc-home", "helper-1", "172.31.5.9", MAC);
    }

    @Test
    void sharedAddressSpacesKeepAttachmentsRecordOnlyUnlessEnabled() {
        Ec2ContainerManager manager = manager(false);
        InstanceNetworkInterface attached = customer();
        Instance instance = instanceWith(primary(), attached);

        assertTrue(manager.plugNetworkInterface(instance, attached).orElseThrow()
                .contains("FLOCI_SERVICES_EC2_VPC_NETWORKS_HOT_ATTACH_ENABLED"));
        verify(vpcNetworks, never()).attachInterface(any(), any(), any(), any(), any(), any(), any());
        verify(docker, never()).inspectContainerCmd(anyString());
        assertNull(attached.getSharedNetworkContainerId());
        assertEquals(List.of(primary().getNetworkInterfaceId(), attached.getNetworkInterfaceId()),
                instance.getNetworkInterfaces().stream().map(InstanceNetworkInterface::getNetworkInterfaceId).toList());
    }

    /** Either switch alone turns shared hot attach on; this is the VPC-network one with the EC2 one off (fork d192233e). */
    @Test
    void theVpcNetworkHotAttachSwitchAloneEnablesSharedAttachment() {
        Ec2ContainerManager manager = manager();
        when(managerConfig.services().ec2().hotAttachNetworkInterfaces()).thenReturn(false);
        InstanceNetworkInterface attached = customer();
        Instance instance = instanceWith(primary(), attached);
        when(vpcNetworks.attachInterface("000000000000", REGION, "vpc-customer", "subnet-customer", "helper-1", "172.31.5.9", MAC))
                .thenReturn(Optional.of("customer-network"));

        assertEquals(Optional.empty(), manager.plugNetworkInterface(instance, attached));

        verify(vpcNetworks).attachInterface("000000000000", REGION, "vpc-customer", "subnet-customer", "helper-1", "172.31.5.9", MAC);
        assertEquals("helper-1", attached.getSharedNetworkContainerId());
    }

    @Test
    void disablingHotAttachStillAllowsAnExistingDeviceToBeDetached() {
        Ec2ContainerManager manager = manager(false);
        InstanceNetworkInterface attached = customer();
        attached.setSharedNetworkContainerId("helper-1");

        manager.unplugNetworkInterface(instanceWith(primary(), attached), attached);

        verify(vpcNetworks).detachInterface("000000000000", REGION, "vpc-customer", "helper-1", "172.31.5.9", MAC);
        verify(vpcNetworks, never()).attachInterface(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void anInterfaceInAnotherVpcBecomesADeviceOfTheNamespaceOwner() {
        Ec2ContainerManager manager = manager();
        InstanceNetworkInterface attached = customer();
        Instance instance = instanceWith(primary(), attached);
        when(vpcNetworks.attachInterface("000000000000", REGION, "vpc-customer", "subnet-customer", "helper-1", "172.31.5.9", MAC))
                .thenReturn(Optional.of("customer-network"));

        assertEquals(Optional.empty(), manager.plugNetworkInterface(instance, attached));

        verify(vpcNetworks).attachInterface("000000000000", REGION, "vpc-customer", "subnet-customer", "helper-1", "172.31.5.9", MAC);
        assertEquals("helper-1", attached.getSharedNetworkContainerId());
        manager.unplugNetworkInterface(instance, attached);
        verify(vpcNetworks).detachInterface("000000000000", REGION, "vpc-customer", "helper-1", "172.31.5.9", MAC);
    }

    @Test
    void securityGroupEnforcementKeepsTheInterfaceRecordOnly() {
        Ec2ContainerManager manager = manager();
        when(firewall.enabled()).thenReturn(true);
        InstanceNetworkInterface attached = customer();
        Instance instance = instanceWith(primary(), attached);

        Optional<String> reason = manager.plugNetworkInterface(instance, attached);

        assertTrue(reason.orElseThrow().contains("security-group enforcement"), reason.toString());
        assertNull(attached.getSharedNetworkContainerId());
        manager.unplugNetworkInterface(instance, attached);
        verify(vpcNetworks, never()).attachInterface(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());
        verify(vpcNetworks, never()).detachInterface(anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void isolatedAddressSpacesKeepTheInterfaceRecordOnly() {
        Ec2ContainerManager manager = manager();
        when(vpcNetworks.isolatesAddressSpaces()).thenReturn(true);
        InstanceNetworkInterface attached = customer();

        Optional<String> reason = manager.plugNetworkInterface(instanceWith(primary(), attached), attached);

        assertTrue(reason.orElseThrow().contains("isolated VPC address spaces"), reason.toString());
        verify(vpcNetworks, never()).attachInterface(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());
    }

    /** Isolated address spaces together with security-group enforcement. */
    private Ec2ContainerManager isolatedManager(boolean hotAttach) {
        Ec2ContainerManager manager = manager();
        EmulatorConfig.VpcNetworksConfig networks = mock(EmulatorConfig.VpcNetworksConfig.class);
        when(networks.hotAttachAcrossAddressSpaces()).thenReturn(hotAttach);
        when(managerConfig.services().ec2().vpcNetworks()).thenReturn(networks);
        when(vpcNetworks.isolatesAddressSpaces()).thenReturn(true);
        when(firewall.enabled()).thenReturn(true);
        docker.inspectContainerCmd("helper-1").exec().getConfig().getLabels()
                .put(ContainerStorageHelper.ACCOUNT_LABEL, "111111111111");
        return manager;
    }

    private static SecurityGroup customerGroup() {
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-0customer");
        group.setVpcId("vpc-customer");
        return group;
    }

    private static Instance protectedInstance(InstanceNetworkInterface attached) {
        InstanceNetworkInterface primary = primary();
        primary.setOwnerId("111111111111");
        attached.setOwnerId("222222222222");
        Instance instance = instanceWith(primary, attached);
        instance.setOwnerId("111111111111");
        return instance;
    }

    @Test
    void isolatedAddressSpacesWithTheSettingOffNameIt() {
        Ec2ContainerManager manager = isolatedManager(false);
        InstanceNetworkInterface attached = customer();

        Optional<String> reason = manager.plugNetworkInterface(protectedInstance(attached), attached,
                List.of(customerGroup()), Map.of());

        assertTrue(reason.orElseThrow().contains("FLOCI_SERVICES_EC2_VPC_NETWORKS_HOT_ATTACH_ACROSS_ADDRESS_SPACES"),
                reason.toString());
        verify(vpcNetworks, never()).attachInterfaceAcrossAddressSpaces(any(), any(), any(), any(),
                any(), any(), any(), any());
        verify(firewall, never()).attachDevice(any(), any(), any(), any());
    }

    @Test
    void isolatedAddressSpacesWithTheSettingOnGiveTheDeviceTheInterfacesOwnGroups() {
        Ec2ContainerManager manager = isolatedManager(true);
        InstanceNetworkInterface attached = customer();
        Instance instance = protectedInstance(attached);
        Map<String, List<String>> prefixLists = Map.of("pl-0customer", List.of("172.31.0.0/16"));
        when(vpcNetworks.attachInterfaceAcrossAddressSpaces(REGION, "vpc-customer", "subnet-customer", "helper-1",
                "111111111111", "172.31.5.9", MAC, "222222222222")).thenReturn(Optional.of("eth2"));

        assertEquals(Optional.empty(), manager.plugNetworkInterface(instance, attached, List.of(customerGroup()),
                prefixLists));

        ArgumentCaptor<SecurityGroupNftCompiler.Endpoint> identity =
                ArgumentCaptor.forClass(SecurityGroupNftCompiler.Endpoint.class);
        verify(firewall).attachDevice(eq("eni-0primary"), identity.capture(), eq("eth2"), eq(prefixLists));
        SecurityGroupNftCompiler.Endpoint endpoint = identity.getValue();
        assertEquals("222222222222", endpoint.accountId());
        assertEquals("vpc-customer", endpoint.vpcId());
        assertEquals("eni-0customer", endpoint.eniId());
        assertEquals("172.31.5.9", endpoint.logicalAddress());
        assertEquals("172.31.5.9", endpoint.transportAddress());
        assertEquals(Set.of("172.31.5.9"), endpoint.additionalTransportAddresses());
        assertEquals(Set.of("sg-0customer"), endpoint.groupIds());
        assertFalse(endpoint.instanceMetadataAllowed());
        assertTrue(endpoint.controlConnections().isEmpty());
        verify(vpcNetworks, never()).attachInterface(any(), any(), any(), any(), any(), any(), any());

        manager.unplugNetworkInterface(instance, attached);

        verify(firewall).detachDevice("eni-0primary", "eni-0customer");
        verify(vpcNetworks).detachInterfaceAcrossAddressSpaces(REGION, "vpc-customer", "helper-1", "172.31.5.9", MAC, "222222222222");
    }

    /** Docker takes seconds to add a device: what the interface holds once it is there decides, not what it held. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theDevicesPolicyIsOfTheGroupsHeldOnceItIsThere(boolean restored) {
        Ec2ContainerManager manager = isolatedManager(true);
        InstanceNetworkInterface attached = customer();
        Instance instance = protectedInstance(attached);
        SecurityGroup now = new SecurityGroup();
        now.setGroupId("sg-0now");
        Map<String, List<String>> prefixLists = Map.of("pl-0now", List.of("192.0.2.0/24"));
        List<String> events = new ArrayList<>();
        when(vpcNetworks.attachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> {
                    events.add("device");
                    return Optional.of("eth2");
                });
        when(vpcNetworks.restoreInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> {
                    events.add("device");
                    return Optional.of("eth2");
                });
        manager.setHeldGroups((held, eni, enforce) -> {
            events.add("held");
            attached.setIpv6Addresses(List.of("2001:db8::9"));
            enforce.accept(List.of(now), prefixLists);
            events.add("released");
        });
        ArgumentCaptor<SecurityGroupNftCompiler.Endpoint> identity =
                ArgumentCaptor.forClass(SecurityGroupNftCompiler.Endpoint.class);
        doAnswer(call -> events.add("open")).when(firewall).attachDevice(eq("eni-0primary"), identity.capture(),
                eq("eth2"), eq(prefixLists));

        if (restored) {
            manager.restoreAttachedInterface(instance, attached, List.of(customerGroup()), Map.of());
        } else {
            manager.plugNetworkInterface(instance, attached, List.of(customerGroup()), Map.of());
        }

        assertEquals(List.of("device", "held", "open", "released"), events);
        assertEquals(Set.of("sg-0now"), identity.getValue().groupIds());
        assertEquals(List.of(now), identity.getValue().groups());
        assertEquals(List.of("2001:db8::9"), identity.getValue().logicalIpv6Addresses());
    }

    @Test
    void isolatedAddressSpacesNeedTheInterfacesGroupsAndEnforcement() {
        Ec2ContainerManager manager = isolatedManager(true);
        InstanceNetworkInterface attached = customer();
        assertTrue(manager.plugNetworkInterface(protectedInstance(attached), attached, List.of(), Map.of())
                .orElseThrow().contains("security groups are unknown"));
        when(firewall.enabled()).thenReturn(false);
        assertTrue(manager.plugNetworkInterface(protectedInstance(attached), attached, List.of(customerGroup()),
                Map.of()).orElseThrow().contains("need security-group enforcement"));
        verify(vpcNetworks, never()).attachInterfaceAcrossAddressSpaces(any(), any(), any(), any(),
                any(), any(), any(), any());
    }

    @Test
    void aPolicyThatCannotBeInstalledUnplugsTheDeviceAgain() {
        Ec2ContainerManager manager = isolatedManager(true);
        InstanceNetworkInterface attached = customer();
        when(vpcNetworks.attachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.of("eth2"));
        doThrow(new IllegalStateException("Security-group policies did not converge"))
                .when(firewall).attachDevice(any(), any(), any(), any());

        assertEquals(Optional.of("Security-group policies did not converge"), manager.plugNetworkInterface(
                protectedInstance(attached), attached, List.of(customerGroup()), Map.of()));
        verify(vpcNetworks).detachInterfaceAcrossAddressSpaces(REGION, "vpc-customer", "helper-1", "172.31.5.9", MAC, "222222222222");
    }

    private CopyArchiveFromContainerCmd inGuest(String path) {
        CopyArchiveFromContainerCmd copy = mock(CopyArchiveFromContainerCmd.class);
        when(docker.copyArchiveFromContainerCmd("guest-1", path)).thenReturn(copy);
        return copy;
    }

    private void guestEnables(boolean enabled) {
        when(inGuest(GuestIptables.ENABLED.get(0)).exec()).thenThrow(new NotFoundException("no such file"));
        CopyArchiveFromContainerCmd link = inGuest(GuestIptables.ENABLED.get(1));
        if (enabled) {
            when(link.exec()).thenReturn(new ByteArrayInputStream(new byte[0]));
        } else {
            when(link.exec()).thenThrow(new NotFoundException("no such file"));
        }
    }

    private void guestHolds(String rules) {
        guestEnables(true);
        when(managerConfig.services().ec2().vpcNetworks().guestIptablesForAttached()).thenReturn(true);
        CopyArchiveFromContainerCmd copy = inGuest(GuestIptables.FILE);
        if (rules == null) {
            when(copy.exec()).thenThrow(new NotFoundException("no such file"));
            return;
        }
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(archive)) {
            TarArchiveEntry entry = new TarArchiveEntry("iptables");
            byte[] content = rules.getBytes(StandardCharsets.UTF_8);
            entry.setSize(content.length);
            tar.putArchiveEntry(entry);
            tar.write(content);
            tar.closeArchiveEntry();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        when(copy.exec()).thenAnswer(asked -> new ByteArrayInputStream(archive.toByteArray()));
    }

    private Optional<String> plug(Ec2ContainerManager manager) {
        InstanceNetworkInterface attached = customer();
        when(vpcNetworks.attachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.of("eth3"));
        return manager.plugNetworkInterface(protectedInstance(attached), attached, List.of(customerGroup()), Map.of());
    }

    @Test
    void theGuestsOwnRulesAreLoadedForTheDeviceBeforeItOpens() {
        Ec2ContainerManager manager = isolatedManager(true);
        guestHolds("*filter\n-A INPUT -i eth1 -p tcp -m tcp --dport 443 -j ACCEPT\n-A INPUT -i eth1 -j DROP\nCOMMIT\n");
        when(firewall.runInNamespace(eq("helper-1"), anyString(), anyInt()))
                .thenReturn(new ContainerExec.Result(0, "", "", false));

        assertEquals(Optional.empty(), plug(manager));

        InOrder order = inOrder(firewall);
        ArgumentCaptor<String> script = ArgumentCaptor.forClass(String.class);
        order.verify(firewall).expectDevice("eni-0primary", "eni-0customer");
        order.verify(firewall).runInNamespace(eq("helper-1"), script.capture(), anyInt());
        order.verify(firewall).attachDevice(any(), any(), eq("eth3"), any());
        assertTrue(script.getValue().contains("-A guest-in-eth3 -j DROP\n"), script.getValue());
    }

    @Test
    void aDeviceWhoseRulesCannotBeLoadedDoesNotOpen() {
        Ec2ContainerManager manager = isolatedManager(true);
        guestHolds("*filter\n-A INPUT -i eth1 -j DROP\nCOMMIT\n");
        when(firewall.runInNamespace(any(), anyString(), anyInt()))
                .thenReturn(new ContainerExec.Result(1, "", "no such chain", false));

        assertTrue(plug(manager).orElseThrow().contains("could not be loaded"));

        verify(firewall, never()).attachDevice(any(), any(), any(), any());
        verify(vpcNetworks).detachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any());
    }

    @Test
    void theRulesOfADeviceGoAfterIt() {
        Ec2ContainerManager manager = isolatedManager(true);
        guestHolds("*filter\n-A INPUT -i eth1 -j DROP\nCOMMIT\n");
        when(firewall.runInNamespace(any(), anyString(), anyInt())).thenReturn(new ContainerExec.Result(0, "", "", false));
        when(firewall.attachedDevice("eni-0primary", "eni-0customer")).thenReturn(Optional.of("eth2"));
        InstanceNetworkInterface attached = customer();

        manager.unplugNetworkInterface(protectedInstance(attached), attached);

        InOrder order = inOrder(firewall, vpcNetworks);
        order.verify(firewall).detachDevice("eni-0primary", "eni-0customer");
        order.verify(vpcNetworks).detachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any());
        order.verify(firewall).runInNamespace("helper-1", GuestIptables.unload("eth2"), 60);
    }

    /** Catches: an attachment that stays although its device is gone, as the device's rules cannot be removed. */
    @Test
    void aRemovedDeviceIsGoneAlsoWhenItsRulesStay() {
        Ec2ContainerManager manager = isolatedManager(true);
        guestHolds("*filter\n-A INPUT -i eth1 -j DROP\nCOMMIT\n");
        when(firewall.runInNamespace(any(), anyString(), anyInt()))
                .thenReturn(new ContainerExec.Result(1, "", "the lock is held", false));
        when(firewall.attachedDevice("eni-0primary", "eni-0customer")).thenReturn(Optional.of("eth2"));
        InstanceNetworkInterface attached = customer();

        assertEquals(Optional.empty(), manager.unplugNetworkInterface(protectedInstance(attached), attached));

        verify(firewall).runInNamespace("helper-1", GuestIptables.unload("eth2"), 60);
    }

    @Test
    void afterARestartTheGuestsRulesAreLoadedAgainBeforeTheDeviceOpens() {
        Ec2ContainerManager manager = isolatedManager(true);
        guestHolds("*filter\n-A INPUT -i eth1 -j DROP\nCOMMIT\n");
        when(firewall.runInNamespace(eq("helper-1"), anyString(), anyInt()))
                .thenReturn(new ContainerExec.Result(0, "", "", false), new ContainerExec.Result(1, "", "locked", false));
        InstanceNetworkInterface attached = customer();
        Instance instance = protectedInstance(attached);
        when(vpcNetworks.restoreInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.of("eth2"));

        manager.restoreAttachedInterface(instance, attached, List.of(customerGroup()), Map.of());

        InOrder order = inOrder(firewall);
        order.verify(firewall).runInNamespace(eq("helper-1"), contains("-A guest-in-eth2 -j DROP\n"), anyInt());
        order.verify(firewall).attachDevice(any(), any(), eq("eth2"), any());

        manager.restoreAttachedInterface(instance, attached, List.of(customerGroup()), Map.of());

        verify(firewall).attachDevice(any(), any(), any(), any());
        verify(vpcNetworks).detachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aGuestWithoutTheServiceOrWithTheSettingOffHasNoneLoaded() {
        Ec2ContainerManager manager = isolatedManager(true);
        assertEquals(Optional.empty(), plug(manager));
        verify(docker, never()).copyArchiveFromContainerCmd(any(), any());
        guestHolds("*filter\n-A INPUT -i eth1 -j DROP\nCOMMIT\n");
        verify(firewall, never()).runInNamespace(any(), any(), anyInt());
        guestEnables(false);
        when(firewall.runInNamespace(any(), anyString(), anyInt())).thenReturn(new ContainerExec.Result(0, "", "", false));
        assertEquals(Optional.empty(), plug(manager));
        verify(firewall).runInNamespace("helper-1", GuestIptables.unload("eth3"), 60);
        verify(firewall, never()).runInNamespace(any(), contains("iptables-restore"), anyInt());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "*filter\n-A INPUT -i eth1 -p tcp -j ACCEPT\n"})
    void anEnabledServiceWithoutAWholeFileFailsTheAttachmentAndNothingOpens(String rules) {
        Ec2ContainerManager manager = isolatedManager(true);
        guestHolds(rules);
        when(firewall.runInNamespace(any(), anyString(), anyInt())).thenReturn(new ContainerExec.Result(0, "", "", false));
        InstanceNetworkInterface attached = customer();
        when(vpcNetworks.attachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.of("eth3"));

        assertThrows(IllegalStateException.class, () -> manager.plugNetworkInterfaceOrFail(protectedInstance(attached), attached,
                List.of(customerGroup()), Map.of()));

        verify(firewall, never()).attachDevice(any(), any(), any(), any());
        verify(vpcNetworks).detachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any());
    }

    @Test
    void theDeviceIsClosedBeforeDockerAddsItAndUntilDockerHasRemovedIt() {
        Ec2ContainerManager manager = isolatedManager(true);
        InstanceNetworkInterface attached = customer();
        Instance instance = protectedInstance(attached);
        when(vpcNetworks.attachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.of("eth2"));

        assertEquals(Optional.empty(), manager.plugNetworkInterface(instance, attached, List.of(customerGroup()), Map.of()));
        manager.unplugNetworkInterface(instance, attached);

        InOrder order = inOrder(firewall, vpcNetworks);
        order.verify(firewall).expectDevice("eni-0primary", "eni-0customer");
        order.verify(vpcNetworks).attachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any(), any(), any());
        order.verify(firewall).attachDevice(any(), any(), any(), any());
        order.verify(firewall).detachDevice("eni-0primary", "eni-0customer");
        order.verify(vpcNetworks).detachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any());
        order.verify(firewall).settleDevices("eni-0primary", "eni-0customer");
    }

    /** Catches: a device that stays in the instance for good, as its interface is free and nobody detaches it again. */
    @Test
    void aDeviceIsRemovedAlsoWhenTheRulesWithoutItCannotBeWritten() {
        Ec2ContainerManager manager = isolatedManager(true);
        InstanceNetworkInterface attached = customer();
        doThrow(new IllegalStateException("refused")).when(firewall).detachDevice(any(), any());

        manager.unplugNetworkInterface(protectedInstance(attached), attached);

        verify(vpcNetworks).detachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any());
        verify(firewall).settleDevices("eni-0primary", "eni-0customer");
    }

    @Test
    void aDeviceThatCannotBeClosedIsNotAdded() {
        Ec2ContainerManager manager = isolatedManager(true);
        InstanceNetworkInterface attached = customer();
        doThrow(new IllegalStateException("nft failed")).when(firewall).expectDevice(any(), any());

        assertEquals(Optional.of("nft failed"), manager.plugNetworkInterface(protectedInstance(attached), attached,
                List.of(customerGroup()), Map.of()));

        verify(vpcNetworks, never()).attachInterfaceAcrossAddressSpaces(any(), any(), any(), any(),
                any(), any(), any(), any());
        verify(firewall).settleDevices("eni-0primary", "eni-0customer");
        assertEquals("nft failed", assertThrows(IllegalStateException.class, () -> manager.plugNetworkInterfaceOrFail(
                protectedInstance(attached), attached, List.of(customerGroup()), Map.of())).getMessage());
    }

    @Test
    void aDeviceThatIsNotAddedOrCannotBeRemovedIsSettled() {
        Ec2ContainerManager manager = isolatedManager(true);
        InstanceNetworkInterface attached = customer();
        Instance instance = protectedInstance(attached);
        when(vpcNetworks.attachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(Optional.empty());

        assertTrue(manager.plugNetworkInterface(instance, attached, List.of(customerGroup()), Map.of()).isPresent());
        verify(firewall).settleDevices("eni-0primary", "eni-0customer");

        doThrow(new IllegalStateException("busy")).when(vpcNetworks)
                .detachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any());
        assertEquals(Optional.of("busy"), manager.unplugNetworkInterface(instance, attached));
        verify(firewall, times(2)).settleDevices("eni-0primary", "eni-0customer");
    }

    /** Catches: an attachment that stays although its device is gone, as the instance refuses its routes. */
    @Test
    void aRemovedDeviceIsGoneAlsoWhenTheInstanceStaysClosed() {
        Ec2ContainerManager manager = isolatedManager(true);
        InstanceNetworkInterface attached = customer();
        doThrow(new IllegalStateException("refused")).when(firewall).detachDevice(any(), any());
        doThrow(new IllegalStateException("refused")).when(firewall).settleDevices(any(), any());

        assertEquals(Optional.empty(), manager.unplugNetworkInterface(protectedInstance(attached), attached));

        verify(vpcNetworks).detachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any());
    }

    /** Catches: an attachment that never ends, as the container that had its device is gone. */
    @Test
    void aDeviceThatWentWithItsContainerIsNoLongerThere() {
        Ec2ContainerManager manager = isolatedManager(true);
        InstanceNetworkInterface attached = customer();
        doThrow(new NotFoundException("No such container")).when(vpcNetworks)
                .detachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any());

        assertEquals(Optional.empty(), manager.unplugNetworkInterface(protectedInstance(attached), attached));
    }

    @Test
    void aDeviceDockerMayStillAddStaysClosedUntilTheInterfaceIsDetached() {
        Ec2ContainerManager manager = isolatedManager(true);
        InstanceNetworkInterface attached = customer();
        Instance instance = protectedInstance(attached);
        when(vpcNetworks.attachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new AttachedDeviceUnconfirmedException("vpc-net", new IllegalStateException("Read timed out")));

        assertEquals(Optional.of("Docker does not confirm that the namespace is off vpc-net: Read timed out"),
                manager.plugNetworkInterface(instance, attached, List.of(customerGroup()), Map.of()));
        verify(firewall).expectDevice("eni-0primary", "eni-0customer");
        verify(firewall, never()).settleDevices(any(), any());

        doThrow(new AttachedDeviceUnconfirmedException("vpc-net", new IllegalStateException("Read timed out")))
                .doNothing().when(vpcNetworks)
                .detachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any());
        manager.unplugNetworkInterface(instance, attached);
        verify(firewall, never()).settleDevices(any(), any());

        manager.unplugNetworkInterface(instance, attached);
        InOrder order = inOrder(firewall, vpcNetworks);
        order.verify(vpcNetworks, times(2)).detachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any());
        order.verify(firewall).settleDevices("eni-0primary", "eni-0customer");
    }

    @Test
    void afterARestartTheDeviceGetsItsPolicyBackOrIsRemoved() {
        Ec2ContainerManager manager = isolatedManager(true);
        InstanceNetworkInterface attached = customer();
        Instance instance = protectedInstance(attached);
        when(vpcNetworks.restoreInterfaceAcrossAddressSpaces(REGION, "vpc-customer", "subnet-customer", "helper-1",
                "172.31.5.9", MAC, "222222222222")).thenReturn(Optional.of("eth2"));

        manager.restoreAttachedInterface(instance, attached, List.of(customerGroup()), Map.of());

        verify(firewall).attachDevice(eq("eni-0primary"), any(), eq("eth2"), eq(Map.of()));
        verify(vpcNetworks, never()).detachInterfaceAcrossAddressSpaces(any(), any(), any(), any(), any(), any());

        Ec2ContainerManager off = isolatedManager(false);
        off.restoreAttachedInterface(instance, attached, List.of(customerGroup()), Map.of());
        verify(vpcNetworks).detachInterfaceAcrossAddressSpaces(REGION, "vpc-customer", "helper-1", "172.31.5.9", MAC, "222222222222");
        verify(firewall).attachDevice(any(), any(), any(), any());
        verify(firewall).settleDevices("eni-0primary", "eni-0customer");
    }

    @Test
    void aSecondInterfaceInAVpcTheNamespaceAlreadyHoldsStaysRecordOnly() {
        Ec2ContainerManager manager = manager();
        InstanceNetworkInterface sameVpc = device("eni-0second", 1, "vpc-home", "subnet-home", "10.1.0.11", MAC);
        InstanceNetworkInterface customer = customer();
        InstanceNetworkInterface customerTwo = device("eni-0third", 2, "vpc-customer", "subnet-customer",
                "172.31.5.10", "02:33:33:33:33:33");

        assertTrue(manager.plugNetworkInterface(instanceWith(primary(), sameVpc), sameVpc).orElseThrow()
                .contains("one endpoint per network"));
        assertTrue(manager.plugNetworkInterface(instanceWith(primary(), customer, customerTwo), customerTwo)
                .orElseThrow().contains("one endpoint per network"));
        verify(vpcNetworks, never()).attachInterface(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());
    }

    @Test
    void anInstanceWithoutAContainerOrNetworksKeepsTheInterfaceRecordOnly() {
        Ec2ContainerManager manager = manager();
        InstanceNetworkInterface attached = customer();
        Instance mockMode = instanceWith(primary(), attached);
        mockMode.setDockerContainerId(null);

        assertTrue(manager.plugNetworkInterface(mockMode, attached).isPresent());
        when(vpcNetworks.enabled()).thenReturn(false);
        assertTrue(manager.plugNetworkInterface(instanceWith(primary(), attached), attached).isPresent());
        verify(vpcNetworks, never()).attachInterface(anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());
    }

    @Test
    void aRefusedPlugIsReportedAndTheAttachmentStands() {
        Ec2ContainerManager manager = manager();
        InstanceNetworkInterface attached = customer();
        when(vpcNetworks.attachInterface(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("endpoint MACs need Docker Engine 25 or later"));

        assertEquals(Optional.of("endpoint MACs need Docker Engine 25 or later"),
                manager.plugNetworkInterface(instanceWith(primary(), attached), attached));
        doReturn(Optional.empty()).when(vpcNetworks).attachInterface(any(), any(), any(), any(), any(), any(), any());
        assertTrue(manager.plugNetworkInterface(instanceWith(primary(), attached), attached).orElseThrow()
                .contains("not on a VPC network"));
        when(vpcNetworks.attachInterface(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException());
        assertEquals(Optional.of("IllegalStateException"),
                manager.plugNetworkInterface(instanceWith(primary(), attached), attached));
    }
}
