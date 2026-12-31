package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.PublicApiProxySources;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.NatGatewayAddress;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.net.ClosedDevices;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.net.VpcRoutingManager;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** An interface is attached while a route pass, or what has its monitor, reads something that a read may change. */
class Ec2AttachmentDuringRoutePassTest {
    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String REGION = "us-east-1";

    private final Ec2Service service = Ec2ServiceFixtures.mockModeService();
    private final DockerClient docker = ListedContainers.of(mock(DockerClient.class));
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final VpcNetworkManager vpcs = mock(VpcNetworkManager.class);
    /** Virtual, so that two that block each other do not keep the test run from ending. */
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

    @AfterEach
    void stopThreads() {
        threads.shutdownNow();
    }

    /** Catches: the pass waited for the address lock, and its holder for the pass, until Floci was stopped. */
    @Test
    void anAttachmentAndAPassThatFollowsAGatewayBothEnd() throws Exception {
        String vpc = service.createVpc(REGION, "10.196.0.0/16", false).getVpcId();
        String subnet = service.createSubnet(REGION, vpc, "10.196.1.0/24", REGION + "a").getSubnetId();
        String other = service.createSubnet(REGION, vpc, "10.196.2.0/24", REGION + "b").getSubnetId();
        Instance instance = launch(subnet);
        String extra = createInterface(subnet);
        service.attachInternetGateway(REGION, service.createInternetGateway(REGION).getInternetGatewayId(), vpc);
        // Made before routing was enabled, which refuses new ones of its kind.
        String gateway = service.createRegionalNatGateway(REGION, vpc, List.of(), List.of(), null, false)
                .getNatGatewayId();
        VpcRoutingManager routing = enableRouting(vpc, "10.196.0.0/16");
        routing.register(namespace(vpc, instance), "helper", List.of());
        CountDownLatch attaching = new CountDownLatch(1);
        CountDownLatch passReads = new CountDownLatch(1);
        onTargetsChanged(() -> {
            // The attachment holds the address lock here and asks for its pass next. The gateway has yet to follow
            // this interface: made any earlier, the start of its gateway ahead of need could have seen to that.
            createInterface(other);
            attaching.countDown();
            awaitLatch(passReads);
        });

        CompletableFuture<?> attachment = CompletableFuture.runAsync(() ->
                service.beginNetworkInterfaceAttachment(REGION, extra, instance.getInstanceId(), 1, 0), threads);
        awaitLatch(attaching);
        AtomicReference<Thread> passing = new AtomicReference<>();
        CompletableFuture<Void> pass = CompletableFuture.runAsync(() -> {
            passing.set(Thread.currentThread());
            routing.reconcile();
        }, threads);
        // It has the monitor now and waits for the address lock, or did not need that and has ended.
        await().atMost(10, TimeUnit.SECONDS).until(() -> pass.isDone()
                || passing.get() != null && waitsInEc2(passing.get()));
        passReads.countDown();

        attachment.get(15, TimeUnit.SECONDS);
        pass.get(15, TimeUnit.SECONDS);
        NatGateway followed = service.describeNatGateways(REGION, List.of(gateway), Map.of()).getFirst();
        assertEquals(Set.of(REGION + "a", REGION + "b"), Set.copyOf(followed.getNatGatewayAddresses().stream()
                .map(NatGatewayAddress::getAvailabilityZone).toList()));
    }

    /** Catches: the same, where the route of an attached interface was looked up with the pass's monitor held. */
    @Test
    void anAttachmentAndTheRoutesOfAnotherBothEndBesideAnInterfaceWhoseInstanceIsGone() throws Exception {
        String vpc = service.createVpc(REGION, "10.196.0.0/16", false).getVpcId();
        String subnet = service.createSubnet(REGION, vpc, "10.196.1.0/24", REGION + "a").getSubnetId();
        Instance instance = launch(subnet);
        Instance gone = launch(subnet);
        String extra = createInterface(subnet);
        String left = createInterface(subnet);
        service.beginNetworkInterfaceAttachment(REGION, left, gone.getInstanceId(), 1, 0);
        NetworkInterface routed = service.createNetworkInterface(REGION, subnet, null, null, List.of(), List.of(),
                List.of());
        VpcRoutingManager routing = enableRouting(vpc, "10.196.0.0/16");
        SecurityGroupNftCompiler.Endpoint primary = namespace(vpc, instance);
        routing.register(primary, "helper", List.of());
        CountDownLatch attaching = new CountDownLatch(1);
        CountDownLatch lookedUp = new CountDownLatch(1);
        onTargetsChanged(() -> {
            // Whoever lists the interfaces from now on releases that one, under the locks this attachment holds.
            gone.setState(InstanceState.terminated());
            attaching.countDown();
            awaitLatch(lookedUp);
        });

        CompletableFuture<?> attachment = CompletableFuture.runAsync(() ->
                service.beginNetworkInterfaceAttachment(REGION, extra, instance.getInstanceId(), 1, 0), threads);
        awaitLatch(attaching);
        AtomicReference<Thread> routingThread = new AtomicReference<>();
        CompletableFuture<Void> routes = CompletableFuture.runAsync(() -> {
            routingThread.set(Thread.currentThread());
            routing.attachInterface(primary, endpoint(vpc, routed.getNetworkInterfaceId(),
                    routed.getPrivateIpAddress(), "172.18.0.11"), "eth2", ClosedDevices.NONE);
        }, threads);
        await().atMost(10, TimeUnit.SECONDS).until(() -> routes.isDone()
                || routingThread.get() != null && waitsInEc2(routingThread.get()));
        lookedUp.countDown();

        attachment.get(15, TimeUnit.SECONDS);
        routes.get(15, TimeUnit.SECONDS);
        assertEquals("available", service.describeNetworkInterfaces(REGION, List.of(left), Map.of())
                .networkInterfaces().getFirst().getStatus());
    }

