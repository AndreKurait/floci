package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.command.CreateNetworkResponse;
import com.github.dockerjava.api.command.DisconnectFromNetworkCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.ListNetworksCmd;
import com.github.dockerjava.api.command.RemoveNetworkCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ContainerNetworkSettings;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.DockerNetworkSubnets;
import io.floci.aws.core.common.docker.DockerUnavailableException;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.services.ec2.ContainerNetworkReachability;
import io.floci.aws.services.ec2.Ec2ContainerManager;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.TestTime;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VpcNetworkManagerTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";
    private static final Duration NETWORK_REMOVAL_RETRY_DELAY = Duration.ofSeconds(2);

    private DockerClient docker;
    private EmulatorConfig config;
    private VpcNetworkManager manager;
    private List<Network> existingNetworks;
    private List<String> removedNetworks;

    @BeforeEach
    void setUp() {
        existingNetworks = new ArrayList<>();
        removedNetworks = new ArrayList<>();
        docker = mock(DockerClient.class);
        config = StateDirectories.config();
        when(config.port()).thenReturn(4650);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().ec2().mock()).thenReturn(false);
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(true);
        when(config.services().ec2().vpcNetworks().fallbackPool()).thenReturn("10.240.0.0/12");
        when(config.services().ec2().vpcNetworks().fallbackPrefixLength()).thenReturn(16);
        when(config.services().ec2().vpcNetworks().reconcileOnStartup()).thenReturn(true);
        when(config.services().ec2().vpcNetworks().driver()).thenReturn("bridge");
        when(config.docker().extraLabels()).thenReturn(List.of());
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());

        ListNetworksCmd list = mock(ListNetworksCmd.class, RETURNS_SELF);
        when(list.exec()).thenAnswer(invocation -> List.copyOf(existingNetworks));
        when(docker.listNetworksCmd()).thenReturn(list);

        // Inspect resolves against the same fixture list, so a network with live endpoints can be
        // told apart from one that does not exist yet.
        when(docker.inspectNetworkCmd()).thenAnswer(listCall -> {
            InspectNetworkCmd inspect = mock(InspectNetworkCmd.class);
            String[] requested = new String[1];
            when(inspect.withNetworkId(anyString())).thenAnswer(call -> {
                requested[0] = call.getArgument(0);
                return inspect;
            });
            when(inspect.exec()).thenAnswer(call -> existingNetworks.stream()
                    .filter(n -> n.getId().equals(requested[0]) || n.getName().equals(requested[0]))
                    .findFirst()
                    .orElseThrow(() -> new NotFoundException("no such network")));
            return inspect;
        });

        CreateNetworkCmd create = mock(CreateNetworkCmd.class, RETURNS_SELF);
        when(create.exec()).thenReturn(new CreateNetworkResponse());
        when(docker.createNetworkCmd()).thenReturn(create);

        ListContainersCmd containers = mock(ListContainersCmd.class, RETURNS_SELF);
        when(containers.exec()).thenReturn(List.of());
        when(docker.listContainersCmd()).thenReturn(containers);

        ConnectToNetworkCmd connect = mock(ConnectToNetworkCmd.class, RETURNS_SELF);
        when(docker.connectToNetworkCmd()).thenReturn(connect);

        when(docker.disconnectFromNetworkCmd())
                .thenReturn(mock(DisconnectFromNetworkCmd.class, RETURNS_SELF));

        when(docker.removeNetworkCmd(anyString())).thenAnswer(invocation -> {
            removedNetworks.add(invocation.getArgument(0));
            return mock(RemoveNetworkCmd.class, RETURNS_SELF);
        });

        manager = new VpcNetworkManager(config, docker);
    }

    @Test
    void resetRemovesOnlyOwnedNetworksAcrossAddressModesAndAliases() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("alpha"));
        when(config.services().ec2().vpcNetworks().reconcileOnStartup()).thenReturn(false);
        Map<String, String> nativeLabels = bothLabels("vpc-native", "alpha/4650");
        nativeLabels.put(VpcNetworkManager.ADDRESS_SPACE_LABEL, "native-ipv4");
        existingNetwork("native-owned", "10.1.0.0/16", nativeLabels);
        existingNetwork("legacy-owned", "10.2.0.0/16", bothLabels("vpc-old", "alpha/4650"));
        existingNetwork("floci-aws-alpha-vpc-4650-us-east-1-vpc-upgrade", "10.3.0.0/16",
                preUpgradeLabels("vpc-upgrade", "alpha"));
        existingNetwork("foreign-namespace", "10.4.0.0/16", bothLabels("vpc-foreign", "beta/4650"));
        existingNetwork("foreign-port", "10.5.0.0/16", bothLabels("vpc-port", "alpha/4620"));
        Map<String, String> conflicting = bothLabels("vpc-conflict", "alpha/4650");
        conflicting.put("floci_vpc_owner_port", "beta/4650");
        existingNetwork("conflicting-owner", "10.6.0.0/16", conflicting);
        existingNetwork("user-network", "10.7.0.0/16", Map.of());
        List<String> left = new ArrayList<>();
        manager.setIpv6RouterLeaves((network, name) -> left.add(name));

        manager.resetNetworks();

        assertEquals(removedNetworks, left, "the IPv6 router leaves each, as a later one can have the same name");

        assertEquals(List.of("native-owned", "legacy-owned",
                "floci-aws-alpha-vpc-4650-us-east-1-vpc-upgrade"), removedNetworks);
    }

    @Test
    void aClosedAccountsNetworkIsKeptOnlyWhileDockerRefusesToRemoveIt() {
        String closed = manager.networkName(OTHER_ACCOUNT, REGION, "vpc-1");
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareVpc(OTHER_ACCOUNT, REGION, "vpc-1", "10.1.0.0/16");
        manager.declareSubnet(OTHER_ACCOUNT, REGION, "vpc-1", "subnet-a", "10.1.1.0/24");
        String address = manager.allocatePrivateIp(OTHER_ACCOUNT, REGION, "subnet-a").orElseThrow();
        assertTrue(manager.attach(OTHER_ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isPresent());
        RemoveNetworkCmd removal = mock(RemoveNetworkCmd.class);
        when(docker.removeNetworkCmd(closed)).thenReturn(removal);
        doThrow(new ConflictException("still attached")).doNothing().when(removal).exec();

        assertThrows(ConflictException.class, () -> manager.purgeAccount(OTHER_ACCOUNT));
        assertTrue(manager.effectiveVpcCidr(OTHER_ACCOUNT, REGION, "vpc-1").isPresent());

        manager.purgeAccount(OTHER_ACCOUNT);

        verify(removal, times(2)).exec();
        assertTrue(manager.effectiveVpcCidr(OTHER_ACCOUNT, REGION, "vpc-1").isEmpty());
        assertTrue(manager.effectiveSubnetCidr(OTHER_ACCOUNT, REGION, "subnet-a").isEmpty());
        assertTrue(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").isPresent());
        verify(docker, never()).removeNetworkCmd(manager.networkName(ACCOUNT, REGION, "vpc-1"));
    }

    @Test
    void theIpv6RouterLeavesANetworkBeforeItIsRemoved() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        String name = manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).orElseThrow();
        List<String> left = new ArrayList<>();
        manager.setIpv6RouterLeaves((network, itsName) -> {
            assertEquals(List.of(), removedNetworks);
            left.add(itsName);
        });
        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");
        assertEquals(List.of(name), left);
        assertEquals(List.of(name), removedNetworks);
    }

    @Test
    void resetClearsPlansLeasesAndPreviousRunNetworksAfterRemoval() {
        existingNetwork("previous", "10.0.0.0/16", bothLabels("vpc-1", "4650"));
        manager.reconcileOrphans((region, vpc) -> Set.of(ACCOUNT));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String first = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        manager.resetNetworks();

        assertEquals(List.of("previous"), removedNetworks);
        assertTrue(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").isEmpty());
        assertTrue(manager.effectiveSubnetCidr(ACCOUNT, REGION, "subnet-a").isEmpty());
        existingNetworks.clear();
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        assertEquals(first, manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow());
        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");
        assertEquals(List.of("previous"), removedNetworks, "reset must discard previous-run ownership too");
    }

    @Test
    void resetRemovalFailurePreservesPlansAndLeasesForRetry() {
        existingNetwork("owned", "10.0.0.0/16", bothLabels("vpc-1", "4650"));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String allocated = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        RemoveNetworkCmd removal = mock(RemoveNetworkCmd.class);
        when(docker.removeNetworkCmd("owned")).thenReturn(removal);
        ConflictException failure = new ConflictException("still attached");
        doThrow(failure).doNothing().when(removal).exec();

        assertEquals(failure, assertThrows(ConflictException.class, manager::resetNetworks));
        assertEquals("10.0.0.0/16", manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").orElseThrow());
        assertNotEquals(allocated, manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow());

        manager.resetNetworks();

        verify(removal, times(2)).exec();
        assertTrue(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").isEmpty());
    }

    @Test
    void resetListingFailurePreservesRecordsInsteadOfReportingCompletion() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        IllegalStateException failure = new IllegalStateException("daemon unavailable");
        when(docker.listNetworksCmd().exec()).thenThrow(failure);

        assertEquals(failure, assertThrows(IllegalStateException.class, manager::resetNetworks));
        assertEquals("10.0.0.0/16", manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").orElseThrow());
        assertEquals("10.0.1.0/24", manager.effectiveSubnetCidr(ACCOUNT, REGION, "subnet-a").orElseThrow());
    }

    /** Floci runs without Docker, too, and has then made no network a reset could leave behind. */
    @Test
    void resetWithoutADockerDaemonClearsThePlansUnlessItWouldForgetANetwork() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        ListNetworksCmd list = docker.listNetworksCmd();
        RuntimeException unreachable = new RuntimeException(new DockerUnavailableException("no daemon"));
        doThrow(unreachable).when(list).exec();

        manager.resetNetworks();

        assertTrue(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").isEmpty());

        doAnswer(invocation -> List.copyOf(existingNetworks)).when(list).exec();
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        assertEquals(address, manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow());
        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isPresent());
        doThrow(unreachable).when(list).exec();

        assertSame(unreachable, assertThrows(RuntimeException.class, manager::resetNetworks));
        assertTrue(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").isPresent());
    }

    @Test
    void resetToleratesAnAlreadyRemovedOwnedNetwork() {
        existingNetwork("owned", "10.0.0.0/16", bothLabels("vpc-1", "4650"));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        when(docker.removeNetworkCmd("owned")).thenThrow(new NotFoundException("already removed"));

        manager.resetNetworks();

        assertTrue(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").isEmpty());
    }

    @Test
    void resetDisconnectsTheCurrentOwnedNetworkEndpoints() {
        existingNetwork("owned", "10.0.0.0/16", bothLabels("vpc-1", "4650"),
                Map.of("floci-container", new Network.ContainerNetworkConfig()));

        manager.resetNetworks();

        verify(docker.disconnectFromNetworkCmd()).withNetworkId("owned");
        verify(docker.disconnectFromNetworkCmd()).withContainerId("floci-container");
        assertEquals(List.of("owned"), removedNetworks);
    }

    @Test
    void resetWithoutNetworksDoesNotContactDocker() {
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(false);

        manager.resetNetworks();

        verifyNoInteractions(docker);
    }

    // Catches: a VPC's network whose range is not its VPC's from the moment it exists, or stays it after the network
    // is removed, when Docker may hand the range to another VPC's network.
    @Test
    void aVpcsNetworkRangeIsItsVpcsWhileTheNetworkExists() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-owned-range", "10.213.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-owned-range", "subnet-owned-range", "10.213.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-owned-range").orElseThrow();

        manager.attach(ACCOUNT, REGION, "vpc-owned-range", "subnet-owned-range", "container-1", address);

        assertEquals(Optional.of(new VpcNetworkOwner(ACCOUNT, REGION, "vpc-owned-range")),
                DockerNetworkSubnets.PROCESS.ownerOf(address));

        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-owned-range");

        assertEquals(List.of(manager.networkName(ACCOUNT, REGION, "vpc-owned-range")), removedNetworks);
        assertEquals(Optional.empty(), DockerNetworkSubnets.PROCESS.ownerOf(address));
    }

    // Catches: a VPC's planned range recorded as its network's where VPCs plan the same one in address spaces of their
    // own; and what Docker routes for a VPC staying its own after its network went, which is removed by its id.
    @Test
    void inAnAddressSpaceOfItsOwnOnlyWhatDockerRoutesIsItsVpcsUntilTheNetworkGoes() {
        enableAddressSpaceIsolation();
        String account = "111111111111";
        manager.declareVpc(account, REGION, "vpc-native-owned", "10.217.0.0/16");
        String name = manager.networkNameFor(account, REGION, "vpc-native-owned").orElseThrow();
        createdNativeNetwork(name, "native-owned-id", "172.29.0.0/16");

        manager.attachContainerHoldingAddress(account, REGION, "vpc-native-owned", "helper-1");

        assertEquals(Optional.of(new VpcNetworkOwner(account, REGION, "vpc-native-owned")),
                DockerNetworkSubnets.PROCESS.ownerOf("172.29.0.5"));
        assertEquals(Optional.empty(), DockerNetworkSubnets.PROCESS.ownerOf("10.217.0.5"));

        manager.deleteVpcNetwork(account, REGION, "vpc-native-owned");

        assertEquals(List.of("native-owned-id"), removedNetworks);
        assertEquals(Optional.empty(), DockerNetworkSubnets.PROCESS.ownerOf("172.29.0.5"));
    }

    @Test
    void aNativeNetworkOfAPreviousRunIsItsVpcsUntilItGoes() {
        enableAddressSpaceIsolation();
        String account = "111111111111";
        Map<String, String> labels = bothLabels("vpc-native-kept", "4650");
        labels.put(VpcNetworkManager.ADDRESS_SPACE_LABEL, "native-ipv4");
        labels.put("io.floci.account", account);
        existingNetwork("native-kept", "172.30.0.0/16", labels);
        when(existingNetworks.getLast().getId()).thenReturn("native-kept-id");

        manager.reconcileOrphans((region, vpcId) -> Set.of(account));
        manager.declareVpc(account, REGION, "vpc-native-kept", "10.0.0.0/16");

        assertEquals(Optional.of(new VpcNetworkOwner(account, REGION, "vpc-native-kept")),
                DockerNetworkSubnets.PROCESS.ownerOf("172.30.0.5"));

        manager.deleteVpcNetwork(account, REGION, "vpc-native-kept");

        assertEquals(List.of("native-kept-id"), removedNetworks);
        assertEquals(Optional.empty(), DockerNetworkSubnets.PROCESS.ownerOf("172.30.0.5"));
    }

    // Catches: after a port change, a second network of the range that the VPC's first one, with its instances, routes.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aVpcKeepsItsNetworkWhenTheApiPortChanges(boolean isolated, @TempDir Path state) {
        if (isolated) {
            enableAddressSpaceIsolation();
        }
        DockerClient volumes = StateDirectories.docker(new TreeMap<>());
        startedOn(state, 4650, volumes);
        manager.declareVpc("111111111111", REGION, "vpc-moved", "10.0.0.0/16");
        String name = manager.networkNameFor("111111111111", REGION, "vpc-moved").orElseThrow();
        createdNativeNetwork(name, "moved-id", isolated ? "172.26.0.0/16" : "10.0.0.0/16");
        assertTrue(attachedHelper("helper-1", "vpc-moved"));

        startedOn(state, 4651, volumes);
        manager.declareVpc("111111111111", REGION, "vpc-moved", "10.0.0.0/16");
        assertTrue(attachedHelper("helper-2", "vpc-moved"));

        assertEquals(Optional.of(name), manager.networkNameFor("111111111111", REGION, "vpc-moved"));
        assertTrue(VpcNetworkManager.isNativeNetwork(config, name));
        verify(docker.createNetworkCmd(), times(1)).exec();
        verify(docker.connectToNetworkCmd()).withContainerId("helper-2");

        manager.deleteVpcNetwork("111111111111", REGION, "vpc-moved");

        assertEquals(List.of(isolated ? "moved-id" : name), removedNetworks);
    }

    // Catches: a VPC network that a Floci with EC2's records alone in its state directory no longer takes after its API
    // port changed.
    @Test
    void aVpcKeepsItsNetworkOnANewPortWhenEc2AloneHasItsRecordsInTheDirectory(@TempDir Path state) {
        enableAddressSpaceIsolation();
        DockerClient volumes = StateDirectories.docker(new TreeMap<>());
        for (int port : List.of(4650, 4651)) {
            when(config.port()).thenReturn(port);
            StateDirectories.startMixed(state, config, "memory", Map.of("ec2", "persistent"), volumes);
            manager = new VpcNetworkManager(config, docker);
            manager.declareVpc("111111111111", REGION, "vpc-moved", "10.0.0.0/16");
            if (port == 4650) {
                createdNativeNetwork(manager.networkNameFor("111111111111", REGION, "vpc-moved").orElseThrow(),
                        "moved-id", "172.26.0.0/16");
            }
            assertTrue(attachedHelper("helper-" + port, "vpc-moved"));
        }

        verify(docker.createNetworkCmd(), times(1)).exec();
        verify(docker.connectToNetworkCmd()).withContainerId("helper-4651");
    }

    // Catches: an update of Floci that refuses the networks its state directory has no label on yet.
    @Test
    void aNativeNetworkFromBeforeTheStateDirectoryHadAnIdIsStillItsVpcs(@TempDir Path state) {
        enableAddressSpaceIsolation();
        manager.declareVpc("111111111111", REGION, "vpc-before", "10.0.0.0/16");
        String name = manager.networkNameFor("111111111111", REGION, "vpc-before").orElseThrow();
        createdNativeNetwork(name, "before-id", "172.26.0.0/16");
        assertTrue(attachedHelper("helper-1", "vpc-before"));

        startedOn(state, 4650, StateDirectories.docker(new TreeMap<>()));
        manager.declareVpc("111111111111", REGION, "vpc-before", "10.0.0.0/16");
        assertTrue(attachedHelper("helper-2", "vpc-before"));

        verify(docker.createNetworkCmd(), times(1)).exec();
        verify(docker.connectToNetworkCmd()).withContainerId("helper-2");
    }

    // Catches: a Floci that takes, or removes for its other range, the network of one that left its port. Both have the
    // default VPC of a region under the same ID.
    @ParameterizedTest
    @CsvSource({"false,10.0.0.0/16", "false,172.20.0.0/16", "true,172.20.0.0/16"})
    void theNetworkOfAFlociThatLeftThisPortStaysThatOnes(boolean isolated, String subnet, @TempDir Path directory) {
        if (isolated) {
            enableAddressSpaceIsolation();
        }
        Path other = directory.resolve("other");
        assertTrue(other.toFile().mkdir());
        DockerClient volumes = StateDirectories.docker(new TreeMap<>());
        startedOn(other, 4650, volumes);
        manager.declareVpc("111111111111", REGION, "vpc-default", "10.0.0.0/16");
        String name = manager.networkNameFor("111111111111", REGION, "vpc-default").orElseThrow();
        createdNativeNetwork(name, "other-id", subnet);
        assertTrue(attachedHelper("helper-1", "vpc-default"));
        StateDirectories.start(other, null, 4651, volumes);

        StateDirectories.startInMemory(directory, 4650, volumes);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        manager = new VpcNetworkManager(config, docker);
        manager.reconcileOrphans((region, vpcId) -> Set.of());
        manager.declareVpc("111111111111", REGION, "vpc-default", "10.0.0.0/16");
        assertEquals(Optional.of(name), manager.networkNameFor("111111111111", REGION, "vpc-default"));
        try {
            assertFalse(attachedHelper("helper-2", "vpc-default"));
            assertFalse(isolated, "an address space of its own has no other network to fall back to");
        } catch (IllegalStateException refused) {
            assertTrue(isolated, refused.getMessage());
        }
        manager.deleteVpcNetwork("111111111111", REGION, "vpc-default");

        verify(docker.createNetworkCmd(), times(1)).exec();
        verify(docker.connectToNetworkCmd(), never()).withContainerId("helper-2");
        assertEquals(List.of(), removedNetworks);
    }

    // Catches: the default VPC, which has one network name for every state directory, taking the network from under an
    // instance that another one keeps, as it makes the network on its own range or deletes the VPC.
    @ParameterizedTest
    @CsvSource({"10.217.0.0/16, true", "10.217.0.0/16, false", "10.9.0.0/16, true", "10.9.0.0/16, false"})
    void theDefaultVpcsNetworkStaysWithTheStoppedInstanceOfAnotherStateDirectory(String range, boolean anothers) {
        String name = manager.networkName(ACCOUNT, REGION, "vpc-default");
        existingNetwork(name, range, bothLabels("vpc-default", "4650"));
        containersOn(Map.of(name, anothers ? Map.of(ContainerStorageHelper.STATE_LABEL, "0".repeat(32))
                : Map.of(ContainerStorageHelper.OWNER_LABEL, "4650")));
        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.217.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-default", "subnet-default", "10.217.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default").orElseThrow();

        manager.attach(ACCOUNT, REGION, "vpc-default", "subnet-default", "container-1", address);
        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-default");

        assertEquals(anothers, removedNetworks.isEmpty(), removedNetworks::toString);
        assertEquals(Optional.empty(), DockerNetworkSubnets.PROCESS.ownerOf(address));
    }

    // Catches: a run in memory that takes the network of an instance that seed files name with its VPC or its account, so
    // Docker never starts the instance again.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theNetworkOfAnInstanceThatSeedFilesNameOutlivesItsVpcAndItsAccount(boolean closedAccount) {
        String seeded = manager.networkName(ACCOUNT, REGION, "vpc-seeded");
        String own = manager.networkName(ACCOUNT, REGION, "vpc-own");
        existingNetwork(seeded, "10.218.0.0/16", bothLabels("vpc-seeded", "4650"));
        existingNetwork(own, "10.219.0.0/16", bothLabels("vpc-own", "4650"));
        containersOn(Map.of(seeded, Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, "i-seeded"),
                own, Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, "i-own")));
        manager.seeded(Set.of("i-seeded"));
        manager.reconcileOrphans((region, vpcId) -> Set.of(ACCOUNT));
        manager.declareVpc(ACCOUNT, REGION, "vpc-seeded", "10.218.0.0/16");
        manager.declareVpc(ACCOUNT, REGION, "vpc-own", "10.219.0.0/16");

        if (closedAccount) {
            manager.purgeAccount(ACCOUNT);
        } else {
            manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-seeded");
            manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-own");
        }

        assertEquals(List.of(own), removedNetworks);
        assertEquals(Optional.empty(), manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-seeded"));
    }

    /** Docker lists a container with these labels on each of the networks, and none on the others. */
    private void containersOn(Map<String, Map<String, String>> labelsByNetwork) {
        when(docker.listContainersCmd()).thenAnswer(listing -> {
            ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
            when(list.exec()).thenReturn(List.of());
            labelsByNetwork.forEach((network, labels) ->
                    when(list.withNetworkFilter(List.of(network))).thenAnswer(asked -> {
                        Container container = mock(Container.class);
                        when(container.getLabels()).thenReturn(labels);
                        when(list.exec()).thenReturn(List.of(container));
                        return list;
                    }));
            return list;
        });
    }

    // Catches: a start on the same port after which an instance another state directory keeps cannot start any more, as
    // the network it is on is gone; or one that keeps the range of a network nothing is on.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aNetworkStaysWithTheStoppedInstanceOfAnotherStateDirectory(boolean reset) {
        existingNetwork("with-instance", "10.1.0.0/16", bothLabels("vpc-1", "4650"));
        existingNetwork("without-instance", "10.2.0.0/16", bothLabels("vpc-2", "4650"));
        existingNetwork("with-leftover", "10.3.0.0/16", bothLabels("vpc-3", "4650"));
        containersOn(Map.of(
                "with-instance", Map.of(ContainerStorageHelper.STATE_LABEL, "0".repeat(32)),
                "with-leftover", Map.of(ContainerStorageHelper.OWNER_LABEL, "4650")));

        if (reset) {
            manager.resetNetworks();
        } else {
            manager.reconcileOrphans((region, vpcId) -> Set.of());
        }

        assertEquals(List.of("without-instance", "with-leftover"), removedNetworks);
    }

    // Catches: a reset in memory that takes the network of an instance that seed files name, or gives its address to a new
    // one. The instance has no state label when an earlier version created it.
    @Test
    void aResetLeavesTheNetworkAndTheAddressOfAnInstanceThatSeedFilesName() {
        String network = manager.networkName(ACCOUNT, REGION, "vpc-default");
        existingNetwork(network, "10.221.0.0/16", bothLabels("vpc-default", "4650"));
        existingNetwork("own", "10.2.0.0/16", bothLabels("vpc-2", "4650"));
        Container seeded = onNetwork(network, "10.221.1.10", "",
                Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, "i-seeded"));
        when(docker.listContainersCmd()).thenAnswer(listing -> {
            ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
            when(list.exec()).thenReturn(List.of());
            when(list.withNetworkFilter(List.of(network))).thenAnswer(asked -> {
                when(list.exec()).thenReturn(List.of(seeded));
                return list;
            });
            return list;
        });
        manager.seeded(Set.of("i-seeded"));

        manager.resetNetworks();
        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.221.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-default", "subnet-default", "10.221.1.0/24");

        assertEquals(List.of("own"), removedNetworks);
        assertEquals(Optional.of("10.221.1.11"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default"));
    }

    // Catches: an instance, a router or a prefix that is given the address of a container another state directory made on
    // the default VPC's network, so Docker refuses it or never starts the other one again. With the VPC on record, as
    // after an earlier start on this directory, and without.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAddressOfAnotherStateDirectoryIsNotGivenOut(boolean onRecord) {
        Map<String, String> other = Map.of(ContainerStorageHelper.STATE_LABEL, "0".repeat(32));
        String network = manager.networkName(ACCOUNT, REGION, "vpc-default");
        existingNetwork(network, "10.221.0.0/16", bothLabels("vpc-default", "4650"));
        ListContainersCmd list = listed(
                onNetwork(network, "10.221.0.2", "10.221.0.2", other),
                onNetwork(network, "10.221.1.10", "10.221.1.10", other),
                onNetwork(network, "10.221.1.11", "", other),
                onNetwork(network, null, "10.221.1.12", other),
                onNetwork(network, "10.221.1.13", "10.221.1.13", Map.of(ContainerStorageHelper.OWNER_LABEL, "4650")),
                onNetwork("bridge", null, "10.221.1.14", other),
                onNetwork(network, "10.221.1.230", "", other),
                mock(Container.class));

        manager.reconcileOrphans((region, vpcId) -> onRecord ? Set.of(ACCOUNT) : Set.of());
        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.221.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-default", "subnet-default", "10.221.1.0/24");

        assertEquals(List.of(), removedNetworks);
        assertEquals(Optional.of("10.221.1.13"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default"));
        assertEquals(Optional.of("10.221.1.14"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default"));
        assertFalse(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-default", "10.221.1.11"));
        assertEquals("[10.221.1.208/28]",
                manager.allocatePrefixes(ACCOUNT, REGION, "subnet-default", 1, Set.of()).toString());
        assertEquals(Optional.of("10.221.0.3"), attachedHolding(ACCOUNT, "vpc-default", "router"));
        verify(list, times(onRecord ? 1 : 2)).withShowAll(true);
        verify(list, times(onRecord ? 1 : 2)).withNetworkFilter(List.of(network));
    }

    // Catches: a new instance, with EC2 in memory, that takes the address of a stopped one which EC2's records in the
    // same directory name, so that one never starts again.
    @Test
    void anAddressOfARecordInTheDirectoryIsNotGivenOutWhileEc2IsInMemory(@TempDir Path state) {
        DockerClient volumes = StateDirectories.docker(new TreeMap<>());
        Map<String, String> ec2 = Map.of(ContainerStorageHelper.SERVICE_LABEL, "ec2");
        startedOn(state, 4650, volumes);
        Map<String, String> onRecord = new HashMap<>(ec2);
        onRecord.putAll(FlociOwnership.labels(config, ec2));
        StateDirectories.startMixed(state, config, "memory", Map.of("redshift", "persistent"), volumes);
        Map<String, String> ours = new HashMap<>(ec2);
        ours.putAll(FlociOwnership.labels(config, ec2));
        manager = new VpcNetworkManager(config, docker);
        String network = manager.networkName(ACCOUNT, REGION, "vpc-default");
        existingNetwork(network, "10.221.0.0/16", bothLabels("vpc-default", "4650"));
        listed(onNetwork(network, "10.221.1.10", "", onRecord), onNetwork(network, "10.221.1.11", "", ours));
        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.221.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-default", "subnet-default", "10.221.1.0/24");

        assertEquals(Optional.of("10.221.1.11"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default"));
    }

    // Catches: an instance launched into a full subnet, whose address comes from the subnet's records alone, that takes
    // the address of a stopped container of another state directory, so that one does not start again.
    @Test
    void anInstanceStaysOffTheNetworkRatherThanTakeAnAddressOfAnotherStateDirectory() {
        String network = manager.networkName(ACCOUNT, REGION, "vpc-default");
        existingNetwork(network, "10.223.0.0/16", bothLabels("vpc-default", "4650"));
        listed(onNetwork(network, "10.223.1.10", "", Map.of(ContainerStorageHelper.STATE_LABEL, "0".repeat(32))));
        InspectContainerCmd elsewhere = mock(InspectContainerCmd.class);
        when(elsewhere.exec()).thenReturn(mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS));
        when(docker.inspectContainerCmd("container-1")).thenReturn(elsewhere);
        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.223.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-default", "subnet-default", "10.223.1.0/24");

        assertEquals(Optional.empty(),
                manager.prepare(ACCOUNT, REGION, "vpc-default", "subnet-default", "10.223.1.10"));
        assertEquals(Optional.empty(),
                manager.attach(ACCOUNT, REGION, "vpc-default", "subnet-default", "container-1", "10.223.1.10"));
        verify(docker, never()).connectToNetworkCmd();
        assertEquals(Optional.of(network),
                manager.attach(ACCOUNT, REGION, "vpc-default", "subnet-default", "container-1", "10.223.1.11"));
    }

    // Catches: a Docker that fails to list the containers, which nothing but a debug line tells.
    @Test
    void theLogWarnsWhenDockerDoesNotTellTheAddressesOfOtherStateDirectories() {
        ListContainersCmd failing = mock(ListContainersCmd.class, RETURNS_SELF);
        when(failing.exec()).thenThrow(new InternalServerErrorException("timeout"));
        when(docker.listContainersCmd()).thenReturn(failing);
        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.224.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-default", "subnet-default", "10.224.1.0/24");
        List<Optional<String>> allocated = new ArrayList<>();

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(VpcNetworkManager.class,
                () -> allocated.add(manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default"))));

        assertEquals(List.of(Optional.of("10.224.1.10")), allocated);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains(manager.networkName(ACCOUNT, REGION, "vpc-default")),
                warnings.getFirst());
    }

    // Catches: a Docker that fails once to list the containers, after which the address of a stopped container of
    // another state directory is given out for as long as Floci runs; and an instance given one meanwhile that loses
    // it.
    @Test
    void theAddressesOfAnotherStateDirectoryAreKeptOnceDockerTellsThem() {
        ListContainersCmd list = defaultVpcWithAddressesDockerTellsLate("10.225.0.0/16", "10.225.1.0/24",
                "10.225.1.10", "10.225.1.11", "10.225.1.13");
        Optional<String> network = Optional.of(manager.networkName(ACCOUNT, REGION, "vpc-default"));

        // The record of an instance of this Floci, whose container has the ID the state directory had before.
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-default", "10.225.1.10"));
        assertEquals(Optional.of("10.225.1.11"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default"));
        assertEquals(Optional.of("10.225.1.12"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default"));
        assertEquals(Optional.of("10.225.1.14"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default"));
        assertEquals(network, manager.prepare(ACCOUNT, REGION, "vpc-default", "subnet-default", "10.225.1.11"));
        assertEquals(network,
                manager.attach(ACCOUNT, REGION, "vpc-default", "subnet-default", "container-1", "10.225.1.11"));

        manager.releasePrivateIp(ACCOUNT, REGION, "subnet-default", "10.225.1.10");
        manager.releasePrivateIp(ACCOUNT, REGION, "subnet-default", "10.225.1.11");
        assertTrue(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-default", "10.225.1.10"));
        assertFalse(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-default", "10.225.1.11"));
        verify(list, times(2)).exec();
    }

    // Catches: a router, which takes its address without a subnet, that is the first to ask after Docker has recovered.
    @Test
    void aRouterKeepsClearOfAnotherStateDirectoryOnceDockerTellsItsAddresses() {
        defaultVpcWithAddressesDockerTellsLate("10.226.0.0/16", "10.226.1.0/24", "10.226.0.2");

        assertEquals(Optional.of("10.226.1.10"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default"));
        assertEquals(Optional.of("10.226.0.3"), attachedHolding(ACCOUNT, "vpc-default", "router"));
    }

    // Catches: one network whose containers Docker does not list ending the sweep for those after it.
    @Test
    void aNetworkWhoseContainersCannotBeListedStaysAndTheOthersGo() {
        existingNetwork("unlisted", "10.1.0.0/16", bothLabels("vpc-1", "4650"));
        existingNetwork("orphan", "10.2.0.0/16", bothLabels("vpc-2", "4650"));
        ListContainersCmd failing = mock(ListContainersCmd.class, RETURNS_SELF);
        when(failing.exec()).thenThrow(new IllegalStateException("Docker is busy")).thenReturn(List.of());
        when(docker.listContainersCmd()).thenReturn(failing);

        manager.reconcileOrphans((region, vpcId) -> Set.of());

        assertEquals(List.of("orphan"), removedNetworks);
    }

    // Catches: a state directory that was moved, whose own containers have its former ID, that loses the addresses of
    // its instances and nodes, or is told to remove them.
    @Test
    void aMovedStateDirectoryTakesBackTheAddressesItsRecordsName(@TempDir Path moved) {
        startedOn(moved, 4650, StateDirectories.docker(new TreeMap<>()));
        String network = manager.networkName(ACCOUNT, REGION, "vpc-default");
        String formerState = "1".repeat(32);
        listed(onNetwork(network, "10.222.1.10", "10.222.1.10",
                        Map.of(ContainerStorageHelper.STATE_LABEL, formerState)),
                onNetwork(network, "10.222.1.11", "", Map.of(ContainerStorageHelper.STATE_LABEL, formerState)));
        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.222.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-default", "subnet-default", "10.222.1.0/24");

        List<String> said = LogCapture.formattedFromThisThread(FlociOwnership.class, () -> {
            assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-default", "10.222.1.10"));
            assertFalse(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-default", "10.222.1.11"));
        });
        assertEquals(List.of(), said, "a record names the container");
        assertFalse(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-default", "10.222.1.10"));
        assertEquals(Optional.of("10.222.1.12"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-default"));
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-default", "10.222.1.11"));
        for (String address : List.of("10.222.1.10", "10.222.1.11")) {
            manager.releasePrivateIp(ACCOUNT, REGION, "subnet-default", address);
            assertTrue(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-default", address), address);
        }
    }

    private ListContainersCmd listed(Container... containers) {
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(list.exec()).thenReturn(List.of(containers));
        when(docker.listContainersCmd()).thenReturn(list);
        return list;
    }

    /**
     * The default VPC on its network, which stopped containers of another state directory are on at these addresses:
     * Docker fails the first time it is asked for its containers.
     */
    private ListContainersCmd defaultVpcWithAddressesDockerTellsLate(String vpcCidr, String subnetCidr,
                                                                     String... addresses) {
        String network = manager.networkName(ACCOUNT, REGION, "vpc-default");
        Map<String, String> other = Map.of(ContainerStorageHelper.STATE_LABEL, "0".repeat(32));
        List<Container> containers = Stream.of(addresses)
                .map(address -> onNetwork(network, address, "", other)).toList();
        ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
        when(list.exec()).thenThrow(new InternalServerErrorException("timeout")).thenReturn(containers);
        when(docker.listContainersCmd()).thenReturn(list);
        existingNetwork(network, vpcCidr, bothLabels("vpc-default", "4650"));
        manager.declareVpc(ACCOUNT, REGION, "vpc-default", vpcCidr);
        manager.declareSubnet(ACCOUNT, REGION, "vpc-default", "subnet-default", subnetCidr);
        return list;
    }

    /** A container on {@code network} that is set to the address {@code set} and has {@code current}, stopped blank. */
    private static Container onNetwork(String network, String set, String current, Map<String, String> labels) {
        ContainerNetwork endpoint = new ContainerNetwork().withIpv4Address(current)
                .withIpamConfig(set == null ? null : new ContainerNetwork.Ipam().withIpv4Address(set));
        Container container = mock(Container.class);
        when(container.getLabels()).thenReturn(labels);
        when(container.getNetworkSettings())
                .thenReturn(new ContainerNetworkSettings().withNetworks(Map.of(network, endpoint)));
        return container;
    }

    /** Whether {@code helper}, a container on no network yet, joins the network of {@code vpcId}. */
    private boolean attachedHelper(String helper, String vpcId) {
        return attachedHolding("111111111111", vpcId, helper).isPresent();
    }

    /** The address {@code container}, on no network yet, holds on the network of {@code vpcId} once it is attached. */
    private Optional<String> attachedHolding(String account, String vpcId, String container) {
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS));
        when(docker.inspectContainerCmd(container)).thenReturn(inspect);
        return manager.attachContainerHoldingAddress(account, REGION, vpcId, container);
    }

    /** This Floci from here on: one started on the state directory {@code state} and {@code port}. */
    private void startedOn(Path state, int port, DockerClient volumes) {
        StateDirectories.start(state, null, port, volumes);
        when(config.port()).thenReturn(port);
        when(config.storage().persistentPath()).thenReturn(state.toString());
        manager = new VpcNetworkManager(config, docker);
    }

    // Catches: a VPC whose own workloads its listeners refuse because another VPC declares the same range, as many do.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void twoVpcsOfOneRangeEachAdmitTheirOwnWorkloadsAndRefuseTheOthers(boolean isolated) throws Exception {
        // Other tests' networks, which no longer exist.
        DockerNetworkSubnets.PROCESS.registerOwners(List.of(), System.nanoTime());
        String account = "111111111111";
        if (isolated) {
            enableAddressSpaceIsolation();
        }
        Map<String, InetAddress> workloads = new LinkedHashMap<>();
        for (String vpcId : List.of("vpc-same-a", "vpc-same-b")) {
            manager.declareVpc(account, REGION, vpcId, "10.0.0.0/16");
            manager.declareSubnet(account, REGION, vpcId, "subnet-" + vpcId, "10.0.1.0/24");
            String address = manager.allocatePrivateIp(account, REGION, "subnet-" + vpcId).orElseThrow();
            if (isolated) {
                // Both have the address in their own address space; Docker routes a range of its own for each.
                assertEquals("10.0.1.10", address);
                String routed = "vpc-same-a".equals(vpcId) ? "172.27." : "172.28.";
                createdNativeNetwork(manager.networkNameFor(account, REGION, vpcId).orElseThrow(), vpcId + "-id",
                        routed + "0.0/16");
                manager.attachContainerHoldingAddress(account, REGION, vpcId, "helper-" + vpcId);
                address = routed + "0.5";
            } else {
                manager.attach(account, REGION, vpcId, "subnet-" + vpcId, "container-" + vpcId, address);
            }
            workloads.put(vpcId, InetAddress.ofLiteral(address));
        }
        assertEquals(isolated, !manager.isSubstituted(account, REGION, "vpc-same-b"));
        HostListenerAddresses listeners = new HostListenerAddresses(config, () -> "127.0.0.1",
                mock(ContainerDetector.class), mock(DockerBridgeAddress.class), address -> false, Map::of, List::of,
                DockerNetworkSubnets.PROCESS);

        for (String resourceVpc : workloads.keySet()) {
            ConnectionAdmission listener = listeners.forVpc(() -> VpcResource.in(
                    new VpcNetworkOwner(account, REGION, resourceVpc), List.of()));
            workloads.forEach((vpcId, workload) -> assertEquals(vpcId.equals(resourceVpc),
                    listener.admits(InetAddress.ofLiteral("192.0.2.1"), workload), vpcId + " to " + resourceVpc));
        }
    }

    /** Stubs the creation of the network {@code name} in an address space of its own, routed by Docker as subnet. */
    private void createdNativeNetwork(String name, String id, String subnet) {
        CreateNetworkCmd create = docker.createNetworkCmd();
        Map<String, String> labels = new LinkedHashMap<>();
        // Not when(...), which would run the answers given for the network created before.
        doAnswer(call -> {
            labels.putAll(call.getArgument(0));
            return create;
        }).when(create).withLabels(any());
        CreateNetworkResponse response = mock(CreateNetworkResponse.class);
        when(response.getId()).thenReturn(id);
        doAnswer(call -> {
            existingNetwork(name, subnet, labels);
            Network made = existingNetworks.getLast();
            when(made.getId()).thenReturn(id);
            when(made.getDriver()).thenReturn("bridge");
            when(made.getOptions()).thenReturn(Map.of(
                    "com.docker.network.bridge.enable_icc", "true",
                    "com.docker.network.bridge.enable_ip_masquerade", "false"));
            return response;
        }).when(create).exec();
    }

    private static final String NO_POOL_LEFT = "refused: could not find an available, non-overlapping IPv4 address pool "
            + "among the defaults to assign to the network";
    private static final String TAKEN = "refused: Pool overlaps with other one on this address space";

    static Stream<Arguments> bridgesOfADefaultVpc() {
        return Stream.of(
                Arguments.of("Docker's choice serves", List.of("172.30.0.0/16"), List.of("any")),
                Arguments.of("Docker chooses the VPC's own range", List.of("172.31.0.0/16", "ok"),
                        List.of("any", "10.240.0.0/20")),
                Arguments.of("Docker chooses a part of the VPC's range", List.of("172.31.16.0/20", "ok"),
                        List.of("any", "10.240.0.0/20")),
                Arguments.of("Docker 25's pools are used up", List.of(NO_POOL_LEFT, "ok"), List.of("any", "10.240.0.0/20")),
                Arguments.of("Docker 28's pools are used up",
                        List.of("refused: all predefined address pools have been fully subnetted", "ok"),
                        List.of("any", "10.240.0.0/20")),
                Arguments.of("another network gets the block first", List.of(NO_POOL_LEFT, TAKEN, "ok"),
                        List.of("any", "10.240.0.0/20", "10.240.16.0/20")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("bridgesOfADefaultVpc")
    void theBridgeOfAnIsolatedVpcGetsARangeThatIsNotTheVpcsOwn(String when, List<String> answers, List<String> asked) {
        List<String> named = dockerAnswers(answers.toArray(String[]::new));
        enableAddressSpaceIsolation();
        manager.declareVpc("111111111111", REGION, "vpc-default", "172.31.0.0/16");

        manager.attachContainerHoldingAddress("111111111111", REGION, "vpc-default", "helper");

        assertEquals(asked, named);
        assertEquals(1, existingNetworks.size());
        String range = existingNetworks.getFirst().getIpam().getConfig().getFirst().getSubnet();
        assertFalse(Cidr4.parse(range).orElseThrow().overlaps(Cidr4.parse("172.31.0.0/16").orElseThrow()), range);
    }

    @Test
    void aBridgeOfTheFallbackPoolLeavesTheRangesOfOtherNetworksAndVpcs() {
        List<String> named = dockerAnswers(NO_POOL_LEFT, "ok");
        enableAddressSpaceIsolation();
        existingNetwork("somebody-elses", "10.240.0.0/20", Map.of());
        manager.declareVpc("111111111111", REGION, "vpc-a", "10.240.16.0/20");

        manager.attachContainerHoldingAddress("111111111111", REGION, "vpc-a", "helper");

        assertEquals(List.of("any", "10.240.32.0/20"), named);
    }

    @Test
    void aBridgeThatNoRangeServesFailsWithBothReasonsAndLeavesNothing() {
        when(config.services().ec2().vpcNetworks().fallbackPool()).thenReturn("10.240.0.0/20");
        List<String> named = dockerAnswers("172.31.0.0/16", TAKEN);
        enableAddressSpaceIsolation();
        manager.declareVpc("111111111111", REGION, "vpc-default", "172.31.0.0/16");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.attachContainerHoldingAddress("111111111111", REGION, "vpc-default", "helper"));

        assertTrue(failure.getMessage().contains("Docker chose [172.31.0.0/16], which overlaps the VPC's own range; "
                + "the fallback pool has no free range either"), failure.getMessage());
        assertEquals(List.of("any", "10.240.0.0/20"), named);
        assertTrue(existingNetworks.isEmpty());
    }

    @Test
    void aFailureThatEveryBlockWouldRepeatIsToldAtOnce() {
        List<String> named = dockerAnswers(NO_POOL_LEFT, "refused: cannot program address");
        enableAddressSpaceIsolation();
        manager.declareVpc("111111111111", REGION, "vpc-a", "10.0.0.0/16");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.attachContainerHoldingAddress("111111111111", REGION, "vpc-a", "helper"));

        assertTrue(failure.getMessage().contains("cannot program address"), failure.getMessage());
        assertEquals(List.of("any", "10.240.0.0/20"), named);
    }

    /**
     * Docker, which answers one creation after the other: with the range it chooses, with {@code ok} to a named range, or
     * with a refusal. Returns the ranges that the creations name, {@code any} where one leaves it to Docker.
     */
    private List<String> dockerAnswers(String... answers) {
        List<String> named = new ArrayList<>();
        CreateNetworkCmd create = docker.createNetworkCmd();
        String[] request = new String[2];
        Map<String, String> labels = new LinkedHashMap<>();
        doAnswer(call -> {
            request[0] = call.getArgument(0);
            request[1] = "any";
            return create;
        }).when(create).withName(anyString());
        doAnswer(call -> {
            labels.putAll(call.getArgument(0));
            return create;
        }).when(create).withLabels(any());
        doAnswer(call -> {
            request[1] = call.getArgument(0, Network.Ipam.class).getConfig().getFirst().getSubnet();
            return create;
        }).when(create).withIpam(any());
        doAnswer(call -> {
            String answer = answers[named.size()];
            named.add(request[1]);
            if (answer.startsWith("refused: ")) {
                throw new DockerException(answer.substring("refused: ".length()), 403);
            }
            existingNetwork(request[0], "ok".equals(answer) ? request[1] : answer, labels);
            Network made = existingNetworks.getLast();
            String id = "id-" + named.size();
            when(made.getId()).thenReturn(id);
            when(made.getDriver()).thenReturn("bridge");
            when(made.getOptions()).thenReturn(Map.of(
                    "com.docker.network.bridge.enable_icc", "true",
                    "com.docker.network.bridge.enable_ip_masquerade", "false"));
            CreateNetworkResponse response = mock(CreateNetworkResponse.class);
            when(response.getId()).thenReturn(id);
            return response;
        }).when(create).exec();
        doAnswer(call -> {
            existingNetworks.removeIf(network -> network.getId().equals(call.getArgument(0)));
            return mock(RemoveNetworkCmd.class, RETURNS_SELF);
        }).when(docker).removeNetworkCmd(anyString());
        return named;
    }

    @Test
    void aListedNetworkCarriesTheVpcItsLabelsNameUnderTheirNewOrOlderKeys() {
        existingNetwork("both", "10.214.0.0/16", bothLabels("vpc-ours", "4650"));
        existingNetwork("new-keys", "10.215.0.0/16", newLabels("vpc-ours", "4650"));
        existingNetwork("older-keys", "10.216.0.0/16", ourLabels("vpc-ours", "4650"));
        existingNetwork("user-network", "10.218.0.0/16", Map.of());
        existingNetwork("floci-network-of-no-vpc", "10.219.0.0/16", Map.of("io.floci.service", "ec2",
                "io.floci.component", "ec2-control", "io.floci.owner", "4650"));

        for (int i = 0; i < 3; i++) {
            assertEquals(Optional.of(new VpcNetworkOwner(ACCOUNT, REGION, "vpc-ours")),
                    manager.ownerOfListedNetwork(existingNetworks.get(i)), existingNetworks.get(i).getName());
        }
        assertEquals(Optional.empty(), manager.ownerOfListedNetwork(existingNetworks.get(3)));
        assertEquals(Optional.empty(), manager.ownerOfListedNetwork(existingNetworks.get(4)));
    }

    // Catches: a VPC's network whose VPC cannot be told taken for one of no VPC, which every VPC's listeners admit.
    @ParameterizedTest
    @CsvSource({
            "io.floci.owner, 4620", "floci_vpc_owner_port, 4620",
            "io.floci.resource-id, vpc-other", "floci_vpc_id, vpc-other", "io.floci.resource-id, ''",
            "io.floci.region, eu-west-1", "floci_vpc_region, eu-west-1", "io.floci.region, ' '",
            "io.floci.service, ecs", "io.floci.component, another", "floci_component, another"})
    void aVpcNetworkWhoseLabelsDoNotTellOneVpcOfThisFlociCarriesOneThatCannotBeTold(String label, String value) {
        Map<String, String> labels = bothLabels("vpc-ours", "4650");
        labels.put(label, value);
        existingNetwork("untold", "10.215.0.0/16", labels);

        assertEquals(Optional.of(VpcNetworkOwner.UNKNOWN), manager.ownerOfListedNetwork(existingNetworks.getFirst()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"4620", "missing-id", "missing-region"})
    void aVpcNetworkOfAnotherFlociOrWithoutItsVpcCarriesOneThatCannotBeTold(String what) {
        Map<String, String> labels = ourLabels("vpc-theirs", "4620".equals(what) ? "4620" : "4650");
        if ("missing-id".equals(what)) {
            labels.remove("floci_vpc_id");
        } else if ("missing-region".equals(what)) {
            labels.remove("floci_vpc_region");
        }
        existingNetwork("untold", "10.215.0.0/16", labels);

        assertEquals(Optional.of(VpcNetworkOwner.UNKNOWN), manager.ownerOfListedNetwork(existingNetworks.getFirst()));
    }

    @Test
    void deletingVpcRemovesANetworkWhoseCreationIsStillInFlight() throws Exception {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(docker.createNetworkCmd().exec()).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return new CreateNetworkResponse();
        });

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> attaching = executor.submit(() ->
                    manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address));
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                Future<?> deleting = executor.submit(() -> manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1"));
                await().atMost(2, TimeUnit.SECONDS)
                        .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                        .until(() -> manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").isEmpty());
                release.countDown();
                attaching.get(2, TimeUnit.SECONDS);
                deleting.get(2, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }

        assertEquals(List.of(manager.networkName(ACCOUNT, REGION, "vpc-1")), removedNetworks);
        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-2", address).isEmpty());
        verify(docker.createNetworkCmd(), times(1)).exec();
    }

    @Test
    void anAttachThatWasPlanningWhenVpcWasDeletedCannotCreateItsNetwork() throws Exception {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(docker.listNetworksCmd().exec()).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return List.of();
        });

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<Boolean> attaching = executor.submit(() ->
                    manager.attachContainer(ACCOUNT, REGION, "vpc-1", "container-1"));
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");
            } finally {
                release.countDown();
            }
            assertFalse(attaching.get(2, TimeUnit.SECONDS));
        }

        verify(docker, never()).createNetworkCmd();
        assertTrue(removedNetworks.isEmpty());
    }

    private void existingNetwork(String name, String subnet, Map<String, String> labels) {
        existingNetwork(name, subnet, labels, Map.of());
    }

    @Test
    void isolatedVpcNetworksPreserveOverlappingDeclaredAddresses() {
        enableAddressSpaceIsolation();
        manager.declareVpc("111111111111", REGION, "vpc-a", "10.0.0.0/16");
        manager.declareSubnet("111111111111", REGION, "vpc-a", "subnet-a", "10.0.1.0/24");
        manager.declareVpc("111111111111", REGION, "vpc-b", "10.0.0.0/16");
        manager.declareSubnet("111111111111", REGION, "vpc-b", "subnet-b", "10.0.1.0/24");

        assertEquals(Optional.of("10.0.0.0/16"), manager.effectiveVpcCidr("111111111111", REGION, "vpc-a"));
        assertEquals(Optional.of("10.0.0.0/16"), manager.effectiveVpcCidr("111111111111", REGION, "vpc-b"));
        assertEquals(Optional.of("10.0.1.10"), manager.allocatePrivateIp("111111111111", REGION, "subnet-a"));
        assertEquals(Optional.of("10.0.1.10"), manager.allocatePrivateIp("111111111111", REGION, "subnet-b"));
        assertFalse(manager.isSubstituted("111111111111", REGION, "vpc-a"));
        assertFalse(manager.isSubstituted("111111111111", REGION, "vpc-b"));
        verifyNoInteractions(docker);
    }

    @Test
    void isolatedAccountsCanUseTheSameDefaultVpcAndSubnetIds() {
        enableAddressSpaceIsolation();
        String account = "111111111111";
        manager.declareVpc(account, REGION, "vpc-default", "10.0.0.0/16");
        manager.declareSubnet(account, REGION, "vpc-default", "subnet-default", "10.0.1.0/24");
        String firstNetwork = manager.networkNameFor(account, REGION, "vpc-default").orElseThrow();
        assertEquals(Optional.of("10.0.1.10"), manager.allocatePrivateIp(account, REGION, "subnet-default"));

        account = "222222222222";
        manager.declareVpc(account, REGION, "vpc-default", "10.0.0.0/16");
        manager.declareSubnet(account, REGION, "vpc-default", "subnet-default", "10.0.1.0/24");
        String secondNetwork = manager.networkNameFor(account, REGION, "vpc-default").orElseThrow();
        assertNotEquals(firstNetwork, secondNetwork);
        assertEquals(Optional.of("10.0.1.10"), manager.allocatePrivateIp(account, REGION, "subnet-default"));

        account = "111111111111";
        manager.deleteVpcNetwork(account, REGION, "vpc-default");
        account = "222222222222";
        assertEquals(Optional.of(secondNetwork), manager.networkNameFor(account, REGION, "vpc-default"));
        assertEquals(Optional.of("10.0.1.11"), manager.allocatePrivateIp(account, REGION, "subnet-default"));
    }

    @Test
    void isolatedAccountsResolveTheirOwnDefaultVpcAndSubnetIds() {
        enableAddressSpaceIsolation();
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenReturn("111111111111");
        manager = new VpcNetworkManager(config, docker, null, resolver);
        manager.declareVpc(REGION, "vpc-default", "10.0.0.0/16");
        manager.declareSubnet(REGION, "vpc-default", "subnet-default", "10.0.1.0/24");
        String firstNetwork = manager.networkNameFor(REGION, "vpc-default").orElseThrow();
        assertEquals(Optional.of("10.0.1.10"), manager.allocatePrivateIp(REGION, "subnet-default"));

        when(resolver.getAccountId()).thenReturn("222222222222");
        manager.declareVpc(REGION, "vpc-default", "10.0.0.0/16");
        manager.declareSubnet(REGION, "vpc-default", "subnet-default", "10.0.1.0/24");
        String secondNetwork = manager.networkNameFor(REGION, "vpc-default").orElseThrow();
        assertNotEquals(firstNetwork, secondNetwork);
        assertEquals(Optional.of("10.0.1.10"), manager.allocatePrivateIp(REGION, "subnet-default"));

        when(resolver.getAccountId()).thenReturn("111111111111");
        manager.deleteVpcNetwork(REGION, "vpc-default");
        when(resolver.getAccountId()).thenReturn("222222222222");
        assertEquals(Optional.of(secondNetwork), manager.networkNameFor(REGION, "vpc-default"));
        assertEquals(Optional.of("10.0.1.11"), manager.allocatePrivateIp(REGION, "subnet-default"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"111111111111", "222222222222"})
    void nativeDeviceLifecycleUsesInterfaceOwnerInsteadOfRequestAccount(String interfaceAccount) {
        nativeDeviceLifecycle(interfaceAccount, false, true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"111111111111", "222222222222"})
    void restoredNativeDeviceCanBeDetachedAfterManagerRecreation(String interfaceAccount) {
        nativeDeviceLifecycle(interfaceAccount, true, true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"111111111111", "222222222222"})
    void nativeDeviceCanBeDetachedBeforeRestorationAfterManagerRecreation(String interfaceAccount) {
        nativeDeviceLifecycle(interfaceAccount, true, false);
    }

    @Test
    void aDeviceIndexedAbove65535AttachesRestoresAndDetachesOnOneTableThatDetachFrees() {
        // A host whose containers have come and gone gives new devices interface indexes past 65535.
        NativeNamespace namespace = nativeDeviceLifecycle("111111111111", true, true, 65_584);

        List<String> scripts = namespace.scripts();
        assertEquals(3, scripts.size(), "attach, restore and detach: " + scripts);
        String rule = "ip -4 rule add priority 10001 from 10.0.1.10/32 lookup 10001\n";
        assertTrue(scripts.get(0).contains(rule), scripts.get(0));
        assertTrue(scripts.get(1).contains(rule), scripts.get(1));
        assertTrue(scripts.get(2).contains("while ip -4 rule del priority 10001 2>/dev/null; do :; done\n"), scripts.get(2));
        assertTrue(scripts.get(2).contains("ip -4 route flush table 10001\n"), scripts.get(2));
        assertTrue(scripts.get(2).contains("nft delete table inet floci_vpc_attached_1 "), scripts.get(2));
        assertTrue(scripts.stream().noneMatch(script -> script.contains("65584") || script.contains("75584")), scripts.toString());
        assertTrue(namespace.rules().isEmpty(), "detach frees the table: " + namespace.rules());
    }

    private void nativeDeviceLifecycle(String interfaceAccount, boolean recreateManager, boolean restoreDevice) {
        nativeDeviceLifecycle(interfaceAccount, recreateManager, restoreDevice, 2);
    }

    private NativeNamespace nativeDeviceLifecycle(String interfaceAccount, boolean recreateManager,
                                                  boolean restoreDevice, int ifindex) {
        enableAddressSpaceIsolation();
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenReturn(interfaceAccount);
        manager = new VpcNetworkManager(config, docker, null, resolver);
        manager.declareVpc(REGION, "vpc-default", "10.0.0.0/16");
        manager.declareSubnet(REGION, "vpc-default", "subnet-default", "10.0.1.0/24");
        String network = manager.networkNameFor(REGION, "vpc-default").orElseThrow();
        when(resolver.getAccountId()).thenReturn("111111111111");
        if (!interfaceAccount.equals("111111111111")) {
            manager.declareVpc(REGION, "vpc-default", "192.168.0.0/16");
            manager.declareSubnet(REGION, "vpc-default", "subnet-default", "192.168.1.0/24");
        }
        CreateNetworkCmd create = docker.createNetworkCmd();
        Map<String, String> networkLabels = new LinkedHashMap<>();
        when(create.withLabels(any())).thenAnswer(call -> {
            networkLabels.putAll(call.getArgument(0));
            return create;
        });
        when(create.exec()).thenAnswer(call -> {
            existingNetwork(network, "172.20.0.0/16", networkLabels);
            Network actual = existingNetworks.getLast();
            when(actual.getDriver()).thenReturn("bridge");
            when(actual.getOptions()).thenReturn(Map.of(
                    "com.docker.network.bridge.enable_icc", "true",
                    "com.docker.network.bridge.enable_ip_masquerade", "false"));
            return new CreateNetworkResponse();
        });
        String address = "10.0.1.10";
        String mac = "02:11:22:33:44:55";
        ConnectToNetworkCmd connect = nativeHelper(network, mac);
        NativeNamespace namespace = stubNativeDeviceCommands(mac, address, ifindex);

        assertEquals(Optional.of("eth2"), manager.attachInterfaceAcrossAddressSpaces(REGION, "vpc-default",
                "subnet-default", "helper", "111111111111", address, mac, interfaceAccount));
        if (recreateManager) {
            manager = new VpcNetworkManager(config, docker, null, resolver);
            when(resolver.getAccountId()).thenReturn(interfaceAccount);
            manager.declareVpc(REGION, "vpc-default", "10.0.0.0/16");
            manager.declareSubnet(REGION, "vpc-default", "subnet-default", "10.0.1.0/24");
            when(resolver.getAccountId()).thenReturn("111111111111");
        }
        if (restoreDevice) {
            assertEquals(Optional.of("eth2"), manager.restoreInterfaceAcrossAddressSpaces(REGION, "vpc-default",
                    "subnet-default", "helper", address, mac, interfaceAccount));
        }
        manager.detachInterfaceAcrossAddressSpaces(REGION, "vpc-default", "helper", address, mac,
                interfaceAccount);

        verify(connect).withNetworkId(network);
        verify(create).exec();
        verify(docker.disconnectFromNetworkCmd()).withNetworkId(network);
        assertEquals("111111111111", resolver.getAccountId());
        return namespace;
    }

    /**
     * The failure of an attach whose connect ends in {@code connectFailure} (null for one that succeeds, after which
     * the device is not found) and whose cleanup ends in {@code disconnectFailure}, null for one that succeeds.
     */
    private RuntimeException failedAttach(RuntimeException connectFailure, RuntimeException disconnectFailure) {
        enableAddressSpaceIsolation();
        ConnectToNetworkCmd connect = nativeHelper("vpc-net", "02:11:22:33:44:55");
        stubNativeDeviceCommands("02:99:99:99:99:99", "10.0.1.10", 2);
        if (connectFailure != null) {
            doThrow(connectFailure).when(connect).exec();
        }
        DisconnectFromNetworkCmd disconnect = docker.disconnectFromNetworkCmd();
        if (disconnectFailure != null) {
            doThrow(disconnectFailure).when(disconnect).exec();
        }
        RuntimeException failure = assertThrows(RuntimeException.class, () -> NativeVpcAddressSpace.attachAdditional(
                docker, config, "111111111111", REGION, "vpc-net", Cidr4.parse("10.0.0.0/16").orElseThrow(),
                Cidr4.parse("10.0.1.0/24").orElseThrow(), "helper", "10.0.1.10", "02:11:22:33:44:55"));
        verify(disconnect).exec();
        return failure;
    }

    /** Docker may be adding the endpoint still, so that it lists none, or refuses to remove one, proves nothing. */
    @Test
    void anAttachDockerDidNotAnswerIsUnconfirmedUnlessItsEndpointIsRemoved() {
        RuntimeException timeout = new RuntimeException(new SocketTimeoutException("Read timed out"));
        assertSame(timeout, assertInstanceOf(AttachedDeviceUnconfirmedException.class,
                failedAttach(timeout, new DockerException("is not connected to the network", 500))).getCause());
    }

    @Test
    void anAttachDockerDidNotAnswerIsConfirmedOffOnceItsEndpointIsRemoved() {
        RuntimeException timeout = new RuntimeException(new SocketTimeoutException("Read timed out"));
        assertSame(timeout, failedAttach(timeout, null));
    }

    @Test
    void anAttachThroughAProxyThatGaveUpIsUnconfirmed() {
        assertInstanceOf(AttachedDeviceUnconfirmedException.class, failedAttach(
                new DockerException("gateway timeout", 504), new DockerException("is not connected", 500)));
    }

    @Test
    void anAttachDockerRefusedIsConfirmedOffWhenTheNamespaceIsNotOnTheNetwork() {
        DockerException refused = new DockerException("no available IPv4 addresses on this network", 500);
        assertSame(refused, failedAttach(refused, new DockerException("is not connected to the network", 500)));
    }

    @Test
    void aDeviceThatFailsAfterTheConnectIsUnconfirmedWhileTheNamespaceIsOnTheNetwork() {
        assertInstanceOf(AttachedDeviceUnconfirmedException.class,
                failedAttach(null, new RuntimeException(new SocketTimeoutException("Read timed out"))));
    }

    /** Docker lists no endpoint for a connect still under way, and handles the disconnect after it. */
    @Test
    void aDetachAsksForTheDisconnectAlsoWhereDockerListsNoEndpoint() {
        nativeHelper("vpc-net", "02:11:22:33:44:55");
        DisconnectFromNetworkCmd disconnect = docker.disconnectFromNetworkCmd();

        detachAdditional();
        verify(disconnect).exec();

        doThrow(new DockerException("is not connected to the network", 500)).when(disconnect).exec();
        detachAdditional();

        RuntimeException timeout = new RuntimeException(new SocketTimeoutException("Read timed out"));
        doThrow(timeout).when(disconnect).exec();
        assertSame(timeout, assertThrows(AttachedDeviceUnconfirmedException.class, this::detachAdditional).getCause());
    }

    @Test
    void aDetachIsUnconfirmedWhereDockerDoesNotTellTheEndpoints() {
        nativeHelper("vpc-net", "02:11:22:33:44:55");
        InspectContainerCmd inspect = docker.inspectContainerCmd("helper");
        RuntimeException timeout = new RuntimeException(new SocketTimeoutException("Read timed out"));
        doThrow(timeout).when(inspect).exec();
        assertSame(timeout, assertThrows(AttachedDeviceUnconfirmedException.class, this::detachAdditional).getCause());

        NotFoundException gone = new NotFoundException("No such container: helper");
        doThrow(gone).when(inspect).exec();
        assertSame(gone, assertThrows(NotFoundException.class, this::detachAdditional));
        verify(docker.disconnectFromNetworkCmd(), never()).exec();
    }

    private void detachAdditional() {
        NativeVpcAddressSpace.detachAdditional(docker, "helper", "vpc-net", "02:11:22:33:44:55", "10.0.1.10");
    }

    /** The protected namespace "helper", which gains a {@code mac} endpoint on {@code network} when connected. */
    private ConnectToNetworkCmd nativeHelper(String network, String mac) {
        Map<String, ContainerNetwork> endpoints = new LinkedHashMap<>();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd("helper")).thenReturn(inspect);
        when(inspect.exec()).thenAnswer(call -> JacksonConfig.jsonMapper().convertValue(Map.of(
                "Config", Map.of("Labels", Map.of(
                        ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                        ContainerStorageHelper.ACCOUNT_LABEL, "111111111111",
                        ContainerStorageHelper.REGION_LABEL, REGION,
                        ContainerStorageHelper.SECURITY_GROUP_HELPER_LABEL, "true")),
                "HostConfig", Map.of("NetworkMode", "bridge"),
                "NetworkSettings", Map.of("Networks", endpoints)), InspectContainerResponse.class));
        ConnectToNetworkCmd connect = docker.connectToNetworkCmd();
        when(connect.exec()).thenAnswer(call -> {
            endpoints.put(network, JacksonConfig.jsonMapper().convertValue(Map.of("MacAddress", mac,
                    "NetworkID", network, "IPAddress", "172.20.0.2", "IPPrefixLen", 16), ContainerNetwork.class));
            return null;
        });
        return connect;
    }

    /** The scripts run in the protected namespace, and the source rules they leave there by priority. */
    private record NativeNamespace(List<String> scripts, Map<Integer, String> rules) {}

    private static final Pattern RULE_ADDED = Pattern.compile("ip -4 rule add priority (\\d+) from ([0-9.]+)/32 lookup \\1\n");
    private static final Pattern RULE_DELETED = Pattern.compile("while ip -4 rule del priority (\\d+) ");

    private NativeNamespace stubNativeDeviceCommands(String mac, String address, int ifindex) {
        NativeNamespace namespace = new NativeNamespace(new ArrayList<>(), new TreeMap<>());
        List<String> command = new ArrayList<>();
        ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
        when(create.withCmd(any(String[].class))).thenAnswer(call -> {
            Object[] args = call.getArguments();
            command.clear();
            command.addAll(Arrays.asList(args.length == 1 && args[0] instanceof String[] array
                    ? array : Arrays.copyOf(args, args.length, String[].class)));
            return create;
        });
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(created.getId()).thenReturn("native-device-exec");
        when(create.exec()).thenReturn(created);
        when(docker.execCreateCmd("helper")).thenReturn(create);
        InspectExecCmd inspect = mock(InspectExecCmd.class);
        InspectExecResponse inspected = mock(InspectExecResponse.class);
        when(inspected.getExitCodeLong()).thenReturn(0L);
        when(inspect.exec()).thenReturn(inspected);
        when(docker.inspectExecCmd("native-device-exec")).thenReturn(inspect);
        ExecStartCmd start = mock(ExecStartCmd.class, RETURNS_SELF);
        when(docker.execStartCmd("native-device-exec")).thenReturn(start);
        when(start.exec(any())).thenAnswer(call -> {
            ResultCallback.Adapter<Frame> callback = call.getArgument(0);
            String device = """
                    [{"ifname":"eth2","ifindex":%d,"address":"%s",
                      "addr_info":[{"family":"inet","local":"%s","prefixlen":24}]}]
                    """.formatted(ifindex, mac, address);
            String output;
            if (command.size() == 3 && command.get(0).equals("sh")) {
                String script = command.get(2);
                namespace.scripts().add(script);
                Matcher deleted = RULE_DELETED.matcher(script);
                if (deleted.find()) {
                    namespace.rules().remove(Integer.parseInt(deleted.group(1)));
                }
                Matcher added = RULE_ADDED.matcher(script);
                if (added.find()) {
                    namespace.rules().put(Integer.parseInt(added.group(1)), added.group(2));
                }
                output = script.contains("ip -j address") ? device : "";
            } else if (command.contains("rule")) {
                // As iproute2 prints them: a /32 source carries no srclen.
                StringBuilder rules = new StringBuilder("[{\"priority\":0,\"src\":\"all\",\"table\":\"local\"},");
                namespace.rules().forEach((priority, source) -> rules.append(
                        "{\"priority\":%d,\"src\":\"%s\",\"table\":\"%d\"},".formatted(priority, source, priority)));
                output = rules.append("{\"priority\":32766,\"src\":\"all\",\"table\":\"main\"},"
                        + "{\"priority\":32767,\"src\":\"all\",\"table\":\"default\"}]").toString();
            } else {
                output = device;
            }
            if (!output.isEmpty()) {
                callback.onNext(new Frame(StreamType.STDOUT, output.getBytes(StandardCharsets.UTF_8)));
            }
            callback.onComplete();
            return callback;
        });
        return namespace;
    }

    @Test
    void nativeAddressSpacesRejectInvalidSubnetsInsteadOfSubstituting() {
        enableAddressSpaceIsolation();
        manager.declareVpc("111111111111", REGION, "vpc-a", "10.0.0.0/16");
        manager.declareSubnet("111111111111", REGION, "vpc-a", "subnet-a", "10.1.1.0/24");
        assertThrows(IllegalStateException.class, () -> manager.effectiveSubnetCidr("111111111111", REGION, "subnet-a"));
        verifyNoInteractions(docker);
    }

    @Test
    void nativeAddressSpacesRequireCompleteAccountIdentity() {
        enableAddressSpaceIsolation();
        for (String account : List.of("", "customer", "11111111111", "1111111111111")) {
            assertThrows(IllegalStateException.class,
                    () -> manager.declareVpc(account, REGION, "vpc-a", "10.0.0.0/16"));
        }
        verifyNoInteractions(docker);
    }

    /** Native address spaces need protected namespaces, and refuse an internal transport before creating anything. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nativeAddressSpacesRequireProtectedNamespacesAndAnExternalTransport(boolean internal) {
        enableAddressSpaceIsolation();
        if (internal) {
            when(config.services().ec2().vpcNetworks().internal()).thenReturn(true);
        } else {
            when(config.network().securityGroupEnforcement().enabled()).thenReturn(false);
        }
        manager.declareVpc("111111111111", REGION, "vpc-a", "10.0.0.0/16");
        assertThrows(IllegalStateException.class, () -> manager.effectiveVpcCidr("111111111111", REGION, "vpc-a"));
        verifyNoInteractions(docker);
    }

    @Test
    void nativeAddressRestorationRejectsUnrelatedSubnetsAndOutOfRangeAddresses() {
        enableAddressSpaceIsolation();
        manager.declareVpc("111111111111", REGION, "vpc-a", "10.0.0.0/16");
        manager.declareSubnet("111111111111", REGION, "vpc-a", "subnet-a", "10.0.1.0/24");
        manager.declareVpc("111111111111", REGION, "vpc-b", "10.0.0.0/16");
        manager.declareSubnet("111111111111", REGION, "vpc-b", "subnet-b", "10.0.1.0/24");
        assertThrows(IllegalStateException.class, () -> manager.requireNativePrivateAddress(
                "111111111111", REGION, "vpc-a", "subnet-b", "helper", "10.0.1.10"));
        assertThrows(IllegalStateException.class, () -> manager.requireNativePrivateAddress(
                "111111111111", REGION, "vpc-a", "subnet-a", "helper", "10.0.2.10"));
        assertThrows(IllegalStateException.class, () -> manager.requireNativePrivateAddress(
                "111111111111", REGION, "vpc-a", "subnet-a", "helper", null));
        assertThrows(IllegalStateException.class, () -> manager.requireNativePrivateAddress(
                "111111111111", REGION, "vpc-missing", "subnet-a", "helper", "10.0.1.10"));
        verifyNoInteractions(docker);
    }

    private void enableAddressSpaceIsolation() {
        when(config.defaultAccountId()).thenReturn("111111111111");
        when(config.services().ec2().vpcNetworks().isolateAddressSpaces()).thenReturn(true);
        when(config.services().ec2().awsFaithfulPrivateIp()).thenReturn(true);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void withGuestIpv6EachCreationNamesItsBridgeAnew(boolean isolated) {
        if (isolated) {
            enableAddressSpaceIsolation();
        }
        when(config.services().ec2().guestIpv6()).thenReturn(true);
        List<Map<String, String>> options = optionsOfCreations(isolated);

        Set<String> bridges = options.stream().map(created -> created.get("com.docker.network.bridge.name"))
                .collect(Collectors.toSet());
        assertEquals(2, bridges.size(), options.toString());
        bridges.forEach(bridge -> assertTrue(bridge.matches("br-floci[0-9a-z]{7}"), bridge));
        assertEquals(isolated, options.stream().allMatch(created ->
                "false".equals(created.get("com.docker.network.bridge.enable_ip_masquerade"))));
        assertEquals(isolated ? 4 : 1, options.getFirst().size(), options.toString());
    }

    /** A driver other than bridge has no use for the name. */
    @ParameterizedTest
    @CsvSource({"false, false, bridge", "true, false, bridge", "false, true, macvlan"})
    void otherwiseDockerNamesTheBridge(boolean isolated, boolean guestIpv6, String driver) {
        if (isolated) {
            enableAddressSpaceIsolation();
        }
        when(config.services().ec2().guestIpv6()).thenReturn(guestIpv6);
        when(config.services().ec2().vpcNetworks().driver()).thenReturn(driver);

        assertEquals(List.of(), optionsOfCreations(isolated).stream()
                .filter(created -> created.containsKey("com.docker.network.bridge.name")).toList());
    }

    /** The options of the networks that two VPCs get, those with any. */
    private List<Map<String, String>> optionsOfCreations(boolean isolated) {
        List<Map<String, String>> options = new ArrayList<>();
        CreateNetworkCmd create = docker.createNetworkCmd();
        when(create.withOptions(any())).thenAnswer(call -> {
            options.add(Map.copyOf(call.getArgument(0)));
            return create;
        });
        for (int number = 1; number <= 2; number++) {
            String vpc = "vpc-" + number;
            manager.declareVpc("111111111111", REGION, vpc, "10." + number + ".0.0/16");
            createdNativeNetwork(manager.networkNameFor("111111111111", REGION, vpc).orElseThrow(), vpc + "-id",
                    isolated ? "172.2" + number + ".0.0/16" : "10." + number + ".0.0/16");
            manager.attachContainerHoldingAddress("111111111111", REGION, vpc, "helper-" + number);
        }
        verify(create, times(2)).exec();
        return options;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void createsVpcNetworksWithTheConfiguredInternalSetting(boolean internal) {
        when(config.services().ec2().vpcNetworks().internal()).thenReturn(internal);
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isPresent());

        verify(docker.createNetworkCmd()).withInternal(internal);
        verify(docker.connectToNetworkCmd()).withContainerId("container-1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void adoptsAnExistingVpcNetworkWithTheSameInternalSetting(boolean internal) {
        when(config.services().ec2().vpcNetworks().internal()).thenReturn(internal);
        String name = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(name, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        when(existingNetworks.getFirst().getInternal()).thenReturn(internal);
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isPresent());

        verify(docker, never()).createNetworkCmd();
        assertTrue(removedNetworks.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesAndRefusesAnExistingVpcNetworkWithADifferentInternalSetting(boolean internal) {
        when(config.services().ec2().vpcNetworks().internal()).thenReturn(internal);
        String name = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(name, "10.0.0.0/16", ourLabels("vpc-1", "4650"),
                Map.of("retained-guest", mock(Network.ContainerNetworkConfig.class)));
        when(existingNetworks.getFirst().getInternal()).thenReturn(!internal);
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address));

        assertTrue(failure.getMessage().contains("different internal setting"));
        verify(docker, never()).createNetworkCmd();
        verify(docker, never()).connectToNetworkCmd();
        verify(docker, never()).disconnectFromNetworkCmd();
        assertTrue(removedNetworks.isEmpty());
        assertTrue(existingNetworks.getFirst().getContainers().containsKey("retained-guest"));
    }

    @Test
    void deletingAVpcAfterARestartRemovesTheNetworkItsPredecessorCreated() {
        // A restarted process declares the VPC again but has not materialised it: no instance in
        // it has started since. The network from before the restart must still go with the VPC.
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        manager.reconcileOrphans((region, vpcId) -> Set.of(ACCOUNT)); // startup: the VPC is still declared
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

        assertEquals(List.of(networkName), removedNetworks);
    }

    @Test
    void thePredecessorsNetworkGoesWithItsVpcWithStartupReapingOffToo() {
        when(config.services().ec2().vpcNetworks().reconcileOnStartup()).thenReturn(false);
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        existingNetwork("floci-vpc-4650-us-east-1-vpc-dead", "10.7.0.0/16", ourLabels("vpc-dead", "4650"));
        manager.reconcileOrphans((region, vpcId) -> "vpc-1".equals(vpcId) ? Set.of(ACCOUNT) : Set.of());
        assertTrue(removedNetworks.isEmpty(), "with reaping off an orphan stays");
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

        assertEquals(List.of(networkName), removedNetworks);
    }

    @Test
    void aPredecessorsNetworkUnderItsLegacyNameGoesWithItsVpc() {
        // A version before the floci-aws- prefix named the network floci-vpc-...; it is deleted
        // by that name, not by the one this version would give it.
        String legacyName = "floci-vpc-4650-us-east-1-vpc-1";
        existingNetwork(legacyName, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        manager.reconcileOrphans((region, vpcId) -> Set.of(ACCOUNT));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

        assertEquals(List.of(legacyName), removedNetworks);
    }

    @Test
    void bothSpellingsOfAPredecessorsNetworkGoWithAVpcThisRunNeverMaterialised() {
        // An upgrade plus another restart can leave both: the legacy bridge on a fallback CIDR and
        // the current-named one on the declared CIDR. Neither may be forgotten.
        String legacyName = "floci-vpc-4650-us-east-1-vpc-1";
        String currentName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(legacyName, "10.200.0.0/16", ourLabels("vpc-1", "4650"));
        existingNetwork(currentName, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        manager.reconcileOrphans((region, vpcId) -> Set.of(ACCOUNT));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

        assertEquals(2, removedNetworks.size(), "each removed once: " + removedNetworks);
        assertEquals(Set.of(legacyName, currentName), Set.copyOf(removedNetworks));
    }

    @Test
    void aVpcThisRunMaterialisedNextToItsPredecessorsLegacyNetworkTakesBothWithIt() {
        // An instance started after the restart: this run created the computed-name network while
        // the legacy-named one from before still exists. Deleting the VPC removes both.
        String legacyName = "floci-vpc-4650-us-east-1-vpc-1";
        existingNetwork(legacyName, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        manager.reconcileOrphans((region, vpcId) -> Set.of(ACCOUNT));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isPresent());

        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

        assertEquals(List.of(manager.networkName(ACCOUNT, REGION, "vpc-1"), legacyName), removedNetworks);
    }

    @Test
    void aVpcThisRunReusedItsPredecessorsNetworkForRemovesItOnce() {
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        manager.reconcileOrphans((region, vpcId) -> Set.of(ACCOUNT));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isPresent());

        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

        assertEquals(List.of(networkName), removedNetworks);
    }

    @Test
    void declaringAndDeletingUnusedNetworksDoesNotContactDocker() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-private", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-private", "subnet-a", "10.0.1.0/24");
        manager.declareVpc(ACCOUNT, REGION, "vpc-public", "42.0.0.0/16");
        manager.forgetSubnet(ACCOUNT, REGION, "subnet-a");
        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-private");
        manager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-public");

        verifyNoInteractions(docker);
        assertTrue(manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").isEmpty());
        assertTrue(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-public").isEmpty());
    }

    @Test
    void collisionChecksSeeNetworksAddedAfterDeclaration() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-late", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-late", "subnet-late", "10.0.1.0/24");
        existingNetwork("external", "10.0.0.0/16", Map.of());

        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-late").orElseThrow();

        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-late"));
        assertFalse(address.startsWith("10.0."));
    }

    @Test
    void addingASubnetAfterPlanningKeepsExistingLeases() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.10"));
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-b", "10.0.2.0/24");

        assertEquals("10.0.1.11", manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow());
        assertEquals("10.0.2.10", manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-b").orElseThrow());
    }

    @Test
    void declaringAnotherVpcDoesNotWaitForBlockedDockerPlanning() throws Exception {
        manager.declareVpc(ACCOUNT, REGION, "vpc-planning", "10.0.0.0/16");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(docker.listNetworksCmd().exec()).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return List.of();
        });
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<Optional<String>> planning = executor.submit(() ->
                    manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-planning"));
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                Future<?> declaration = executor.submit(() ->
                        manager.declareVpc(ACCOUNT, REGION, "vpc-new", "10.1.0.0/16"));
                declaration.get(1, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertEquals("10.0.0.0/16", planning.get(2, TimeUnit.SECONDS).orElseThrow());
        }
    }

    @Test
    void declaringASubnetDoesNotWaitForDockerMaterialization() throws Exception {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        InspectNetworkCmd inspect = mock(InspectNetworkCmd.class, RETURNS_SELF);
        when(docker.inspectNetworkCmd()).thenReturn(inspect);
        when(inspect.exec()).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            throw new NotFoundException("network not created yet");
        });

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<Optional<String>> attaching = executor.submit(() ->
                    manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address));
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                Future<?> declaration = executor.submit(() ->
                        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-b", "10.0.2.0/24"));
                declaration.get(1, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertTrue(attaching.get(2, TimeUnit.SECONDS).isPresent());
        }
        assertEquals("10.0.2.10", manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-b").orElseThrow());
    }

    /**
     * A router leaves a VPC network of this deployment's, and says so; not one of another kind or deployment, nor one
     * Docker failed to disconnect it from.
     */
    @Test
    void aContainerLeavesAVpcNetworkOfThisDeploymentWhenDockerDisconnectsIt() {
        Map<String, String> ours = Map.of(ContainerStorageHelper.SERVICE_LABEL, VpcNetworkManager.SERVICE_VALUE,
                ContainerStorageHelper.COMPONENT_LABEL, VpcNetworkManager.COMPONENT_VALUE,
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        existingNetwork("floci-vpc-ours", "10.1.0.0/16", ours, Map.of());
        existingNetwork("bridge", "172.17.0.0/16", Map.of(), Map.of());
        existingNetwork("floci-vpc-theirs", "10.2.0.0/16", Map.of(
                ContainerStorageHelper.SERVICE_LABEL, VpcNetworkManager.SERVICE_VALUE,
                ContainerStorageHelper.COMPONENT_LABEL, VpcNetworkManager.COMPONENT_VALUE,
                ContainerStorageHelper.OWNER_LABEL, "another-deployment"), Map.of());

        assertEquals(VpcNetworkManager.Departure.LEFT, manager.leaveVpcNetwork("floci-vpc-ours", "router"));
        assertEquals(VpcNetworkManager.Departure.NOT_LEFT, manager.leaveVpcNetwork("bridge", "router"));
        assertEquals(VpcNetworkManager.Departure.NOT_LEFT, manager.leaveVpcNetwork("floci-vpc-theirs", "router"));

        DisconnectFromNetworkCmd failing = mock(DisconnectFromNetworkCmd.class, RETURNS_SELF);
        doThrow(new RuntimeException("endpoint busy")).when(failing).exec();
        when(docker.disconnectFromNetworkCmd()).thenReturn(failing);
        assertEquals(VpcNetworkManager.Departure.FAILED, manager.leaveVpcNetwork("floci-vpc-ours", "router"));
    }

    /**
     * A container Docker finds off the network already, or gone, isn't disconnected by this call, so it isn't reported
     * as having left; nor is that warned about, as a failure would be.
     */
    @Test
    void aContainerOffTheNetworkAlreadyIsNeitherDisconnectedNorAFailure() {
        existingNetwork("floci-vpc-ours", "10.1.0.0/16", Map.of(
                ContainerStorageHelper.SERVICE_LABEL, VpcNetworkManager.SERVICE_VALUE,
                ContainerStorageHelper.COMPONENT_LABEL, VpcNetworkManager.COMPONENT_VALUE,
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)), Map.of());
        DisconnectFromNetworkCmd gone = mock(DisconnectFromNetworkCmd.class, RETURNS_SELF);
        doThrow(new NotFoundException("No such container: router")).when(gone).exec();
        DisconnectFromNetworkCmd off = mock(DisconnectFromNetworkCmd.class, RETURNS_SELF);
        doThrow(new InternalServerErrorException("container router is not connected to network floci-vpc-ours"))
                .when(off).exec();
        List<VpcNetworkManager.Departure> left = new ArrayList<>();

        List<LogRecord> logs = LogCapture.captureFromThisThread(VpcNetworkManager.class, () -> {
            when(docker.disconnectFromNetworkCmd()).thenReturn(gone);
            left.add(manager.leaveVpcNetwork("floci-vpc-ours", "router"));
            when(docker.disconnectFromNetworkCmd()).thenReturn(off);
            left.add(manager.leaveVpcNetwork("floci-vpc-ours", "router"));
        });

        assertEquals(List.of(VpcNetworkManager.Departure.NOT_LEFT, VpcNetworkManager.Departure.NOT_LEFT), left);
        assertEquals(List.of(), logs.stream().filter(log -> log.getLevel().intValue() >= Level.WARNING.intValue())
                .map(LogCapture::formatted).toList());
    }

    @Test
    void aContainerLeavesAnOwnedLegacyVpcNetworkButNotForeignOrConflictingNetworks() {
        existingNetwork("legacy-ours", "10.1.0.0/16", Map.of(
                "floci_component", "ec2-vpc", "floci_vpc_owner_port", ContainerStorageHelper.ownerIdentity(config)), Map.of());
        existingNetwork("legacy-theirs", "10.2.0.0/16", Map.of(
                "floci_component", "ec2-vpc", "floci_vpc_owner_port", "another-deployment"), Map.of());
        existingNetwork("legacy-conflict", "10.3.0.0/16", Map.of(
                "floci_component", "ec2-vpc", "floci_vpc_owner_port", ContainerStorageHelper.ownerIdentity(config),
                ContainerStorageHelper.SERVICE_LABEL, "lambda"), Map.of());

        assertEquals(VpcNetworkManager.Departure.LEFT, manager.leaveVpcNetwork("legacy-ours", "router"));
        assertEquals(VpcNetworkManager.Departure.NOT_LEFT, manager.leaveVpcNetwork("legacy-theirs", "router"));
        assertEquals(VpcNetworkManager.Departure.NOT_LEFT, manager.leaveVpcNetwork("legacy-conflict", "router"));
        verify(docker.disconnectFromNetworkCmd(), never()).withNetworkId("legacy-theirs");
        verify(docker.disconnectFromNetworkCmd(), never()).withNetworkId("legacy-conflict");
    }

    /**
     * A network Docker can't inspect may be a VPC network the router is still on: that is a failure to leave it, so the
     * router isn't adopted with an endpoint nothing tracks. A network Docker doesn't know is no VPC network to leave.
     */
    @Test
    void aNetworkDockerFailsToInspectIsAFailureToLeaveIt() {
        InspectNetworkCmd failing = mock(InspectNetworkCmd.class, RETURNS_SELF);
        doThrow(new InternalServerErrorException("daemon busy")).when(failing).exec();
        when(docker.inspectNetworkCmd()).thenReturn(failing);
        assertEquals(VpcNetworkManager.Departure.FAILED, manager.leaveVpcNetwork("floci-vpc-ours", "router"));

        InspectNetworkCmd gone = mock(InspectNetworkCmd.class, RETURNS_SELF);
        doThrow(new NotFoundException("no such network")).when(gone).exec();
        when(docker.inspectNetworkCmd()).thenReturn(gone);
        assertEquals(VpcNetworkManager.Departure.NOT_LEFT, manager.leaveVpcNetwork("floci-vpc-ours", "router"));
    }

    private void existingNetwork(String name, String subnet, Map<String, String> labels,
                                 Map<String, Network.ContainerNetworkConfig> containers) {
        Network network = mock(Network.class);
        when(network.getContainers()).thenReturn(containers);
        when(network.getName()).thenReturn(name);
        when(network.getId()).thenReturn(name);
        when(network.getLabels()).thenReturn(labels);
        when(network.getIpam()).thenReturn(new Network.Ipam()
                .withConfig(new Network.Ipam.Config().withSubnet(subnet)));
        existingNetworks.add(network);
    }

    // ─── The ordinary case: the declared CIDR is what the instance gets ───────

    @Test
    void usesTheDeclaredCidrAndAllocatesInsideTheDeclaredSubnet() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        assertFalse(manager.isSubstituted(ACCOUNT, REGION, "vpc-1"));
        assertEquals("10.0.0.0/16", manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").orElseThrow());
        assertEquals("10.0.1.0/24", manager.effectiveSubnetCidr(ACCOUNT, REGION, "subnet-a").orElseThrow());

        Cidr4 declared = Cidr4.parse("10.0.1.0/24").orElseThrow();
        for (int i = 0; i < 5; i++) {
            String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
            long value = Cidr4.parse(address + "/32").orElseThrow().network();
            assertTrue(declared.containsAddress(value), address + " should be inside 10.0.1.0/24");
            assertNotEquals("10.0.1.0", address, "never the network address");
            assertNotEquals("10.0.1.1", address, "never the Docker gateway");
        }
    }

    @Test
    void handsOutADistinctAddressEachTime() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String first = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        String second = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        assertNotEquals(first, second);
    }

    @Test
    void aReleasedAddressIsHandedOutAgainRatherThanExhaustingTheSubnet() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-tiny", "10.0.9.0/28");

        List<String> allocated = new ArrayList<>();
        Optional<String> next;
        while ((next = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-tiny")).isPresent()) {
            allocated.add(next.get());
        }
        assertTrue(allocated.size() >= 4, "a /28 should yield several usable addresses");
        assertTrue(manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-tiny").isEmpty(), "and then be exhausted");

        manager.releasePrivateIp(ACCOUNT, REGION, "subnet-tiny", allocated.get(0));
        assertEquals(allocated.get(0), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-tiny").orElseThrow(),
                "a terminated instance's address must come back into circulation");
    }

    // ─── Prefixes: /28 blocks a container hands its own addresses out of ────

    @Test
    void prefixesAreTheHighestFreeSlashTwentyEightsOfTheSubnet() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        // .240/28 would hold .255, which AWS reserves; a block one of whose addresses something else holds is skipped.
        assertEquals(List.of("10.0.1.224/28", "10.0.1.192/28"), manager.allocatePrefixes(ACCOUNT, REGION, "subnet-a",
                2, Set.of("10.0.1.215")).stream().map(Cidr4::toString).toList());
        // The prefixes' addresses are leased until they are released.
        assertFalse(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.230"));
        manager.releasePrefix(ACCOUNT, REGION, "subnet-a", Cidr4.parse("10.0.1.224/28").orElseThrow());
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.230"));
    }

    @Test
    void aSubnetWithNoSlashTwentyEightClearOfReservedAddressesLeasesNoPrefix() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-small", "10.0.9.0/27");

        assertTrue(manager.allocatePrefixes(ACCOUNT, REGION, "subnet-small", 1, Set.of()).isEmpty());
    }

    @Test
    void theAddressesContainersHoldOnTheVpcNetworkAreReadFromDocker() {
        Network.ContainerNetworkConfig endpoint = endpointAt("10.0.1.231/16");
        existingNetwork(manager.networkName(ACCOUNT, REGION, "vpc-1"), "10.0.0.0/16", ourLabels("vpc-1", "4650"),
                Map.of("container-1", endpoint));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        assertEquals(Optional.of(Set.of("10.0.1.231")),
                manager.networkEndpointAddresses(ACCOUNT, REGION, "subnet-a"));
    }

    @Test
    void aNetworkNotCreatedYetHoldsNoAddressAndOneDockerCannotDescribeHoldsUnknownOnes() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        assertEquals(Optional.of(Set.of()), manager.networkEndpointAddresses(ACCOUNT, REGION, "subnet-a"));

        InspectNetworkCmd failing = mock(InspectNetworkCmd.class, RETURNS_SELF);
        when(failing.exec()).thenThrow(new RuntimeException("daemon timed out"));
        when(docker.inspectNetworkCmd()).thenReturn(failing);
        assertEquals(Optional.empty(), manager.networkEndpointAddresses(ACCOUNT, REGION, "subnet-a"));
    }

    @Test
    void aRestartReservesAPrefixOnlyWhenNoneOfItsAddressesIsLeasedOrHeld() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        Cidr4 held = Cidr4.parse("10.0.1.224/28").orElseThrow();

        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.20"));
        assertFalse(manager.reservePrefix(ACCOUNT, REGION, "subnet-a", held, Set.of("10.0.1.233")),
                "a container holds 10.0.1.233");
        assertTrue(manager.reservePrefix(ACCOUNT, REGION, "subnet-a", held, Set.of()));
        assertFalse(manager.reservePrefix(ACCOUNT, REGION, "subnet-a", held, Set.of()), "its addresses are leased now");
        assertFalse(manager.reservePrefix(ACCOUNT, REGION, "subnet-a", Cidr4.parse("10.0.1.16/28").orElseThrow(),
                Set.of()), "10.0.1.20 is leased");
        assertFalse(manager.reservePrefix(ACCOUNT, REGION, "subnet-a", Cidr4.parse("10.0.2.0/28").orElseThrow(),
                Set.of()), "outside the subnet");
        assertFalse(manager.reservePrefix(ACCOUNT, REGION, "subnet-a", Cidr4.parse("10.0.1.64/27").orElseThrow(),
                Set.of()), "not a /28");
    }

    @Test
    void aContainerAttachedWithoutAnAddressTakesTheLowestOneNothingLeasesOrHolds() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-low", "10.0.0.0/24");
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-low", "10.0.0.2"));
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-low", "10.0.0.3"));
        Network.ContainerNetworkConfig endpoint = endpointAt("10.0.0.4/16");
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "10.0.0.0/16", ourLabels("vpc-1", "4650"), Map.of("container-1", endpoint));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS));
        when(docker.inspectContainerCmd("node-1")).thenReturn(inspect);
        ConnectToNetworkCmd connect = docker.connectToNetworkCmd();

        assertTrue(manager.attachContainer(ACCOUNT, REGION, "vpc-1", "node-1"));

        ArgumentCaptor<ContainerNetwork> placed = ArgumentCaptor.forClass(ContainerNetwork.class);
        verify(connect).withContainerNetwork(placed.capture());
        assertEquals("10.0.0.5", placed.getValue().getIpamConfig().getIpv4Address());
    }

    /** A VPC peering router: the containers on the network fill .2 to .9, so it takes .10, which no instance gets. */
    @Test
    void anAddressAContainerHoldsIsGivenToNoInstance() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-low", "10.0.0.0/24");
        Map<String, Network.ContainerNetworkConfig> endpoints = new LinkedHashMap<>();
        for (int host = 2; host < 10; host++) {
            endpoints.put("container-" + host, endpointAt("10.0.0." + host + "/16"));
        }
        existingNetwork(manager.networkName(ACCOUNT, REGION, "vpc-1"), "10.0.0.0/16", ourLabels("vpc-1", "4650"),
                endpoints);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS));
        when(docker.inspectContainerCmd("router-1")).thenReturn(inspect);

        assertEquals(Optional.of("10.0.0.10"),
                manager.attachContainerHoldingAddress(ACCOUNT, REGION, "vpc-1", "router-1"));

        assertEquals(Optional.of("10.0.0.11"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-low"));
        assertFalse(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-low", "10.0.0.10"));
    }

    /** Docker refuses the address picked, and puts it at one an instance has leased: it leaves rather than hold it. */
    @Test
    void aContainerDockerPutsAtALeasedAddressHoldsNoneAndLeaves() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-low", "10.0.0.0/24");
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "10.0.0.0/16", ourLabels("vpc-1", "4650"), Map.of());
        assertEquals(Optional.of("10.0.0.10"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-low"));
        InspectContainerResponse detached = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        InspectContainerResponse attached = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        ContainerNetwork onTheNetwork = mock(ContainerNetwork.class);
        when(onTheNetwork.getIpAddress()).thenReturn("10.0.0.10");
        when(attached.getNetworkSettings().getNetworks()).thenReturn(Map.of(networkName, onTheNetwork));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(detached, attached);
        when(docker.inspectContainerCmd("router-1")).thenReturn(inspect);
        ConnectToNetworkCmd connect = docker.connectToNetworkCmd();
        doThrow(new ConflictException("Address already in use")).doNothing().when(connect).exec();
        DisconnectFromNetworkCmd disconnect = docker.disconnectFromNetworkCmd();

        assertEquals(Optional.empty(), manager.attachContainerHoldingAddress(ACCOUNT, REGION, "vpc-1", "router-1"));

        verify(disconnect).withContainerId("router-1");
        verify(disconnect).exec();
        // The address it was refused at is held no more.
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-low", "10.0.0.2"));
    }

    /** As a restart finds a router there before the subnet is planned; given back once the router goes. */
    @Test
    void aHeldAddressIsGivenToNoInstanceOfASubnetPlannedLaterUntilReleased() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        assertTrue(manager.holdAddress(ACCOUNT, REGION, "vpc-1", "10.0.0.10"));
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-low", "10.0.0.0/24");

        assertEquals(Optional.of("10.0.0.11"), manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-low"));
        assertFalse(manager.holdAddress(ACCOUNT, REGION, "vpc-1", "10.0.0.11"));

        manager.releaseAddress(ACCOUNT, REGION, "vpc-1", "10.0.0.10");
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-low", "10.0.0.10"));
    }

    @Test
    void aContainerDockerRefusesAtThePickedAddressIsAttachedWhereDockerPutsIt() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-low", "10.0.0.0/24");
        existingNetwork(manager.networkName(ACCOUNT, REGION, "vpc-1"), "10.0.0.0/16", ourLabels("vpc-1", "4650"),
                Map.of());
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS));
        when(docker.inspectContainerCmd("node-1")).thenReturn(inspect);
        ConnectToNetworkCmd connect = docker.connectToNetworkCmd();
        doThrow(new ConflictException("Address already in use")).doNothing().when(connect).exec();

        assertTrue(manager.attachContainer(ACCOUNT, REGION, "vpc-1", "node-1"));

        verify(connect, times(2)).exec();
        ArgumentCaptor<ContainerNetwork> endpoints = ArgumentCaptor.forClass(ContainerNetwork.class);
        verify(connect).withContainerNetwork(endpoints.capture());
        assertEquals("10.0.0.2", endpoints.getAllValues().getFirst().getIpamConfig().getIpv4Address());
        verify(connect, times(2)).withContainerId("node-1");
        verify(connect, times(2)).withNetworkId(manager.networkName(ACCOUNT, REGION, "vpc-1"));
        // The fallback omits endpoint configuration so Docker chooses its address and gateway priority.
        for (ContainerNetwork endpoint : endpoints.getAllValues()) {
            JsonNode sent = JacksonConfig.jsonMapper().valueToTree(endpoint);
            assertFalse(sent.has("GwPriority"), "guest routing retains Docker's default priority");
        }
    }

    // ─── Restart: addresses persisted instances still hold ───────────────────

    @Test
    void aReservedAddressIsNeverHandedOutAgain() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        // What a restart looks like: the lease table is empty, but a live container holds .10.
        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.10"));

        for (int i = 0; i < 20; i++) {
            assertNotEquals("10.0.1.10", manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow(),
                    "the address a restored instance still holds must not be re-allocated");
        }
    }

    @Test
    void reservingTheSameAddressTwiceRefusesTheSecondClaimWithoutThrowing() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.11"));
        assertFalse(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.11"),
                "two instances claiming one address is reported, not thrown");
    }

    @Test
    void reservingAnAddressOutsideTheSubnetRangeRefusesWithoutThrowing() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        assertFalse(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "172.31.4.9"),
                "an address from a range this subnet no longer uses cannot be reserved");
        assertFalse(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-a", "not-an-address"));
        assertFalse(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-unknown", "10.0.1.10"),
                "a subnet with no Docker-backed range has nothing to reserve in");
        // None of that poisoned the pool.
        assertTrue(manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").isPresent());
    }

    @Test
    void aReservedAddressComesBackAfterRelease() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-tiny", "10.0.9.0/28");

        assertTrue(manager.reservePrivateIp(ACCOUNT, REGION, "subnet-tiny", "10.0.9.10"));
        manager.releasePrivateIp(ACCOUNT, REGION, "subnet-tiny", "10.0.9.10");

        List<String> allocated = new ArrayList<>();
        Optional<String> next;
        while ((next = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-tiny")).isPresent()) {
            allocated.add(next.get());
        }
        assertTrue(allocated.contains("10.0.9.10"),
                "a terminated restored instance's address must return to circulation");
    }

    // ─── Launch: an address RunInstances names for itself ────────────────────

    @Test
    void aClaimedAddressIsNeverHandedOutAndLeavesTheAllocationOrderAlone() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        assertTrue(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-a", "10.0.1.250"));

        assertEquals("10.0.1.10", manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow(),
                "a claimed address must not move the cursor past it");
        List<String> allocated = new ArrayList<>();
        Optional<String> next;
        while ((next = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a")).isPresent()) {
            allocated.add(next.get());
        }
        assertFalse(allocated.contains("10.0.1.250"), "the claimed address must never be handed out");
        assertTrue(allocated.contains("10.0.1.254"), "the addresses after it are still handed out");
    }

    @Test
    void claimingALeasedOrOutOfRangeAddressRefusesWithoutThrowing() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String leased = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertFalse(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-a", leased));
        assertFalse(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-a", "172.31.4.9"));
        assertFalse(manager.claimPrivateIp(ACCOUNT, REGION, "subnet-unknown", "10.0.1.20"));
    }

    @Test
    void subnetsInTheSameVpcGetDisjointRangesOnOneNetwork() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-b", "10.0.2.0/24");

        assertEquals("10.0.1.0/24", manager.effectiveSubnetCidr(ACCOUNT, REGION, "subnet-a").orElseThrow());
        assertEquals("10.0.2.0/24", manager.effectiveSubnetCidr(ACCOUNT, REGION, "subnet-b").orElseThrow());
        // Same VPC, so the same Docker network: subnets inside a VPC route to each other in AWS.
        assertEquals(manager.networkNameFor(ACCOUNT, REGION, "vpc-1"), manager.networkNameFor(ACCOUNT, REGION, "vpc-1"));
    }

    // ─── The three substitution triggers ─────────────────────────────────────

    @Test
    void substitutesWhenTheDeclaredCidrIsOutsideRfc1918() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-public", "54.0.0.0/16");
        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-public"));
        Cidr4 effective = Cidr4.parse(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-public").orElseThrow()).orElseThrow();
        assertTrue(effective.isRfc1918());
        assertTrue(Cidr4.parse("10.240.0.0/12").orElseThrow().contains(effective));
    }

    @Test
    void substitutesWhenNoCidrIsDeclared() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-blank", null);
        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-blank"));
        assertTrue(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-blank").isPresent());
    }

    @Test
    void substitutesWhenTheDeclaredCidrCollidesWithAnExistingDockerNetwork() {
        // OrbStack's default bridge on this machine.
        existingNetwork("orbstack", "192.168.215.0/24", Map.of());

        manager.declareVpc(ACCOUNT, REGION, "vpc-clash", "192.168.215.0/24");

        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-clash"));
        Cidr4 effective = Cidr4.parse(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-clash").orElseThrow()).orElseThrow();
        assertFalse(effective.overlaps(Cidr4.parse("192.168.215.0/24").orElseThrow()));
    }

    @Test
    void twoVpcsMayDeclareTheSameCidrAndBothKeepWorking() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-1", "10.0.1.0/24");
        manager.declareVpc(ACCOUNT, REGION, "vpc-2", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-2", "subnet-2", "10.0.1.0/24");

        assertFalse(manager.isSubstituted(ACCOUNT, REGION, "vpc-1"), "the first claim keeps the declared range");
        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-2"), "the second is substituted, not rejected");

        Cidr4 first = Cidr4.parse(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").orElseThrow()).orElseThrow();
        Cidr4 second = Cidr4.parse(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-2").orElseThrow()).orElseThrow();
        assertFalse(first.overlaps(second));

        // Both still allocate: a duplicate CIDR must not leave a VPC unusable.
        String a = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-1").orElseThrow();
        String b = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-2").orElseThrow();
        assertTrue(first.containsAddress(Cidr4.parse(a + "/32").orElseThrow().network()));
        assertTrue(second.containsAddress(Cidr4.parse(b + "/32").orElseThrow().network()));
    }

    @Test
    void aSubnetOutsideItsVpcRangeIsRemappedInsideIt() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-stray", "172.16.5.0/24");

        Cidr4 effective = Cidr4.parse(manager.effectiveSubnetCidr(ACCOUNT, REGION, "subnet-stray").orElseThrow()).orElseThrow();
        assertTrue(Cidr4.parse("10.0.0.0/16").orElseThrow().contains(effective),
                "an address must be routable on the VPC's own network to mean anything");
    }

    // ─── Materialisation and attachment ──────────────────────────────────────

    @Test
    void createsTheNetworkWithTheEffectiveCidrOnFirstAttach() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isPresent());

        ArgumentCaptor<Network.Ipam> ipam = ArgumentCaptor.forClass(Network.Ipam.class);
        verify(docker.createNetworkCmd()).withIpam(ipam.capture());
        assertEquals("10.0.0.0/16", ipam.getValue().getConfig().get(0).getSubnet());
        verify(docker.connectToNetworkCmd()).withContainerId("container-1");
    }

    @Test
    void refusesToAttachAnAddressItDidNotPlan() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        // The synthesised address Ec2Service falls back to: outside the network's IPAM pool.
        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", "172.31.0.11").isEmpty());
        verify(docker, never()).connectToNetworkCmd();
    }

    @Test
    void adoptsALeftoverNetworkOnlyWhenItsSubnetIsTheOneThisVpcAllocatesFrom() {
        // A Floci restart: the bridge for vpc-1 survived, on the range vpc-1 still plans from.
        existingNetwork(manager.networkName(ACCOUNT, REGION, "vpc-1"), "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isPresent());

        verify(docker, never()).createNetworkCmd();
        assertTrue(removedNetworks.isEmpty(), "a matching network is reused, not churned");
    }

    @Test
    void connectsCurrentFlociContainerBeforeAttachingInstanceToVpcNetwork() {
        CurrentContainerNetworkResolver currentContainerNetworkResolver =
                mock(CurrentContainerNetworkResolver.class);
        when(currentContainerNetworkResolver.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        VpcNetworkManager dockerHostedManager =
                new VpcNetworkManager(config, docker, currentContainerNetworkResolver);
        String networkName = dockerHostedManager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "10.0.0.0/16", ourLabels("vpc-1", "4650"));
        dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertTrue(dockerHostedManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());

        ConnectToNetworkCmd connect = docker.connectToNetworkCmd();
        verify(connect).withContainerId("floci-container");
        verify(connect).withContainerId("instance-1");
        verify(currentContainerNetworkResolver).membershipChanged();
        verify(connect, times(2)).withNetworkId(networkName);
        ArgumentCaptor<ContainerNetwork> endpoints = ArgumentCaptor.forClass(ContainerNetwork.class);
        verify(connect, times(2)).withContainerNetwork(endpoints.capture());
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        JsonNode flociEndpoint = mapper.valueToTree(endpoints.getAllValues().get(0));
        JsonNode guestEndpoint = mapper.valueToTree(endpoints.getAllValues().get(1));
        assertEquals(-1, flociEndpoint.required("GwPriority").intValue());
        assertFalse(guestEndpoint.has("GwPriority"), "guest routing retains Docker's default priority");
        assertEquals(address, guestEndpoint.path("IPAMConfig").path("IPv4Address").asString());
    }

    @Test
    void lostAttachResponseAcceptsTheConfirmedPrivateEndpoint() {
        String address = prepareUncertainAttach();
        InspectContainerResponse inspection = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        ContainerNetwork endpoint = observedEndpoint(address);
        String networkName = manager.networkName(REGION, "vpc-1");
        when(inspection.getNetworkSettings().getNetworks()).thenReturn(Map.of(
                networkName, endpoint));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd("instance-1")).thenReturn(inspect);
        // Read once before the connect, not there yet, and again after the connect's lost response, there.
        InspectContainerResponse before = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(before.getNetworkSettings().getNetworks()).thenReturn(Map.of());
        when(inspect.exec()).thenReturn(before, inspection);

        assertEquals(Optional.of(manager.networkName(REGION, "vpc-1")),
                manager.attach(REGION, "vpc-1", "subnet-a", "instance-1", address));
        verify(docker.connectToNetworkCmd(), times(1)).exec();
    }

    /**
     * A container to be created on its VPC's network at its address: prepare makes the network and gives its name,
     * connecting nothing, and the attach that follows the create finds the container there and connects nothing.
     */
    @Test
    void aContainerCreatedOnItsNetworkAtItsAddressIsNotConnectedAgain() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");

        assertEquals(Optional.of(networkName),
                manager.prepare(ACCOUNT, REGION, "vpc-1", "subnet-a", address));
        verify(docker.createNetworkCmd()).exec();
        verify(docker, never()).connectToNetworkCmd();

        ContainerNetwork endpoint = observedEndpoint(address);
        InspectContainerResponse created = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(created.getNetworkSettings().getNetworks()).thenReturn(Map.of(networkName, endpoint));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd("instance-1")).thenReturn(inspect);
        when(inspect.exec()).thenReturn(created);

        assertEquals(Optional.of(networkName), manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address));
        verify(docker, never()).connectToNetworkCmd();
    }

    @Test
    void prepareGivesNoNetworkForAnAddressItDidNotPlan() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");

        assertTrue(manager.prepare(ACCOUNT, REGION, "vpc-1", "subnet-a", "172.31.0.11").isEmpty());
        assertTrue(manager.prepare(ACCOUNT, REGION, "vpc-1", "subnet-a", null).isEmpty());
        verify(docker, never()).createNetworkCmd();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyDualStackGuestAttachmentsRequestEndpointIpv6(boolean ipv6) {
        manager.declareVpc(REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(REGION, "subnet-a").orElseThrow();
        assertTrue(manager.attach(REGION, "vpc-1", "subnet-a", "instance-1", address, ipv6).isPresent());
        ArgumentCaptor<ContainerNetwork> endpoint = ArgumentCaptor.forClass(ContainerNetwork.class);
        verify(docker.connectToNetworkCmd()).withContainerNetwork(endpoint.capture());
        JsonNode sent = JacksonConfig.jsonMapper().valueToTree(endpoint.getValue());
        assertEquals(address, sent.path("IPAMConfig").path("IPv4Address").asString());
        if (ipv6) {
            assertEquals(Map.of("com.docker.network.endpoint.sysctls", "net.ipv6.conf.IFNAME.disable_ipv6=0"),
                    JacksonConfig.jsonMapper().convertValue(sent.required("DriverOpts"), Map.class));
        } else {
            assertFalse(sent.has("DriverOpts"), sent.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyDualStackNativeAttachmentsRequestEndpointIpv6(boolean ipv6) {
        ConnectToNetworkCmd connect = nativeHelper("native-vpc", INTERFACE_MAC);
        stubNativeDeviceCommands(INTERFACE_MAC, "10.0.1.10", 2);
        NativeVpcAddressSpace.attach(docker, config, "111111111111", REGION, "native-vpc",
                Cidr4.parse("10.0.0.0/16").orElseThrow(), Cidr4.parse("10.0.1.0/24").orElseThrow(),
                "helper", "10.0.1.10", ipv6);
        ArgumentCaptor<ContainerNetwork> endpoint = ArgumentCaptor.forClass(ContainerNetwork.class);
        verify(connect).withContainerNetwork(endpoint.capture());
        JsonNode sent = JacksonConfig.jsonMapper().valueToTree(endpoint.getValue());
        assertEquals(-1, sent.required("GwPriority").intValue());
        assertEquals(ipv6, sent.has("DriverOpts"), sent.toString());
        if (ipv6) {
            assertEquals("net.ipv6.conf.IFNAME.disable_ipv6=0",
                    sent.required("DriverOpts").required("com.docker.network.endpoint.sysctls").asString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "10.0.1.99"})
    void failedAttachCannotFallBackToAnUnconnectedOrDifferentAddress(String observedAddress) {
        String address = prepareUncertainAttach();
        InspectContainerResponse inspection = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        Map<String, ContainerNetwork> endpoints = observedAddress.isEmpty()
                ? Map.of()
                : Map.of(manager.networkName(REGION, "vpc-1"),
                        observedEndpoint(observedAddress));
        when(inspection.getNetworkSettings().getNetworks()).thenReturn(endpoints);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd("instance-1")).thenReturn(inspect);
        when(inspect.exec()).thenReturn(inspection);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.attach(REGION, "vpc-1", "subnet-a", "instance-1", address));
        assertEquals("response lost", failure.getCause().getMessage());
    }

    @Test
    void failedAttachAndInspectionPreserveBothFailures() {
        String address = prepareUncertainAttach();
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd("instance-1")).thenReturn(inspect);
        IllegalStateException inspectFailure = new IllegalStateException("daemon unavailable");
        when(inspect.exec()).thenThrow(inspectFailure);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.attach(REGION, "vpc-1", "subnet-a", "instance-1", address));
        assertEquals("response lost", failure.getCause().getMessage());
        assertSame(inspectFailure, failure.getCause().getSuppressed()[0]);
    }

    private static final String INTERFACE_MAC = "02:11:22:33:44:55";

    /** The guest namespace's endpoints, before and after the connect, as Docker reports them. */
    private void endpointsAcrossConnect(Map<String, ContainerNetwork> before, Map<String, ContainerNetwork> after) {
        InspectContainerResponse first = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(first.getNetworkSettings().getNetworks()).thenReturn(before);
        InspectContainerResponse second = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(second.getNetworkSettings().getNetworks()).thenReturn(after);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(docker.inspectContainerCmd("helper-1")).thenReturn(inspect);
        when(inspect.exec()).thenReturn(first, second);
    }

    /** Declares vpc-2 and its subnet-c, the VPC an attached interface joins, and returns its network's name. */
    private String declareInterfaceVpc() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-2", "172.31.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-2", "subnet-c", "172.31.5.0/24");
        return manager.networkName(ACCOUNT, REGION, "vpc-2");
    }

    private ContainerNetwork endpointWith(String address, String mac) {
        ContainerNetwork endpoint = observedEndpoint(address);
        when(endpoint.getMacAddress()).thenReturn(mac);
        return endpoint;
    }

    private static final String DOCKER_MAC = "02:42:ac:1f:05:09";

    private static String links(String deviceMac) {
        return "[{\"ifname\":\"lo\",\"address\":\"00:00:00:00:00:00\"},"
                + "{\"ifname\":\"eth0\",\"address\":\"02:42:ac:11:00:02\"},"
                + "{\"ifname\":\"eth1\",\"address\":\"" + deviceMac + "\"}]";
    }

    @ParameterizedTest
    @ValueSource(strings = {INTERFACE_MAC, DOCKER_MAC})
    void unpluggingRemovesOnlyTheInterfacesVpcEndpoint(String dockerMac) {
        String networkName = declareInterfaceVpc();
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-c").orElseThrow();
        endpointsAcrossConnect(Map.of(), Map.of(networkName, endpointWith(address, INTERFACE_MAC)));
        manager.attachInterface(REGION, "vpc-2", "subnet-c", "helper-1", address, INTERFACE_MAC);

        endpointsAcrossConnect(Map.of(networkName, endpointWith(address, dockerMac)),
                Map.of(networkName, endpointWith(address, dockerMac)));
        manager.namespaceCommand = (container, command) -> links(INTERFACE_MAC.toUpperCase());
        manager.detachInterface(REGION, "vpc-2", "helper-1", address, INTERFACE_MAC);
        manager.detachInterface(REGION, "vpc-never-created", "helper-1", address, INTERFACE_MAC);

        verify(docker.disconnectFromNetworkCmd(), times(1)).withNetworkId(networkName);
        verify(docker.disconnectFromNetworkCmd(), times(1)).exec();
    }

    @ParameterizedTest
    @ValueSource(strings = {"different address", "different MAC", "missing endpoint"})
    void recordOnlyDetachPreservesAnUnrelatedSharedEndpoint(String mismatch) {
        String networkName = declareInterfaceVpc();
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-c").orElseThrow();
        ContainerNetwork occupied = endpointWith(mismatch.equals("different address") ? "172.31.5.99" : address,
                DOCKER_MAC);
        endpointsAcrossConnect(Map.of(networkName, occupied),
                mismatch.equals("missing endpoint") ? Map.of() : Map.of(networkName, occupied));
        manager.namespaceCommand = (container, command) -> links(DOCKER_MAC);
        when(config.services().ec2().nativePeerDependencies()).thenReturn("[]");
        when(config.services().ec2().vpcNetworks().hotAttachEnabled()).thenReturn(true);
        Ec2ContainerManager containers = new Ec2ContainerManager(mock(ContainerBuilder.class),
                mock(ContainerLifecycleManager.class), mock(ContainerLogStreamer.class), mock(ContainerDetector.class),
                mock(DockerHostResolver.class), docker, mock(PortAllocator.class), config,
                mock(Ec2MetadataServer.class), mock(Ec2PortForwardManager.class), mock(RegionResolver.class),
                mock(ContainerNetworkReachability.class), manager, mock(ContainerReachableEndpoint.class),
                mock(SecurityGroupFirewallManager.class));
        InstanceNetworkInterface eni = new InstanceNetworkInterface();
        eni.setNetworkInterfaceId("eni-record-only");
        eni.setDeviceIndex(1);
        eni.setVpcId("vpc-2");
        eni.setSubnetId("subnet-c");
        eni.setPrivateIpAddress(address);
        eni.setMacAddress(INTERFACE_MAC);
        Instance instance = new Instance();
        instance.setInstanceId("i-guest");
        instance.setRegion(REGION);
        instance.setVpcId("vpc-home");
        instance.setDockerContainerId("helper-1");
        instance.setNetworkInterfaces(List.of(eni));
        // Materialise the VPC, but fail the plug because this namespace is already on it.
        assertThrows(IllegalStateException.class,
                () -> manager.attachInterface(REGION, "vpc-2", "subnet-c", "helper-1", address, INTERFACE_MAC));

        containers.unplugNetworkInterface(instance, eni);

        verify(docker, never()).disconnectFromNetworkCmd();
    }

    private String prepareUncertainAttach() {
        manager.declareVpc(REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        ConnectToNetworkCmd connect = docker.connectToNetworkCmd();
        doThrow(new IllegalStateException("response lost")).when(connect).exec();
        return manager.allocatePrivateIp(REGION, "subnet-a").orElseThrow();
    }

    private ContainerNetwork observedEndpoint(String address) {
        ContainerNetwork endpoint = mock(ContainerNetwork.class);
        when(endpoint.getIpAddress()).thenReturn(address);
        return endpoint;
    }

    @Test
    void theCurrentFlociContainerTakesTheLowestAddressNoOtherContainerOnTheNetworkHolds() {
        CurrentContainerNetworkResolver currentContainerNetworkResolver = mock(CurrentContainerNetworkResolver.class);
        when(currentContainerNetworkResolver.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        VpcNetworkManager dockerHostedManager = new VpcNetworkManager(config, docker, currentContainerNetworkResolver);
        Network.ContainerNetworkConfig endpoint = endpointAt("10.0.0.2/16");
        existingNetwork(dockerHostedManager.networkName(ACCOUNT, REGION, "vpc-1"), "10.0.0.0/16",
                ourLabels("vpc-1", "4650"), Map.of("instance-0", endpoint));
        dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertTrue(dockerHostedManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());

        ArgumentCaptor<ContainerNetwork> placed = ArgumentCaptor.forClass(ContainerNetwork.class);
        verify(docker.connectToNetworkCmd(), times(2)).withContainerNetwork(placed.capture());
        assertEquals(List.of("10.0.0.3", address), placed.getAllValues().stream()
                .map(network -> network.getIpamConfig().getIpv4Address()).toList());
    }

    @Test
    void doesNotReconnectCurrentFlociContainerAlreadyAttachedToVpcNetwork() {
        CurrentContainerNetworkResolver currentContainerNetworkResolver =
                mock(CurrentContainerNetworkResolver.class);
        when(currentContainerNetworkResolver.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        VpcNetworkManager dockerHostedManager =
                new VpcNetworkManager(config, docker, currentContainerNetworkResolver);
        String networkName = dockerHostedManager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "10.0.0.0/16", ourLabels("vpc-1", "4650"), Map.of(
                "floci-container", mock(Network.ContainerNetworkConfig.class)));
        dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertTrue(dockerHostedManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());

        ConnectToNetworkCmd connect = docker.connectToNetworkCmd();
        verify(connect, never()).withContainerId("floci-container");
        verify(connect).withContainerId("instance-1");
        verify(currentContainerNetworkResolver).membershipChanged();
    }

    @Test
    void deletingVpcDisconnectsFlociAndLetsTheNextVpcReuseItsDeclaredCidr() {
        VpcNetworkManager dockerHostedManager = dockerHostedManager("floci-container");
        NetworkLifecycle network = new NetworkLifecycle(dockerHostedManager, "floci-container");
        try {
            dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
            dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
            String address = dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
            assertTrue(dockerHostedManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());
            dockerHostedManager.detach(ACCOUNT, REGION, "vpc-1", "instance-1");
            dockerHostedManager.forgetSubnet(ACCOUNT, REGION, "subnet-a");

            dockerHostedManager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");
            dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-2", "10.0.0.0/16");
            dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-2", "subnet-b", "10.0.1.0/24");

            assertEquals(address, dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-b").orElseThrow(),
                    "deleting the first VPC must release its Docker IPAM reservation");
            assertTrue(existingNetworks.isEmpty());
            assertTrue(network.endpoints.isEmpty());
        } finally {
            dockerHostedManager.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deletingAdoptedVpcDisconnectsItsExistingFlociEndpoint(boolean shortContainerId) {
        String fullContainerId = "0123456789abcdef".repeat(4);
        String resolvedContainerId = shortContainerId ? fullContainerId.substring(0, 12) : fullContainerId;
        VpcNetworkManager dockerHostedManager = dockerHostedManager(resolvedContainerId);
        NetworkLifecycle network = new NetworkLifecycle(dockerHostedManager, fullContainerId);
        network.endpoints.put(fullContainerId, mock(Network.ContainerNetworkConfig.class));
        existingNetwork(network.name, "10.0.0.0/16", ourLabels("vpc-1", "4650"), network.endpoints);
        try {
            dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
            dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
            String address = dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
            assertTrue(dockerHostedManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());
            dockerHostedManager.detach(ACCOUNT, REGION, "vpc-1", "instance-1");

            dockerHostedManager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

            assertTrue(existingNetworks.isEmpty(), "an adopted self endpoint must not keep the network alive");
            assertTrue(network.endpoints.isEmpty());
        } finally {
            dockerHostedManager.shutdown();
        }
    }

    @Test
    void reapingAnOrphanedNetworkWithEndpointsReportsAMembershipChange() {
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        VpcNetworkManager dockerHostedManager = new VpcNetworkManager(config, docker, resolver);
        try {
            existingNetwork("floci-vpc-4650-us-east-1-vpc-dead", "10.7.0.0/16", ourLabels("vpc-dead", "4650"),
                    Map.of("floci-container", mock(Network.ContainerNetworkConfig.class),
                            "crashed-instance", mock(Network.ContainerNetworkConfig.class)));
            existingNetwork("floci-vpc-4650-us-east-1-vpc-gone", "10.8.0.0/16", ourLabels("vpc-gone", "4650"));

            dockerHostedManager.reconcileOrphans((region, vpcId) -> Set.of());

            assertEquals(List.of("floci-vpc-4650-us-east-1-vpc-dead", "floci-vpc-4650-us-east-1-vpc-gone"),
                    removedNetworks);
            verify(resolver, times(1)).membershipChanged();
        } finally {
            dockerHostedManager.shutdown();
        }
    }

    @Test
    void deletingVpcDisconnectsTheRecordedFlociEndpointAndLeavesOthersAttached() {
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        when(resolver.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        VpcNetworkManager dockerHostedManager = new VpcNetworkManager(config, docker, resolver);
        NetworkLifecycle network = new NetworkLifecycle(dockerHostedManager, "floci-container");
        try {
            dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
            dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
            String address = dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
            assertTrue(dockerHostedManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());
            network.endpoints.put("foreign-container", mock(Network.ContainerNetworkConfig.class));
            when(resolver.resolveContainerId()).thenReturn(Optional.of("foreign-container"));

            dockerHostedManager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

            assertEquals(Set.of("instance-1", "foreign-container"), network.endpoints.keySet(),
                    "normal teardown detaches only Floci, leaving other endpoints to drain");
            assertEquals(1, existingNetworks.size(), "Docker must retain a network with live guest endpoints");
            verify(resolver, times(2)).membershipChanged();
        } finally {
            dockerHostedManager.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deletingVpcWithoutASelfEndpointNeedsNoDisconnect(boolean resolverAvailable) {
        VpcNetworkManager hostManager = resolverAvailable
                ? dockerHostedManager(null) : new VpcNetworkManager(config, docker);
        NetworkLifecycle network = new NetworkLifecycle(hostManager, "floci-container");
        try {
            hostManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
            hostManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
            String address = hostManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
            assertTrue(hostManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());
            network.endpoints.remove("instance-1");

            hostManager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

            assertTrue(existingNetworks.isEmpty());
            verify(docker, never()).disconnectFromNetworkCmd();
        } finally {
            hostManager.shutdown();
        }
    }

    @Test
    void deletingVpcRetriesATransientFlociDisconnectFailure() throws Exception {
        TestTime time = TestTime.create();
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        when(resolver.resolveContainerId()).thenReturn(Optional.of("floci-container"));
        VpcNetworkManager dockerHostedManager = new VpcNetworkManager(config, docker, resolver, null,
                time.newScheduler());
        NetworkLifecycle network = new NetworkLifecycle(dockerHostedManager, "floci-container");
        try {
            dockerHostedManager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
            dockerHostedManager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
            String address = dockerHostedManager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
            assertTrue(dockerHostedManager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "instance-1", address).isPresent());
            dockerHostedManager.detach(ACCOUNT, REGION, "vpc-1", "instance-1");
            network.failNextDisconnect.set(true);

            dockerHostedManager.deleteVpcNetwork(ACCOUNT, REGION, "vpc-1");

            time.advance(NETWORK_REMOVAL_RETRY_DELAY.minusNanos(1));
            assertEquals(1, network.removed.getCount(), "the removal is not retried before its two seconds are up");
            assertFalse(existingNetworks.isEmpty());

            time.advance(Duration.ofNanos(1));
            assertEquals(0, network.removed.getCount(),
                    "teardown must retry disconnecting Floci before retrying network removal");
            assertTrue(network.endpoints.isEmpty());
            assertTrue(existingNetworks.isEmpty());
        } finally {
            dockerHostedManager.shutdown();
        }
    }

    private VpcNetworkManager dockerHostedManager(String containerId) {
        CurrentContainerNetworkResolver resolver = mock(CurrentContainerNetworkResolver.class);
        when(resolver.resolveContainerId()).thenReturn(Optional.ofNullable(containerId));
        return new VpcNetworkManager(config, docker, resolver);
    }

    private final class NetworkLifecycle {
        final String name;
        final Map<String, Network.ContainerNetworkConfig> endpoints = new ConcurrentHashMap<>();
        final AtomicBoolean failNextDisconnect = new AtomicBoolean();
        final CountDownLatch removed = new CountDownLatch(1);

        NetworkLifecycle(VpcNetworkManager networkManager, String selfContainerId) {
            name = networkManager.networkName(ACCOUNT, REGION, "vpc-1");
            when(docker.createNetworkCmd().exec()).thenAnswer(call -> {
                existingNetwork(name, "10.0.0.0/16", ourLabels("vpc-1", "4650"), endpoints);
                return new CreateNetworkResponse();
            });
            when(docker.connectToNetworkCmd()).thenAnswer(call -> {
                ConnectToNetworkCmd connect = mock(ConnectToNetworkCmd.class, RETURNS_SELF);
                String[] containerId = new String[1];
                when(connect.withContainerId(anyString())).thenAnswer(argument -> {
                    String requested = argument.getArgument(0);
                    containerId[0] = selfContainerId.startsWith(requested) ? selfContainerId : requested;
                    return connect;
                });
                when(connect.withNetworkId(anyString())).thenAnswer(argument -> {
                    assertEquals(name, argument.getArgument(0));
                    return connect;
                });
                doAnswer(execution -> {
                    if (endpoints.putIfAbsent(containerId[0], mock(Network.ContainerNetworkConfig.class)) != null) {
                        throw new ConflictException("container is already connected");
                    }
                    return null;
                }).when(connect).exec();
                return connect;
            });
            when(docker.disconnectFromNetworkCmd()).thenAnswer(call -> {
                DisconnectFromNetworkCmd disconnect = mock(DisconnectFromNetworkCmd.class, RETURNS_SELF);
                String[] containerId = new String[1];
                when(disconnect.withContainerId(anyString())).thenAnswer(argument -> {
                    String requested = argument.getArgument(0);
                    containerId[0] = selfContainerId.startsWith(requested) ? selfContainerId : requested;
                    return disconnect;
                });
                when(disconnect.withNetworkId(anyString())).thenAnswer(argument -> {
                    assertEquals(name, argument.getArgument(0));
                    return disconnect;
                });
                doAnswer(execution -> {
                    if (failNextDisconnect.compareAndSet(true, false)) {
                        throw new RuntimeException("temporary Docker disconnect failure");
                    }
                    endpoints.remove(containerId[0]);
                    return null;
                }).when(disconnect).exec();
                return disconnect;
            });
            when(docker.removeNetworkCmd(anyString())).thenAnswer(call -> {
                assertEquals(name, call.getArgument(0));
                RemoveNetworkCmd remove = mock(RemoveNetworkCmd.class, RETURNS_SELF);
                doAnswer(execution -> {
                    if (!endpoints.isEmpty()) {
                        throw new ConflictException("network has active endpoints");
                    }
                    existingNetworks.removeIf(network -> name.equals(network.getName()));
                    removed.countDown();
                    return null;
                }).when(remove).exec();
                return remove;
            });
        }
    }

    @Test
    void recreatesALeftoverNetworkWhoseSubnetIsNotTheRangeThisVpcAllocatesFrom() {
        // What a previous run with a different declaration leaves behind: this VPC's own network
        // name, carrying a range that has nothing to do with the addresses now being handed out.
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "172.20.0.0/16", ourLabels("vpc-1", "4650"));

        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();
        assertTrue(Cidr4.parse("10.0.1.0/24").orElseThrow()
                .containsAddress(Cidr4.parse(address + "/32").orElseThrow().network()));

        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isPresent());

        assertEquals(List.of(networkName), removedNetworks,
                "a network routing 172.20/16 cannot carry a 10.0.1.x address, so it is not adopted");
        ArgumentCaptor<Network.Ipam> ipam = ArgumentCaptor.forClass(Network.Ipam.class);
        verify(docker.createNetworkCmd()).withIpam(ipam.capture());
        assertEquals("10.0.0.0/16", ipam.getValue().getConfig().get(0).getSubnet(),
                "the network is recreated on the range the addresses actually come from");
    }

    @Test
    void keepsInstancesOnTheBridgeWhenAStaleNetworkCannotBeRemoved() {
        String networkName = manager.networkName(ACCOUNT, REGION, "vpc-1");
        existingNetwork(networkName, "172.20.0.0/16", ourLabels("vpc-1", "4650"));
        when(docker.removeNetworkCmd(anyString())).thenThrow(new RuntimeException("has active endpoints"));

        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        assertTrue(manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address).isEmpty(),
                "an unreachable private IP is a documented degradation; an address the network "
                        + "does not route is a wrong answer");
        verify(docker, never()).connectToNetworkCmd();
    }

    // ─── Small blocks: usable, or refused out loud ───────────────────────────

    @Test
    void aSubnetTooSmallForTenAddressesOfHeadroomStillAllocates() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        // A /29 holds eight addresses in total, so the usual .10 offset falls off the end of it.
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-tiny", "10.0.9.0/29");

        assertEquals("10.0.9.0/29", manager.effectiveSubnetCidr(ACCOUNT, REGION, "subnet-tiny").orElseThrow());
        List<String> allocated = new ArrayList<>();
        Optional<String> next;
        while ((next = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-tiny")).isPresent()) {
            allocated.add(next.get());
        }
        assertEquals(List.of("10.0.9.2", "10.0.9.3", "10.0.9.4", "10.0.9.5", "10.0.9.6"), allocated,
                "past the network address and the Docker gateway, and short of the broadcast address");
    }

    @Test
    void aSubnetWithNoRoomForAnyHostIsRefusedRatherThanAllocatingNothing() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-nothing", "10.0.9.0/31");

        assertTrue(manager.effectiveSubnetCidr(ACCOUNT, REGION, "subnet-nothing").isEmpty(),
                "a subnet that can never hand out an address must not claim a Docker-backed range: "
                        + "the caller has to fall back rather than read empty as exhaustion");
        assertTrue(manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-nothing").isEmpty());
    }

    @Test
    void anUnusableFallbackPrefixLengthIsClampedToOneThatCanServeHosts() {
        // Nothing bounds this config value, and a /30 block has no room for an instance at all.
        when(config.services().ec2().vpcNetworks().fallbackPrefixLength()).thenReturn(30);

        manager.declareVpc(ACCOUNT, REGION, "vpc-public", "54.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-public", "subnet-a", "54.0.1.0/24");

        Cidr4 effective = Cidr4.parse(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-public").orElseThrow()).orElseThrow();
        assertTrue(effective.prefix() <= VpcNetworkManager.MAX_ALLOCATABLE_PREFIX,
                "a configured-but-unusable prefix must not leave every substituted VPC empty");
        assertTrue(manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").isPresent(),
                "the substituted VPC has to be able to hand out an address");
    }

    @Test
    void doesNothingWhenDisabled() {
        when(config.services().ec2().vpcNetworks().enabled()).thenReturn(false);
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        assertTrue(manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").isEmpty());
        assertTrue(manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").isEmpty());
    }

    // ─── Startup reconciliation ──────────────────────────────────────────────

    @Test
    void resetRetiresOnlyOwnedNetworksAndClearsPlansWithStartupReconciliationDisabled() {
        manager.declareVpc(REGION, "vpc-reset", "10.7.0.0/16");
        manager.declareSubnet(REGION, "vpc-reset", "subnet-reset", "10.7.1.0/24");
        existingNetwork("vpc-reset", "10.7.0.0/16", newLabels("vpc-reset", "4650"),
                Map.of("emulator", new Network.ContainerNetworkConfig()));
        existingNetwork("vpc-legacy", "10.8.0.0/16", ourLabels("vpc-legacy", "4650"));
        Map<String, String> nativeLabels = new LinkedHashMap<>(newLabels("vpc-native-account", "4650"));
        nativeLabels.put(VpcNetworkManager.ADDRESS_SPACE_LABEL, "native-ipv4");
        nativeLabels.put("io.floci.account", "111122223333");
        existingNetwork("vpc-native-account", "10.11.0.0/16", nativeLabels);
        existingNetwork("vpc-other-owner", "10.9.0.0/16", newLabels("vpc-other-owner", "4620"));
        existingNetwork("user-network", "10.10.0.0/16", Map.of());
        when(config.services().ec2().vpcNetworks().reconcileOnStartup()).thenReturn(false);

        manager.resetNetworks();

        assertEquals(List.of("vpc-reset", "vpc-legacy", "vpc-native-account"), removedNetworks);
        verify(docker).disconnectFromNetworkCmd();
        assertTrue(manager.effectiveVpcCidr(REGION, "vpc-reset").isEmpty());
        assertTrue(manager.effectiveSubnetCidr(REGION, "subnet-reset").isEmpty());
    }

    @Test
    void reconcileRemovesOnlyThisEmulatorsOwnOrphans() {
        existingNetwork("floci-vpc-4650-us-east-1-vpc-dead", "10.7.0.0/16", ourLabels("vpc-dead", "4650"));
        existingNetwork("floci-vpc-4650-us-east-1-vpc-live", "10.8.0.0/16", ourLabels("vpc-live", "4650"));
        existingNetwork("floci-vpc-4620-us-east-1-vpc-other", "10.9.0.0/16", ourLabels("vpc-other", "4620"));
        existingNetwork("some-users-network", "10.10.0.0/16", Map.of());

        manager.reconcileOrphans((region, vpcId) -> "vpc-live".equals(vpcId) ? Set.of(ACCOUNT) : Set.of());

        assertEquals(List.of("floci-vpc-4650-us-east-1-vpc-dead"), removedNetworks,
                "a live VPC keeps its network, another emulator's networks are never touched, "
                        + "and networks Floci did not create are out of scope entirely");
    }

    @Test
    void reconcileDetachesAContainerTheCrashedRunLeftOnTheNetwork() {
        Map<String, Network.ContainerNetworkConfig> attached =
                Map.of("container-from-a-dead-run", new Network.ContainerNetworkConfig());
        existingNetwork("floci-vpc-4650-us-east-1-vpc-dead", "10.7.0.0/16",
                ourLabels("vpc-dead", "4650"), attached);

        manager.reconcileOrphans((region, vpcId) -> Set.of());

        // Without the disconnect Docker refuses removal with "has active endpoints", and the
        // stale IPAM reservation then pushes the next run's identical CIDR into the fallback pool.
        verify(docker).disconnectFromNetworkCmd();
        assertEquals(List.of("floci-vpc-4650-us-east-1-vpc-dead"), removedNetworks);
    }

    @Test
    void reconcileIsSkippedWhenTurnedOff() {
        when(config.services().ec2().vpcNetworks().reconcileOnStartup()).thenReturn(false);
        existingNetwork("floci-vpc-4650-us-east-1-vpc-dead", "10.7.0.0/16", ourLabels("vpc-dead", "4650"));
        manager.reconcileOrphans((region, vpcId) -> Set.of());
        assertTrue(removedNetworks.isEmpty());
    }

    @Test
    void aSurvivingNetworkForTheSameVpcIsNotReadAsACollision() {
        // What a Floci restart sees: its own bridge for vpc-1 is still up.
        existingNetwork(manager.networkName(ACCOUNT, REGION, "vpc-1"), "10.0.0.0/16", ourLabels("vpc-1", "4650"));

        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        assertFalse(manager.isSubstituted(ACCOUNT, REGION, "vpc-1"),
                "re-planning a VPC must not collide with that VPC's own surviving network");
        assertEquals("10.0.0.0/16", manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").orElseThrow());
    }

    /**
     * Two accounts' default VPCs share one id, but each account's VPC is its own: its own binding and its own
     * network, the non-default account's named with the account, the second's identical CIDR moved to the fallback
     * pool as overlapping VPCs' are, and deleting one leaves the other.
     */
    @Test
    void twoAccountsVpcsOfOneIdGetANetworkEach() {
        String vpc = "vpc-default-us-east-1";
        String subnet = "subnet-default-us-east-1-a";
        manager.declareVpc(ACCOUNT, REGION, vpc, "172.31.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, vpc, subnet, "172.31.0.0/20");
        manager.declareVpc(OTHER_ACCOUNT, REGION, vpc, "172.31.0.0/16");
        manager.declareSubnet(OTHER_ACCOUNT, REGION, vpc, subnet, "172.31.0.0/20");

        assertEquals("172.31.0.0/16", manager.effectiveVpcCidr(ACCOUNT, REGION, vpc).orElseThrow());
        assertTrue(manager.isSubstituted(OTHER_ACCOUNT, REGION, vpc));
        String own = manager.networkNameFor(ACCOUNT, REGION, vpc).orElseThrow();
        String other = manager.networkNameFor(OTHER_ACCOUNT, REGION, vpc).orElseThrow();
        assertNotEquals(own, other);
        assertFalse(own.contains(ACCOUNT), own);
        assertTrue(other.contains(OTHER_ACCOUNT), other);
        Cidr4 otherRange = Cidr4.parse(manager.effectiveSubnetCidr(OTHER_ACCOUNT, REGION, subnet).orElseThrow())
                .orElseThrow();
        String otherAddress = manager.allocatePrivateIp(OTHER_ACCOUNT, REGION, subnet).orElseThrow();
        assertTrue(otherRange.containsAddress(Cidr4.parse(otherAddress + "/32").orElseThrow().network()));
        assertTrue(manager.allocatePrivateIp(ACCOUNT, REGION, subnet).orElseThrow().startsWith("172.31."));

        manager.deleteVpcNetwork(OTHER_ACCOUNT, REGION, vpc);
        assertTrue(manager.effectiveVpcCidr(OTHER_ACCOUNT, REGION, vpc).isEmpty());
        assertEquals("172.31.0.0/16", manager.effectiveVpcCidr(ACCOUNT, REGION, vpc).orElseThrow());
    }

    // Catches: another account's surviving network for a VPC of the same id read as this account's own.
    @Test
    void anotherAccountsNetworkForTheSameVpcIdIsStillACollision() {
        Map<String, String> otherAccount = new LinkedHashMap<>(newLabels("vpc-default", "4650"));
        otherAccount.put("io.floci.account", OTHER_ACCOUNT);
        existingNetwork(manager.networkName(OTHER_ACCOUNT, REGION, "vpc-default"), "10.0.0.0/16", otherAccount);

        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.0.0.0/16");

        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-default"));
    }

    /**
     * A network labelled with an account that no longer declares its VPC is an orphan, even when another account
     * declares a VPC of the same id, as two accounts' default VPCs do.
     */
    @Test
    void aNetworkLabelledWithAnAccountIsKeptOnlyWhileThatAccountDeclaresItsVpc() {
        Map<String, String> labelled = new LinkedHashMap<>(newLabels("vpc-9", "4650"));
        labelled.put("io.floci.account", OTHER_ACCOUNT);
        String name = manager.networkName(OTHER_ACCOUNT, REGION, "vpc-9");
        existingNetwork(name, "10.9.0.0/16", labelled);

        manager.reconcileOrphans((region, vpcId) -> Set.of(ACCOUNT));

        assertEquals(List.of(name), removedNetworks);
    }

    /**
     * An older version keyed networks by Region and id alone and labelled them with no account. On the first start
     * after the upgrade, such a network belongs to the account declaring its VPC, the default account first, so a
     * custom VPC of another account keeps its live network, under the name it had, rather than being reaped.
     */
    @Test
    void anUnlabelledNetworkFromAnOlderVersionIsKeptForTheAccountDeclaringItsVpc() {
        // The name an older version gave every account's network, which the default account's still has.
        String legacy = manager.networkName(ACCOUNT, REGION, "vpc-7");
        existingNetwork(legacy, "10.7.0.0/16", newLabels("vpc-7", "4650"));

        manager.reconcileOrphans((region, vpcId) -> "vpc-7".equals(vpcId) ? Set.of(OTHER_ACCOUNT) : Set.of());
        manager.declareVpc(OTHER_ACCOUNT, REGION, "vpc-7", "10.7.0.0/16");

        assertTrue(removedNetworks.isEmpty(), "the other account's live network must not be reaped");
        assertFalse(manager.isSubstituted(OTHER_ACCOUNT, REGION, "vpc-7"), "its own network is no collision");
        assertEquals(legacy, manager.networkNameFor(OTHER_ACCOUNT, REGION, "vpc-7").orElseThrow());
    }

    // Catches: planning a VPC skipping another Region's surviving network for a VPC with the same id,
    // which then accepts an overlapping CIDR and fails when its own network is created.
    @Test
    void anotherRegionsNetworkForTheSameVpcIdIsStillACollision() {
        Map<String, String> otherRegion = new LinkedHashMap<>(newLabels("vpc-default", "4650"));
        otherRegion.put("io.floci.region", "eu-west-1");
        existingNetwork(manager.networkName(ACCOUNT, "eu-west-1", "vpc-default"), "10.0.0.0/16", otherRegion);

        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.0.0.0/16");

        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-default"),
                "eu-west-1's network for vpc-default holds 10.0.0.0/16; us-east-1's vpc-default cannot reuse it");
        assertNotEquals("10.0.0.0/16", manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-default").orElseThrow());
    }

    // The same rule through the labels a network carried before the io.floci.* keys.
    @Test
    void anotherRegionsLegacyNetworkForTheSameVpcIdIsStillACollision() {
        Map<String, String> otherRegion = new LinkedHashMap<>(ourLabels("vpc-default", "4650"));
        otherRegion.put("floci_vpc_region", "eu-west-1");
        existingNetwork("floci-aws-vpc-4650-eu-west-1-vpc-default", "10.0.0.0/16", otherRegion);

        manager.declareVpc(ACCOUNT, REGION, "vpc-default", "10.0.0.0/16");

        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-default"));
    }

    @Test
    void createdNetworkCarriesTheIdentityLabelsAndTheirLegacyAliases() {
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address);

        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("floci", "true");
        expected.put("floci_emulator", "floci-aws");
        expected.put("io.floci", "aws");
        expected.put("io.floci.service", "ec2");
        expected.put("io.floci.resource-id", "vpc-1");
        expected.put("io.floci.account", ACCOUNT);
        expected.put("io.floci.region", REGION);
        expected.put("io.floci.component", "vpc-network");
        expected.put("io.floci.owner", "4650");
        expected.put("floci_component", "ec2-vpc");
        expected.put("floci_vpc_id", "vpc-1");
        expected.put("floci_vpc_region", REGION);
        expected.put("floci_vpc_owner_port", "4650");
        assertEquals(expected, createdNetworkLabels());
    }

    @Test
    void aNamespacedEmulatorOwnsItsNetworksByNamespaceAndPort() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("alpha"));
        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");
        manager.declareSubnet(ACCOUNT, REGION, "vpc-1", "subnet-a", "10.0.1.0/24");
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-a").orElseThrow();

        manager.attach(ACCOUNT, REGION, "vpc-1", "subnet-a", "container-1", address);

        Map<String, String> labels = createdNetworkLabels();
        assertEquals("alpha/4650", labels.get("io.floci.owner"));
        assertEquals("alpha/4650", labels.get("floci_vpc_owner_port"));
    }

    /** The labels a namespaced or plain Floci wrote on a VPC network before the io.floci.owner key. */
    private static Map<String, String> preUpgradeLabels(String vpcId, String namespace) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("floci", "true");
        if (namespace != null) {
            labels.put("floci_namespace", namespace);
        }
        labels.put("floci_component", "ec2-vpc");
        labels.put("floci_vpc_id", vpcId);
        labels.put("floci_vpc_region", REGION);
        labels.put("floci_vpc_owner_port", "4650");
        return labels;
    }

    @Test
    void aPreUpgradeNetworkOfThisNamespacedEmulatorIsNotReadAsACollision() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("alpha"));
        existingNetwork(manager.networkName(ACCOUNT, REGION, "vpc-1"), "10.0.0.0/16", preUpgradeLabels("vpc-1", "alpha"));

        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        assertFalse(manager.isSubstituted(ACCOUNT, REGION, "vpc-1"),
                "a network this namespace created before the owner label took the namespace is still its own");
        assertEquals("10.0.0.0/16", manager.effectiveVpcCidr(ACCOUNT, REGION, "vpc-1").orElseThrow());
    }

    @Test
    void reconcileRemovesAPreUpgradeOrphanOnlyWhenItsNamespaceIsThisEmulators() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("alpha"));
        existingNetwork("floci-aws-alpha-vpc-4650-us-east-1-vpc-dead", "10.7.0.0/16",
                preUpgradeLabels("vpc-dead", "alpha"));
        existingNetwork("floci-aws-beta-vpc-4650-us-east-1-vpc-beta", "10.8.0.0/16",
                preUpgradeLabels("vpc-beta", "beta"));
        existingNetwork("floci-aws-vpc-4650-us-east-1-vpc-plain", "10.9.0.0/16",
                preUpgradeLabels("vpc-plain", null));

        manager.reconcileOrphans((region, vpcId) -> Set.of());

        assertEquals(List.of("floci-aws-alpha-vpc-4650-us-east-1-vpc-dead"), removedNetworks,
                "the bare port in the legacy owner key is shared by every deployment on it, so only the "
                        + "namespace label decides which pre-upgrade network is this emulator's");
    }

    @Test
    void reconcileQueriesTheNewAndLegacyKeySetsAndRemovesOrphansUnderEither() {
        existingNetwork("vpc-new", "10.7.0.0/16", newLabels("vpc-new", "4650"));
        existingNetwork("vpc-legacy", "10.8.0.0/16", ourLabels("vpc-legacy", "4650"));
        existingNetwork("vpc-both", "10.9.0.0/16", bothLabels("vpc-both", "4650"));

        manager.reconcileOrphans((region, vpcId) -> Set.of());

        assertEquals(List.of("vpc-new", "vpc-legacy", "vpc-both"), removedNetworks,
                "each network is removed once, however many of the queries list it");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> filters = ArgumentCaptor.forClass(List.class);
        verify(docker.listNetworksCmd(), times(2)).withFilter(eq("label"),
                filters.capture());
        assertEquals(List.of(Set.of("io.floci.service=ec2", "io.floci.component=vpc-network"),
                        Set.of("floci_component=ec2-vpc")),
                filters.getAllValues().stream().map(Set::copyOf).toList());
    }

    @Test
    void reconcileLeavesANetworkWhoseNewAndLegacyLabelsDisagreeAlone() {
        Map<String, String> ownerDisagrees = bothLabels("vpc-1", "4650");
        ownerDisagrees.put("floci_vpc_owner_port", "4620");
        existingNetwork("owner-disagrees", "10.7.0.0/16", ownerDisagrees);
        Map<String, String> vpcDisagrees = bothLabels("vpc-dead", "4650");
        vpcDisagrees.put("floci_vpc_id", "vpc-live");
        existingNetwork("vpc-disagrees", "10.8.0.0/16", vpcDisagrees);

        manager.reconcileOrphans((region, vpcId) -> "vpc-live".equals(vpcId) ? Set.of(ACCOUNT) : Set.of());

        assertTrue(removedNetworks.isEmpty());
    }

    @Test
    void twoNamespacedEmulatorsOnTheSamePortNeverReconcileEachOthersNetworks() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("alpha"));
        existingNetwork("alpha-dead", "10.7.0.0/16", bothLabels("vpc-a", "alpha/4650"));
        existingNetwork("beta-live", "10.8.0.0/16", bothLabels("vpc-b", "beta/4650"));
        // Written by a namespaced emulator before owners carried the namespace: a bare port no
        // longer names this deployment, so it is left alone rather than deleted.
        existingNetwork("bare-port", "10.9.0.0/16", ourLabels("vpc-c", "4650"));

        manager.reconcileOrphans((region, vpcId) -> Set.of());

        assertEquals(List.of("alpha-dead"), removedNetworks);
    }

    @Test
    void anotherNamespacesNetworkForTheSameVpcIdIsStillACollision() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("alpha"));
        existingNetwork("beta-vpc-1", "10.0.0.0/16", bothLabels("vpc-1", "beta/4650"));

        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        assertTrue(manager.isSubstituted(ACCOUNT, REGION, "vpc-1"),
                "a sibling deployment's live network holds that range; it is not this VPC's own");
    }

    @Test
    void aSurvivingNamespacedNetworkForTheSameVpcIsNotReadAsACollision() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("alpha"));
        existingNetwork("alpha-vpc-1", "10.0.0.0/16", newLabels("vpc-1", "alpha/4650"));

        manager.declareVpc(ACCOUNT, REGION, "vpc-1", "10.0.0.0/16");

        assertFalse(manager.isSubstituted(ACCOUNT, REGION, "vpc-1"));
    }

    private Map<String, String> createdNetworkLabels() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.forClass(Map.class);
        verify(docker.createNetworkCmd()).withLabels(labels.capture());
        return labels.getValue();
    }

    /** What a network created before the {@code io.floci.*} keys carries. */
    /** A container's endpoint on a network, as Docker lists it, at {@code address} with its prefix length. */
    private static Network.ContainerNetworkConfig endpointAt(String address) {
        Network.ContainerNetworkConfig endpoint = mock(Network.ContainerNetworkConfig.class);
        when(endpoint.getIpv4Address()).thenReturn(address);
        return endpoint;
    }

    private static Map<String, String> ourLabels(String vpcId, String ownerPort) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("floci_component", "ec2-vpc");
        labels.put("floci_vpc_id", vpcId);
        labels.put("floci_vpc_region", REGION);
        labels.put("floci_vpc_owner_port", ownerPort);
        return labels;
    }

    private static Map<String, String> newLabels(String vpcId, String owner) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("io.floci.service", "ec2");
        labels.put("io.floci.component", "vpc-network");
        labels.put("io.floci.resource-id", vpcId);
        labels.put("io.floci.region", REGION);
        labels.put("io.floci.owner", owner);
        return labels;
    }

    private static Map<String, String> bothLabels(String vpcId, String owner) {
        Map<String, String> labels = newLabels(vpcId, owner);
        labels.putAll(ourLabels(vpcId, owner));
        return labels;
    }

    @Test
    void subBlockAllocationSkipsTakenRanges() {
        Cidr4 parent = Cidr4.parse("10.0.0.0/16").orElseThrow();
        Cidr4 taken = Cidr4.parse("10.0.0.0/24").orElseThrow();
        assertEquals("10.0.1.0/24",
                VpcNetworkManager.allocateSubBlock(parent, 24, List.of(taken)).toString());
        assertEquals(null,
                VpcNetworkManager.allocateSubBlock(parent, 16, List.of(parent)),
                "a fully claimed parent yields nothing rather than an overlapping block");
    }

    @Test
    void anAttachedInterfaceIsPluggedWithItsOwnAddressAndMac() {
        String networkName = declareInterfaceVpc();
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-c").orElseThrow();
        endpointsAcrossConnect(Map.of(), Map.of(networkName, endpointWith(address, "02:11:22:33:44:55")));

        assertEquals(Optional.of(networkName),
                manager.attachInterface(ACCOUNT, REGION, "vpc-2", "subnet-c", "helper-1", address, INTERFACE_MAC));

        ConnectToNetworkCmd connect = docker.connectToNetworkCmd();
        verify(connect).withContainerId("helper-1");
        verify(connect).withNetworkId(networkName);
        ArgumentCaptor<ContainerNetwork> endpoint = ArgumentCaptor.forClass(ContainerNetwork.class);
        verify(connect).withContainerNetwork(endpoint.capture());
        JsonNode sent = JacksonConfig.jsonMapper().valueToTree(endpoint.getValue());
        assertEquals(address, sent.path("IPAMConfig").path("IPv4Address").asString());
        assertEquals(INTERFACE_MAC, sent.path("MacAddress").asString());
        assertFalse(sent.has("GwPriority"), "the attached device leaves the namespace's default route alone");
        verify(docker, never()).disconnectFromNetworkCmd();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void whereDockerKeepsItsOwnMacTheNamespaceOwnerGivesTheDeviceTheInterfacesMac(boolean announcementAvailable) {
        String networkName = declareInterfaceVpc();
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-c").orElseThrow();
        // Docker 25 applies an endpoint MAC only when it creates a container, not on connect.
        endpointsAcrossConnect(Map.of(), Map.of(networkName, endpointWith(address, DOCKER_MAC)));
        List<String> commands = new ArrayList<>();
        String[] device = {DOCKER_MAC};
        manager.namespaceCommand = (container, command) -> {
            assertEquals("helper-1", container);
            commands.add(String.join(" ", command));
            if (command[0].equals("sh")) {
                device[0] = INTERFACE_MAC;
                return "";
            }
            if (command[0].equals("arping") && !announcementAvailable) {
                throw new IllegalStateException("arping unavailable in this namespace");
            }
            return links(device[0]);
        };

        assertEquals(Optional.of(networkName),
                manager.attachInterface(ACCOUNT, REGION, "vpc-2", "subnet-c", "helper-1", address, INTERFACE_MAC));

        assertEquals(List.of("ip -j link",
                "sh -c ip link set dev eth1 down && ip link set dev eth1 address " + INTERFACE_MAC
                        + " && ip link set dev eth1 up",
                "ip -j link", "arping -U -c 1 -w 1 -I eth1 " + address), commands);
        verify(docker, never()).disconnectFromNetworkCmd();
    }

    @ParameterizedTest
    @ValueSource(strings = {"command fails", "device keeps Docker's MAC", "Docker reports no MAC"})
    void aDeviceThatCannotTakeTheInterfacesMacIsUnpluggedAndRefused(String damage) {
        String networkName = declareInterfaceVpc();
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-c").orElseThrow();
        endpointsAcrossConnect(Map.of(), Map.of(networkName,
                endpointWith(address, damage.equals("Docker reports no MAC") ? null : DOCKER_MAC)));
        manager.namespaceCommand = (container, command) -> {
            if (command[0].equals("sh") && damage.equals("command fails")) {
                throw new IllegalStateException("RTNETLINK answers: Operation not permitted");
            }
            return links(DOCKER_MAC);
        };

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.attachInterface(ACCOUNT, REGION, "vpc-2", "subnet-c", "helper-1", address, INTERFACE_MAC));

        assertTrue(failure.getMessage().contains("could not give the attached device the interface's MAC"),
                failure.getMessage());
        verify(docker.disconnectFromNetworkCmd()).withContainerId("helper-1");
        verify(docker.disconnectFromNetworkCmd()).withNetworkId(networkName);
    }

    @Test
    void anEndpointWithoutTheInterfacesAddressIsUnpluggedAndRefused() {
        String networkName = declareInterfaceVpc();
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-c").orElseThrow();
        endpointsAcrossConnect(Map.of(), Map.of(networkName, endpointWith("172.31.5.99", INTERFACE_MAC)));
        manager.namespaceCommand = (container, command) -> {
            throw new AssertionError("no MAC change for an endpoint with the wrong address");
        };

        assertThrows(IllegalStateException.class,
                () -> manager.attachInterface(ACCOUNT, REGION, "vpc-2", "subnet-c", "helper-1", address, INTERFACE_MAC));
        verify(docker.disconnectFromNetworkCmd()).withNetworkId(networkName);
    }

    @Test
    void aNamespaceAlreadyOnTheInterfacesVpcNetworkIsNotGivenASecondEndpoint() {
        String networkName = declareInterfaceVpc();
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-c").orElseThrow();
        endpointsAcrossConnect(Map.of(networkName, endpointWith("172.31.5.20", "02:aa:aa:aa:aa:aa")), Map.of());

        assertThrows(IllegalStateException.class,
                () -> manager.attachInterface(ACCOUNT, REGION, "vpc-2", "subnet-c", "helper-1", address, INTERFACE_MAC));
        verify(docker.connectToNetworkCmd(), never()).exec();
    }

    @Test
    void anInterfaceOffEveryPlannedNetworkOrWithoutAMacIsNotPlugged() {
        declareInterfaceVpc();
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-c").orElseThrow();

        assertTrue(manager.attachInterface(ACCOUNT, REGION, "vpc-2", "subnet-c", "helper-1", "192.168.9.9", INTERFACE_MAC)
                .isEmpty());
        assertTrue(manager.attachInterface(ACCOUNT, REGION, "vpc-9", "subnet-9", "helper-1", address, INTERFACE_MAC)
                .isEmpty());
        assertTrue(manager.attachInterface(ACCOUNT, REGION, "vpc-2", "subnet-c", "helper-1", address, null).isEmpty());
        verify(docker.connectToNetworkCmd(), never()).exec();
    }

    @Test
    void unpluggingRemovesOnlyTheInterfacesVpcEndpoint() {
        String networkName = declareInterfaceVpc();
        String address = manager.allocatePrivateIp(ACCOUNT, REGION, "subnet-c").orElseThrow();
        endpointsAcrossConnect(Map.of(), Map.of(networkName, endpointWith(address, INTERFACE_MAC)));
        manager.attachInterface(ACCOUNT, REGION, "vpc-2", "subnet-c", "helper-1", address, INTERFACE_MAC);

        manager.detachInterface(ACCOUNT, REGION, "vpc-2", "helper-1");
        manager.detachInterface(ACCOUNT, REGION, "vpc-never-created", "helper-1");

        verify(docker.disconnectFromNetworkCmd(), times(1)).withNetworkId(networkName);
        verify(docker.disconnectFromNetworkCmd(), times(1)).exec();
    }

    @ParameterizedTest
    @ValueSource(strings = {"owned", "foreign deployment", "foreign account", "foreign region", "foreign VPC",
            "different subnet", "missing network", "different address", "missing endpoint"})
    void restoringAnAttachedMacUsesOnlyTheExistingOwnedNetwork(String scenario) {
        String networkName = declareInterfaceVpc();
        String address = "172.31.5.10";
        Map<String, String> labels = newLabels("vpc-2", "4650");
        labels.put("io.floci.account", ACCOUNT);
        switch (scenario) {
            case "foreign deployment" -> labels.put("io.floci.owner", "9999");
            case "foreign account" -> labels.put("io.floci.account", OTHER_ACCOUNT);
            case "foreign region" -> labels.put("io.floci.region", "eu-west-1");
            case "foreign VPC" -> labels.put("io.floci.resource-id", "vpc-other");
            default -> { }
        }
        if (!scenario.equals("missing network")) {
            existingNetwork(networkName, scenario.equals("different subnet") ? "10.20.0.0/16" : "172.31.0.0/16",
                    labels);
        }
        Map<String, ContainerNetwork> endpoints = scenario.equals("missing endpoint") ? Map.of()
                : Map.of(networkName, endpointWith(
                        scenario.equals("different address") ? "172.31.5.99" : address, DOCKER_MAC));
        endpointsAcrossConnect(endpoints, endpoints);
        AtomicBoolean repaired = new AtomicBoolean();
        manager.namespaceCommand = (container, command) -> {
            if (command[0].equals("sh")) {
                repaired.set(true);
            }
            return links(repaired.get() ? INTERFACE_MAC : DOCKER_MAC);
        };

        manager.restoreInterface(ACCOUNT, REGION, "vpc-2", "helper-1", address, INTERFACE_MAC);

        assertEquals(scenario.equals("owned"), repaired.get());
        verify(docker.createNetworkCmd(), never()).exec();
        verify(docker.connectToNetworkCmd(), never()).exec();
        verify(docker, never()).disconnectFromNetworkCmd();
    }

    @Test
    void anOwnedEndpointCanBeDetachedAfterReconstructingTheNetworkManager() {
        String networkName = declareInterfaceVpc();
        String address = "172.31.5.10";
        Map<String, String> labels = newLabels("vpc-2", "4650");
        labels.put("io.floci.account", ACCOUNT);
        existingNetwork(networkName, "172.31.0.0/16", labels);
        Map<String, ContainerNetwork> endpoints = Map.of(networkName, endpointWith(address, DOCKER_MAC));
        endpointsAcrossConnect(endpoints, endpoints);
        manager.namespaceCommand = (container, command) -> links(INTERFACE_MAC);

        manager.detachInterface(ACCOUNT, REGION, "vpc-2", "helper-1", address, INTERFACE_MAC);

        verify(docker.disconnectFromNetworkCmd()).withNetworkId(networkName);
        verify(docker.disconnectFromNetworkCmd()).withContainerId("helper-1");
        verify(docker.disconnectFromNetworkCmd()).exec();
        verify(docker.createNetworkCmd(), never()).exec();
        verify(docker.connectToNetworkCmd(), never()).exec();
    }

    @Test
    void gatewayPriorityNetworkSerializesGwPriority() throws Exception {
        String json = JacksonConfig.jsonMapper()
                .writeValueAsString(new VpcNetworkManager.GatewayPriorityNetwork(-1));
        assertTrue(json.contains("\"GwPriority\":-1"), json);
    }
}