    /** Catches: routes for a device whose interface a caller had deleted while its instance ended. */
    @Test
    void anInterfaceDeletedBeforeItsInstanceEndsIsNotFound() {
        String vpc = service.createVpc(REGION, "10.196.0.0/16", false).getVpcId();
        String subnet = service.createSubnet(REGION, vpc, "10.196.1.0/24", REGION + "a").getSubnetId();
        Instance instance = launch(subnet);
        String launched = instance.getNetworkInterfaces().getFirst().getNetworkInterfaceId();
        String attached = createInterface(subnet);
        service.beginNetworkInterfaceAttachment(REGION, attached, instance.getInstanceId(), 1, 0);
        for (String id : List.of(launched, attached)) {
            assertEquals(subnet, service.attachedInterfaceAsStored(ACCOUNT, REGION, id).getSubnetId());
        }
        instance.getNetworkInterfaces().forEach(eni -> eni.setDeleteOnTermination(true));
        instance.setState(InstanceState.shuttingDown());
        instance.setInterfacesFreed(true);
        for (String id : List.of(launched, attached)) {
            assertEquals(subnet, service.attachedInterfaceAsStored(ACCOUNT, REGION, id).getSubnetId());
            service.deleteNetworkInterface(REGION, id);
        }

        assertAll(List.of(launched, attached).stream().map(id -> () -> assertEquals("InvalidNetworkInterfaceID.NotFound",
                assertThrows(AwsException.class, () -> service.attachedInterfaceAsStored(ACCOUNT, REGION, id),
                        id.equals(launched) ? "launched" : "attached").getErrorCode())));
    }

    private Instance launch(String subnet) {
        Instance instance = service.runInstances(REGION, "ami-1234567890abcdef0", "t3.micro", 1, 1, null, List.of(),
                subnet, null, List.of(), null, null, null, null, 0).getInstances().getFirst();
        instance.setState(InstanceState.running());
        return instance;
    }

    /** What the first attachment does while it holds the address lock, before it asks for its pass. */
    private void onTargetsChanged(Runnable action) {
        service.addRouteTableListener(new VpcRouteTableListener() {
            @Override
            public void onRouteTableUpdated(String region, RouteTable table) {
            }

            @Override
            public void onVpcTargetsChanged(String accountId, String region, String vpcId) {
                action.run();
            }
        });
    }

    private static SecurityGroupNftCompiler.Endpoint endpoint(String vpc, String eni, String address,
                                                              String transport) {
        return new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, vpc, eni, address, transport, Set.of("sg"),
                List.of(), List.of(), false, Set.of(address));
    }

    /** Whether it waits for a lock of the EC2 service, not for one that it meets on its way there. */
    private static boolean waitsInEc2(Thread thread) {
        StackTraceElement[] stack = thread.getStackTrace();
        return thread.getState() == Thread.State.BLOCKED && stack.length > 0
                && stack[0].getClassName().equals(Ec2Service.class.getName());
    }

    private String createInterface(String subnet) {
        return service.createNetworkInterface(REGION, subnet, null, null, List.of(), List.of(), List.of())
                .getNetworkInterfaceId();
    }

    private VpcRoutingManager enableRouting(String vpc, String cidr) {
        when(config.network().vpcRouting().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.network().securityGroupEnforcement().policyWriteConcurrency()).thenReturn(8);
        when(config.services().ec2().awsFaithfulPrivateIp()).thenReturn(true);
        when(vpcs.enabled()).thenReturn(true);
        when(vpcs.effectiveVpcCidr(ACCOUNT, REGION, vpc)).thenReturn(Optional.of(cidr));
        VpcRoutingManager routing = new VpcRoutingManager(config, service, vpcs, docker, mock(ContainerBuilder.class),
                mock(ContainerLifecycleManager.class), JacksonConfig.jsonMapper(), null, new PublicApiProxySources());
        jakarta.enterprise.inject.Instance<VpcRoutingManager> managers = mock();
        when(managers.get()).thenReturn(routing);
        service.vpcRoutingManagers = managers;
        return routing;
    }

    /** The instance's own interface, whose helper takes every script. */
    private SecurityGroupNftCompiler.Endpoint namespace(String vpc, Instance instance) {
        String address = instance.getPrivateIpAddress();
        String eni = instance.getNetworkInterfaces().getFirst().getNetworkInterfaceId();
        when(docker.execCreateCmd(anyString())).thenAnswer(call -> {
            ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
            ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
            when(created.getId()).thenReturn("exec");
            when(create.exec()).thenReturn(created);
            return create;
        });
        when(docker.execStartCmd(anyString())).thenAnswer(call -> {
            ExecStartCmd start = mock(ExecStartCmd.class);
            when(start.exec(any())).thenAnswer(run -> {
                ResultCallback.Adapter<Frame> callback = run.getArgument(0);
                callback.onNext(new Frame(StreamType.STDOUT, ("[{\"ifname\":\"eth1\",\"addr_info\":[{\"local\":\""
                        + address + "\"}]}]").getBytes(StandardCharsets.UTF_8)));
                callback.onComplete();
                return callback;
            });
            return start;
        });
        InspectExecCmd inspect = mock(InspectExecCmd.class);
        InspectExecResponse exited = mock(InspectExecResponse.class);
        when(exited.getExitCodeLong()).thenReturn(0L);
        when(inspect.exec()).thenReturn(exited);
        when(docker.inspectExecCmd(anyString())).thenReturn(inspect);
        return endpoint(vpc, eni, address, "172.18.0.10");
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(20, TimeUnit.SECONDS), "timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
