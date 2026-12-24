package io.floci.aws.services.amazonmq.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.services.amazonmq.model.Broker;
import io.floci.aws.services.amazonmq.model.BrokerInstance;
import io.floci.aws.services.amazonmq.model.MqUser;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SideBySideStops;
import io.floci.aws.testutil.FreePorts;
import io.floci.aws.testutil.SharedDaemon;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.Mockito;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class RabbitMqManagerTest {

    private ContainerLifecycleManager lifecycleManager;
    private PortAllocator portAllocator;
    private RabbitMqManager manager;

    @BeforeEach
    void setUp() {
        lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        portAllocator = Mockito.mock(PortAllocator.class);
        manager = new RabbitMqManager(
                Mockito.mock(ContainerBuilder.class),
                lifecycleManager,
                Mockito.mock(ContainerLogStreamer.class),
                Mockito.mock(ContainerDetector.class),
                portAllocator,
                Mockito.mock(EmulatorConfig.class),
                Mockito.mock(RegionResolver.class));
    }

    @Test
    void aBrokersVolumeIsRemovedOnlyWhenThisFlociOwnsIt() {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.storage().mode()).thenReturn("memory");
        RabbitMqManager removing = new RabbitMqManager(Mockito.mock(ContainerBuilder.class), lifecycleManager,
                Mockito.mock(ContainerLogStreamer.class), Mockito.mock(ContainerDetector.class), portAllocator, config,
                Mockito.mock(RegionResolver.class));
        Broker broker = new Broker();
        broker.setDockerVolumeName("floci-aws-amazonmq-vol1");

        removing.removeBrokerStorage(broker);

        verify(lifecycleManager).removeOwnedVolume("floci-aws-amazonmq-vol1");
        verify(lifecycleManager, never()).removeVolume(anyString());
    }

    private static EmulatorConfig configWithDefaultPortRanges() {
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = Mockito.mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.AmazonMqServiceConfig amazonmq = Mockito.mock(EmulatorConfig.AmazonMqServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.amazonmq()).thenReturn(amazonmq);
        when(amazonmq.defaultImage()).thenReturn("rabbitmq:3.13-management");
        when(amazonmq.amqpHostPortBase()).thenReturn(5672);
        when(amazonmq.amqpHostPortMax()).thenReturn(5699);
        when(amazonmq.consoleHostPortBase()).thenReturn(15672);
        when(amazonmq.consoleHostPortMax()).thenReturn(15699);
        EmulatorConfig.DockerConfig docker = Mockito.mock(EmulatorConfig.DockerConfig.class);
        when(config.docker()).thenReturn(docker);
        when(docker.network()).thenReturn(Optional.empty());
        when(docker.logMaxSize()).thenReturn("10m");
        when(docker.logMaxFile()).thenReturn("3");
        EmulatorConfig.StorageConfig storage = Mockito.mock(EmulatorConfig.StorageConfig.class);
        when(config.storage()).thenReturn(storage);
        when(storage.hostPersistentPath()).thenReturn("floci-data");
        return config;
    }

    private static ContainerBuilder.Builder selfReturningBuilder(ContainerBuilder containerBuilder) {
        ContainerBuilder.Builder builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        return builder;
    }

    private static RegionResolver regionResolver() {
        return new RegionResolver("us-east-1", "000000000000");
    }

    private Broker broker(String brokerId) {
        return new Broker(brokerId, "arn", "name", "RABBITMQ", "3.13",
                "SINGLE_INSTANCE", "mq.t3.micro");
    }

    /** A manager over {@code portAllocator} whose containers answer on the given host ports. */
    private static RabbitMqManager startingManager(ContainerBuilder containerBuilder, PortAllocator portAllocator,
                                                   int amqpPort, int consolePort) {
        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of(
                        5672, new ContainerLifecycleManager.EndpointInfo("localhost", amqpPort),
                        15672, new ContainerLifecycleManager.EndpointInfo("localhost", consolePort))));
        return new RabbitMqManager(containerBuilder, lifecycleManager, Mockito.mock(ContainerLogStreamer.class),
                Mockito.mock(ContainerDetector.class), portAllocator, configWithDefaultPortRanges(), regionResolver());
    }

    /**
     * #5664: every broker container runs as one fixed node name, which names its data directory, so a later
     * container on the volume finds the same node; the broker records it and the host ports it was published on.
     */
    @Test
    void aBrokerContainerRunsAsAFixedNodeName() {
        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = selfReturningBuilder(containerBuilder);
        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocate(5672, 5699)).thenReturn(5680);
        when(portAllocator.allocate(15672, 15699)).thenReturn(15680);
        Broker broker = broker("b-1");
        broker.setUsers(List.of(new MqUser("admin", "AdminPass123", true, null)));

        startingManager(containerBuilder, portAllocator, 5680, 15680).startContainer(broker);

        verify(builder).withEnv("RABBITMQ_NODENAME", "rabbit@localhost");
        verify(builder).withEnv("RABBITMQ_DEFAULT_USER", "admin");
        assertEquals("rabbit@localhost", broker.getNodeName());
        assertEquals(5680, broker.getAmqpHostPort());
        assertEquals(15680, broker.getConsoleHostPort());
    }

    /**
     * A restored broker's node already holds its users, and its admin password was never stored: its container is
     * started without seeding anyone, on the host ports it had.
     */
    @Test
    void aRestoredBrokerSeedsNoUserAndGetsItsHostPortsBack() {
        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = selfReturningBuilder(containerBuilder);
        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocateIfFree(5680)).thenReturn(OptionalInt.of(5680));
        when(portAllocator.allocateIfFree(15680)).thenReturn(OptionalInt.of(15680));
        Broker broker = restoredBroker(5680, 15680);

        startingManager(containerBuilder, portAllocator, 5680, 15680).restoreContainer(broker);

        verify(builder).withEnv("RABBITMQ_NODENAME", "rabbit@localhost");
        verify(builder, never()).withEnv(eq("RABBITMQ_DEFAULT_USER"), anyString());
        verify(builder, never()).withEnv(eq("RABBITMQ_DEFAULT_PASS"), anyString());
        verify(builder).withPortBinding(5672, 5680);
        verify(builder).withPortBinding(15672, 15680);
        verify(portAllocator, never()).allocate(Mockito.anyInt(), Mockito.anyInt());
        assertEquals("amqp://localhost:5680", broker.getBrokerInstances().get(0).getEndpoints().get(0));
    }

    /** A host port taken meanwhile, or outside today's range, is replaced by a new one. */
    @Test
    void aRestoredBrokerGetsNewHostPortsForOnesTakenOrOutOfRange() {
        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = selfReturningBuilder(containerBuilder);
        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocateIfFree(5680)).thenReturn(OptionalInt.empty());
        when(portAllocator.allocate(5672, 5699)).thenReturn(5681);
        when(portAllocator.allocate(15672, 15699)).thenReturn(15681);
        Broker broker = restoredBroker(5680, 25000);

        startingManager(containerBuilder, portAllocator, 5681, 15681).restoreContainer(broker);

        verify(builder).withPortBinding(5672, 5681);
        verify(builder).withPortBinding(15672, 15681);
        verify(portAllocator, never()).allocateIfFree(25000);
        assertEquals(5681, broker.getAmqpHostPort());
        assertEquals(15681, broker.getConsoleHostPort());
    }

    /**
     * A restore runs outside any request, where the resolver answers the default account: the container's label and
     * the log group take the account the broker belongs to.
     */
    @Test
    void aRestoredBrokerOfAnotherAccountIsLabelledAndLoggedInIt() {
        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = selfReturningBuilder(containerBuilder);
        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocateIfFree(Mockito.anyInt())).thenAnswer(free -> OptionalInt.of(free.getArgument(0)));
        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(5672, new ContainerLifecycleManager.EndpointInfo("localhost", 5680),
                        15672, new ContainerLifecycleManager.EndpointInfo("localhost", 15680))));
        ContainerLogStreamer logStreamer = Mockito.mock(ContainerLogStreamer.class);
        Broker broker = restoredBroker(5680, 15680);
        broker.setAccountId("111111111111");
        broker.setBrokerArn("arn:aws:mq:eu-west-1:111111111111:broker:name:b-1");

        new RabbitMqManager(containerBuilder, lifecycleManager, logStreamer, Mockito.mock(ContainerDetector.class),
                portAllocator, configWithDefaultPortRanges(), regionResolver()).restoreContainer(broker);

        verify(builder).withLabels(Map.of("io.floci", "aws", "io.floci.service", "amazonmq",
                "io.floci.resource-id", "b-1", "io.floci.account", "111111111111", "io.floci.region", "eu-west-1",
                ContainerStorageHelper.OWNER_LABEL, "0"));
        verify(logStreamer).attachPolledForAccount(eq("111111111111"), eq("container-id"), anyString(), any(),
                eq("eu-west-1"), anyString());
    }

    /**
     * A container that started but could not be wired up is removed and its host ports handed back, and the broker
     * records no node name, so a failed broker is not taken for one that ran.
     */
    @Test
    void aContainerThatCannotBeWiredUpIsRemoved() {
        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        selfReturningBuilder(containerBuilder);
        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocate(5672, 5699)).thenReturn(5680);
        when(portAllocator.allocate(15672, 15699)).thenReturn(15680);
        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(5672, new ContainerLifecycleManager.EndpointInfo("localhost", 5680),
                        15672, new ContainerLifecycleManager.EndpointInfo("localhost", 15680))));
        ContainerLogStreamer logStreamer = Mockito.mock(ContainerLogStreamer.class);
        when(logStreamer.attachPolledForAccount(any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("log group refused"));
        RabbitMqManager manager = new RabbitMqManager(containerBuilder, lifecycleManager, logStreamer,
                Mockito.mock(ContainerDetector.class), portAllocator, configWithDefaultPortRanges(), regionResolver());
        Broker broker = broker("b-1");

        assertThrows(IllegalStateException.class, () -> manager.startContainer(broker));

        verify(lifecycleManager).stopAndRemove("container-id", null);
        verify(portAllocator).release(5680);
        verify(portAllocator).release(15680);
        assertNull(broker.getNodeName());
        assertNull(broker.getContainerId());
        manager.stopAll();
        verify(lifecycleManager, Mockito.times(1)).stopAndRemove(anyString(), any());
    }

    // Catches: a broker taken for removed, and its ports given away, while its container still runs on them.
    @Test
    void removingABrokerThrowsWhileItsContainerStaysAndTakesItsVolumeOnceItIsGone() {
        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        RabbitMqManager manager = managerWithARunningBroker(lifecycleManager, portAllocator);
        Broker broker = broker("b-1");
        broker.setDockerVolumeName("volume-1");
        doThrow(new IllegalStateException("daemon busy")).doNothing()
                .when(lifecycleManager).stopAndRemoveStrict("container-id", null);

        assertThrows(IllegalStateException.class, () -> manager.removeBroker(broker));
        verify(portAllocator, never()).release(5680);
        verify(lifecycleManager, never()).removeOwnedVolumeStrict(anyString());
        manager.removeBroker(broker);

        verify(portAllocator).release(5680);
        verify(portAllocator).release(15680);
        verify(lifecycleManager).removeOwnedVolumeStrict("volume-1");
        doThrow(new IllegalStateException("volume in use")).when(lifecycleManager).removeOwnedVolumeStrict("volume-1");
        assertThrows(IllegalStateException.class, () -> manager.removeBroker(broker));
    }

    @Test
    void aBrokerOfAnEarlierRunIsRemovedByItsRecordAndItsContainersNames() {
        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        RabbitMqManager manager = managerWithARunningBroker(lifecycleManager, Mockito.mock(PortAllocator.class));
        Broker earlier = broker("b-2");
        earlier.setContainerId("recorded-id");
        when(lifecycleManager.ownContainerId(eq("recorded-id"), any())).thenReturn(Optional.of("recorded-id"));
        when(lifecycleManager.ownContainerId(eq("floci-aws-amazonmq-b-2"), any())).thenReturn(Optional.of("left-id"));
        when(lifecycleManager.ownContainerId(eq("floci-amazonmq-b-2"), any())).thenReturn(Optional.of("legacy-id"));

        manager.removeBrokerForReset(earlier);

        verify(lifecycleManager).removeIfExistsStrict("recorded-id");
        verify(lifecycleManager).removeIfExistsStrict("left-id");
        verify(lifecycleManager).removeIfExistsStrict("legacy-id");
        verify(lifecycleManager, never()).stopAndRemoveStrict(anyString(), any());
    }

    // Catches: a start, a delete or a reset that removes a container this Floci did not make, or a delete or a reset
    // that such a container fails for good. The copied record names the container too.
    @Test
    void anotherFlocisContainerUnderTheBrokersNameStaysAndFailsOnlyAStart() {
        String name = "floci-aws-amazonmq-b-1";
        DockerClient docker = SharedDaemon.holdingAnotherFlocis(name, "amazonmq");
        RabbitMqManager onSharedDaemon = managerOn(SharedDaemon.lifecycleOn(docker));
        Broker copied = broker("b-1");
        copied.setContainerId(SharedDaemon.HELD_ID);

        SharedDaemon.assertLeavesAlone(docker, name, () -> onSharedDaemon.stopContainer(broker("b-1")));
        SharedDaemon.assertLeavesAlone(docker, SharedDaemon.HELD_ID, () -> onSharedDaemon.stopContainer(copied));
        SharedDaemon.assertLeavesAlone(docker, name, () -> onSharedDaemon.removeBroker(broker("b-1")));
        SharedDaemon.assertLeavesAlone(docker, name, () -> onSharedDaemon.removeBrokerForReset(broker("b-1")));
        SharedDaemon.assertRefusesToStart(docker, name, () -> onSharedDaemon.startContainer(broker("b-1")));
        SharedDaemon.assertRefusesToStart(docker, name, () -> onSharedDaemon.restoreContainer(copied));
    }

    // Catches: a restart after an update that fails on the container this Floci itself left before it set owner labels.
    @Test
    void aStartRemovesTheContainerItsRecordNamesFromBeforeOwnerLabels() {
        DockerClient docker = SharedDaemon.holding("floci-aws-amazonmq-b-1",
                Map.of(ContainerStorageHelper.SERVICE_LABEL, "amazonmq"));
        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocateIfFree(Mockito.anyInt())).thenThrow(new IllegalStateException("no port left"));
        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        selfReturningBuilder(containerBuilder);
        Broker recorded = restoredBroker(5680, 15680);
        recorded.setContainerId(SharedDaemon.HELD_ID);

        // Past the leftover, the start ends at its ports.
        IllegalStateException ended = assertThrows(IllegalStateException.class, () -> new RabbitMqManager(
                containerBuilder, SharedDaemon.lifecycleOn(docker), Mockito.mock(ContainerLogStreamer.class),
                Mockito.mock(ContainerDetector.class), portAllocator, configWithDefaultPortRanges(), regionResolver())
                .restoreContainer(recorded));

        assertEquals("no port left", ended.getMessage());
        verify(docker).removeContainerCmd(SharedDaemon.HELD_ID);
    }

    private static RabbitMqManager managerOn(ContainerLifecycleManager lifecycleManager) {
        EmulatorConfig config = configWithDefaultPortRanges();
        when(config.storage().mode()).thenReturn("memory");
        return new RabbitMqManager(Mockito.mock(ContainerBuilder.class), lifecycleManager,
                Mockito.mock(ContainerLogStreamer.class), Mockito.mock(ContainerDetector.class),
                Mockito.mock(PortAllocator.class), config, regionResolver());
    }

    // Catches: a container of this process given up for want of Docker, or a reset that fails for one that is not.
    @Test
    void aResetGivesUpOnlyWhatThisProcessDoesNotRun() {
        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        RabbitMqManager manager = managerWithARunningBroker(lifecycleManager, Mockito.mock(PortAllocator.class));
        when(lifecycleManager.givesUpForReset(anyString(), eq(false))).thenReturn(true);

        manager.removeBrokerForReset(broker("b-2"));
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString());
        verify(lifecycleManager, never()).removeOwnedVolumeStrict(anyString());

        manager.removeBrokerForReset(broker("b-1"));
        verify(lifecycleManager).stopAndRemoveStrict("container-id", null);
    }

    @Test
    void aResetRemovesTheContainersNoBrokerIsStoredFor() {
        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        RabbitMqManager manager = managerWithARunningBroker(lifecycleManager, Mockito.mock(PortAllocator.class));
        doThrow(new IllegalStateException("daemon busy")).doNothing()
                .when(lifecycleManager).stopAndRemoveStrict("container-id", null);

        assertThrows(IllegalStateException.class, manager::removeContainersForReset);
        manager.removeContainersForReset();
        manager.removeContainersForReset();

        verify(lifecycleManager, Mockito.times(2)).stopAndRemoveStrict("container-id", null);
    }

    /** A manager in memory mode running the container {@code container-id} of the broker {@code b-1}. */
    private RabbitMqManager managerWithARunningBroker(ContainerLifecycleManager lifecycleManager,
                                                      PortAllocator portAllocator) {
        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        selfReturningBuilder(containerBuilder);
        when(portAllocator.allocate(5672, 5699)).thenReturn(5680);
        when(portAllocator.allocate(15672, 15699)).thenReturn(15680);
        when(lifecycleManager.createAndStart(any())).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(5672, new ContainerLifecycleManager.EndpointInfo("localhost", 5680),
                        15672, new ContainerLifecycleManager.EndpointInfo("localhost", 15680))));
        EmulatorConfig config = configWithDefaultPortRanges();
        when(config.storage().mode()).thenReturn("memory");
        RabbitMqManager running = new RabbitMqManager(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerLogStreamer.class), Mockito.mock(ContainerDetector.class), portAllocator, config,
                regionResolver());
        running.startContainer(broker("b-1"));
        return running;
    }

    @Test
    void shutdownStopsTheBrokersSideBySide() {
        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        selfReturningBuilder(containerBuilder);
        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        Map<Integer, ContainerLifecycleManager.EndpointInfo> endpoints = Map.of(
                5672, new ContainerLifecycleManager.EndpointInfo("localhost", 5680),
                15672, new ContainerLifecycleManager.EndpointInfo("localhost", 15680));
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-1", endpoints),
                new ContainerLifecycleManager.ContainerInfo("container-2", endpoints));
        RabbitMqManager manager = new RabbitMqManager(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerLogStreamer.class), Mockito.mock(ContainerDetector.class),
                Mockito.mock(PortAllocator.class), configWithDefaultPortRanges(), regionResolver());
        manager.startContainer(broker("b-1"));
        manager.startContainer(broker("b-2"));
        SideBySideStops stops = new SideBySideStops(2);
        Mockito.doAnswer(stops).when(lifecycleManager).stopAndRemove(anyString(), any());

        manager.stopAll();

        stops.assertBegunTogether();
        verify(lifecycleManager).stopAndRemove(eq("container-1"), any());
        verify(lifecycleManager).stopAndRemove(eq("container-2"), any());
    }

    /**
     * A container that outlived Floci is kept when it is running and answers on the console the broker's record
     * names, and shutdown then removes it; one that is gone, stopped or not answering is not.
     */
    @Test
    void aRunningContainerAnsweringOnTheBrokersConsoleIsKept() throws Exception {
        HttpServer console = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        console.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        console.start();
        try {
            ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
            Container running = Mockito.mock(Container.class);
            when(running.getState()).thenReturn("running");
            when(running.getId()).thenReturn("survivor");
            EmulatorConfig config = configWithDefaultPortRanges();
            String owner = ContainerStorageHelper.ownerIdentity(config);
            when(running.getLabels()).thenReturn(Map.of(ContainerStorageHelper.SERVICE_LABEL, "amazonmq",
                    ContainerStorageHelper.OWNER_LABEL, owner));
            Container stopped = Mockito.mock(Container.class);
            when(stopped.getState()).thenReturn("exited");
            when(lifecycleManager.findByName(ContainerStorageHelper.dockerName(config, "amazonmq-b-running")))
                    .thenReturn(Optional.of(running));
            when(lifecycleManager.findByName(ContainerStorageHelper.dockerName(config, "amazonmq-b-stopped")))
                    .thenReturn(Optional.of(stopped));
            Container silent = Mockito.mock(Container.class);
            when(silent.getState()).thenReturn("running");
            when(silent.getId()).thenReturn("silent");
            when(silent.getLabels()).thenReturn(Map.of(ContainerStorageHelper.SERVICE_LABEL, "amazonmq"));
            when(lifecycleManager.findByName(ContainerStorageHelper.dockerName(config, "amazonmq-b-silent")))
                    .thenReturn(Optional.of(silent));
            Container legacy = Mockito.mock(Container.class);
            when(legacy.getState()).thenReturn("running");
            when(legacy.getId()).thenReturn("legacy-survivor");
            when(legacy.getLabels()).thenReturn(Map.of(ContainerStorageHelper.SERVICE_LABEL, "amazonmq"));
            Container another = Mockito.mock(Container.class);
            when(another.getState()).thenReturn("running");
            when(another.getId()).thenReturn("another-flocis");
            when(another.getLabels()).thenReturn(Map.of(ContainerStorageHelper.SERVICE_LABEL, "amazonmq",
                    ContainerStorageHelper.OWNER_LABEL, "another-floci"));
            when(lifecycleManager.findByName(ContainerStorageHelper.dockerName(config, "amazonmq-b-another")))
                    .thenReturn(Optional.of(another));
            when(lifecycleManager.findByName(ContainerStorageHelper.legacyDockerName(config,
                    ContainerStorageHelper.dockerName(config, "amazonmq-b-legacy")))).thenReturn(Optional.of(legacy));
            RabbitMqManager manager = new RabbitMqManager(Mockito.mock(ContainerBuilder.class), lifecycleManager,
                    Mockito.mock(ContainerLogStreamer.class), Mockito.mock(ContainerDetector.class),
                    Mockito.mock(PortAllocator.class), config, regionResolver());
            String consoleUrl = "http://127.0.0.1:" + console.getAddress().getPort();

            assertTrue(manager.adoptRunningContainer(brokerAnswering("b-running", consoleUrl)));
            assertFalse(manager.adoptRunningContainer(brokerAnswering("b-stopped", consoleUrl)));
            assertFalse(manager.adoptRunningContainer(brokerAnswering("b-gone", consoleUrl)));
            assertFalse(manager.adoptRunningContainer(brokerAnswering("b-another", consoleUrl)));
            String silentUrl = "http://127.0.0.1:" + FreePorts.anyInterfacePort();
            assertFalse(manager.adoptRunningContainer(brokerAnswering("b-silent", silentUrl)));
            // A broker created before the floci-aws- prefix runs in a container of the old name.
            assertTrue(manager.adoptRunningContainer(brokerAnswering("b-legacy", consoleUrl)));

            manager.stopAll();
            verify(lifecycleManager).stopAndRemove(eq("survivor"), any());
            verify(lifecycleManager).stopAndRemove(eq("legacy-survivor"), any());
            verify(lifecycleManager, never()).stopAndRemove(eq("another-flocis"), any());
            assertFalse(manager.adoptRunningContainer(brokerAnswering("b-running", consoleUrl)),
                    "nothing is adopted once shutdown removed the containers");
        } finally {
            console.stop(0);
        }
    }

    /** Once shutdown has removed the containers, no broker container starts. */
    @Test
    void noContainerStartsAfterShutdown() {
        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        selfReturningBuilder(containerBuilder);
        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        RabbitMqManager manager = new RabbitMqManager(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerLogStreamer.class), Mockito.mock(ContainerDetector.class),
                Mockito.mock(PortAllocator.class), configWithDefaultPortRanges(), regionResolver());

        manager.stopAll();

        assertThrows(RabbitMqManager.ShuttingDownException.class,
                () -> manager.restoreContainer(restoredBroker(5680, 15680)));
        verify(lifecycleManager, never()).createAndStart(any());
    }

    /**
     * A start still running when shutdown removes the containers, as a restore's can be while its image pulls,
     * removes its own container and hands its host ports back, rather than leave the container behind.
     */
    @Test
    void aStartShutdownOvertakesRemovesItsContainer() {
        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        selfReturningBuilder(containerBuilder);
        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocateIfFree(Mockito.anyInt())).thenAnswer(free -> OptionalInt.of(free.getArgument(0)));
        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        RabbitMqManager[] manager = new RabbitMqManager[1];
        when(lifecycleManager.createAndStart(any())).thenAnswer(create -> {
            manager[0].stopAll();
            return new ContainerLifecycleManager.ContainerInfo("container-id", Map.of(
                    5672, new ContainerLifecycleManager.EndpointInfo("localhost", 5680),
                    15672, new ContainerLifecycleManager.EndpointInfo("localhost", 15680)));
        });
        manager[0] = new RabbitMqManager(containerBuilder, lifecycleManager, Mockito.mock(ContainerLogStreamer.class),
                Mockito.mock(ContainerDetector.class), portAllocator, configWithDefaultPortRanges(), regionResolver());

        assertThrows(RabbitMqManager.ShuttingDownException.class,
                () -> manager[0].restoreContainer(restoredBroker(5680, 15680)));

        verify(lifecycleManager).stopAndRemove("container-id", null);
        verify(portAllocator).release(5680);
        verify(portAllocator).release(15680);
        manager[0].stopAll();
        verify(lifecycleManager, Mockito.times(1)).stopAndRemove(anyString(), any());
    }

    private Broker brokerAnswering(String brokerId, String consoleUrl) {
        Broker broker = broker(brokerId);
        broker.setBrokerInstances(List.of(new BrokerInstance(consoleUrl, List.of(), "127.0.0.1")));
        return broker;
    }

    /** A broker reloaded from storage: its admin user has no password, and it had the given host ports. */
    private Broker restoredBroker(int amqpPort, int consolePort) {
        Broker broker = broker("b-1");
        broker.setUsers(List.of(new MqUser("admin", null, true, null)));
        broker.setNodeName("rabbit@localhost");
        broker.setAmqpHostPort(amqpPort);
        broker.setConsoleHostPort(consolePort);
        return broker;
    }

    @Test
    void startContainerLabelsContainerWithResourceIdentity() {
        EmulatorConfig config = configWithDefaultPortRanges();

        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of(
                        5672, new ContainerLifecycleManager.EndpointInfo("localhost", 5672),
                        15672, new ContainerLifecycleManager.EndpointInfo("localhost", 15672))));

        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = selfReturningBuilder(containerBuilder);

        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocate(5672, 5699)).thenReturn(5672);
        when(portAllocator.allocate(15672, 15699)).thenReturn(15672);

        RabbitMqManager manager = new RabbitMqManager(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerLogStreamer.class), Mockito.mock(ContainerDetector.class),
                portAllocator, config, regionResolver());

        manager.startContainer(broker("b-1"));

        verify(builder).withLabels(Map.of(
                "io.floci", "aws",
                "io.floci.service", "amazonmq",
                "io.floci.resource-id", "b-1",
                "io.floci.account", "000000000000",
                "io.floci.region", "us-east-1",
                ContainerStorageHelper.OWNER_LABEL, "0"));
    }

    @Test
    void aBrokerVolumeIsMountedOnlyWhenThisFlociOwnsIt() {
        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of(
                        5672, new ContainerLifecycleManager.EndpointInfo("localhost", 5672),
                        15672, new ContainerLifecycleManager.EndpointInfo("localhost", 15672))));
        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = selfReturningBuilder(containerBuilder);
        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocate(5672, 5699)).thenReturn(5672);
        when(portAllocator.allocate(15672, 15699)).thenReturn(15672);
        RabbitMqManager manager = new RabbitMqManager(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerLogStreamer.class), Mockito.mock(ContainerDetector.class),
                portAllocator, configWithDefaultPortRanges(), regionResolver());
        Broker broker = broker("b-1");
        broker.setDockerVolumeName("floci-aws-amazonmq-b-1");

        manager.startContainer(broker);

        verify(lifecycleManager).ensureOwnedVolume("floci-aws-amazonmq-b-1", Map.of());
        verify(lifecycleManager, never()).ensureVolume(anyString());
        verify(builder).withNamedVolume("floci-aws-amazonmq-b-1", "/var/lib/rabbitmq");
    }

    @Test
    void aBrokerVolumeThatIsNotThisFlocisIsNotMountedAndThePortsAreReleased() {
        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        doThrow(new IllegalStateException("held by a volume Floci did not create"))
                .when(lifecycleManager).ensureOwnedVolume("floci-aws-amazonmq-b-1", Map.of());
        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = selfReturningBuilder(containerBuilder);
        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocate(5672, 5699)).thenReturn(5672);
        when(portAllocator.allocate(15672, 15699)).thenReturn(15672);
        RabbitMqManager manager = new RabbitMqManager(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerLogStreamer.class), Mockito.mock(ContainerDetector.class),
                portAllocator, configWithDefaultPortRanges(), regionResolver());
        Broker broker = broker("b-1");
        broker.setDockerVolumeName("floci-aws-amazonmq-b-1");

        assertThrows(IllegalStateException.class, () -> manager.startContainer(broker));

        verify(builder, never()).withNamedVolume(anyString(), anyString());
        verify(lifecycleManager, never()).createAndStart(any());
        verify(portAllocator).release(5672);
        verify(portAllocator).release(15672);
    }

    /**
     * Regression for #3240: with Floci itself running in Docker, the AMQP and console
     * ports used to be expose-only, so a client on the host (e.g. a local app dialing
     * amqp://localhost:5672) could never reach the broker. No Floci-internal proxy
     * fronts RabbitMQ, so the host-port binding must be published in that topology
     * too, from the configured ranges, while DescribeBroker keeps reporting the
     * container-network address sibling containers use.
     */
    @Test
    void startContainerPublishesHostPortsWhenRunningInContainer() {
        EmulatorConfig config = configWithDefaultPortRanges();

        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of(
                        5672, new ContainerLifecycleManager.EndpointInfo("172.17.0.5", 5672),
                        15672, new ContainerLifecycleManager.EndpointInfo("172.17.0.5", 15672))));

        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = selfReturningBuilder(containerBuilder);

        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocate(5672, 5699)).thenReturn(5673);
        when(portAllocator.allocate(15672, 15699)).thenReturn(15673);

        ContainerDetector containerDetector = Mockito.mock(ContainerDetector.class);
        when(containerDetector.isRunningInContainer()).thenReturn(true);

        RabbitMqManager manager = new RabbitMqManager(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerLogStreamer.class), containerDetector,
                portAllocator, config, regionResolver());

        Broker broker = broker("b-1");
        manager.startContainer(broker);

        verify(builder).withPortBinding(5672, 5673);
        verify(builder).withPortBinding(15672, 15673);
        verify(builder, never()).withExposedPort(Mockito.anyInt());
        verify(builder, never()).withDynamicPort(Mockito.anyInt());
        assertEquals(List.of("amqp://172.17.0.5:5672"),
                broker.getBrokerInstances().get(0).getEndpoints());
        assertEquals("http://172.17.0.5:15672", broker.getBrokerInstances().get(0).getConsoleURL());
    }

    /** Container logs stream to the log group DescribeBroker names as generalLogGroup. */
    @Test
    void startContainerStreamsLogsToGeneralLogGroup() {
        EmulatorConfig config = configWithDefaultPortRanges();

        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of(
                        5672, new ContainerLifecycleManager.EndpointInfo("localhost", 5672),
                        15672, new ContainerLifecycleManager.EndpointInfo("localhost", 15672))));

        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        selfReturningBuilder(containerBuilder);

        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocate(5672, 5699)).thenReturn(5672);
        when(portAllocator.allocate(15672, 15699)).thenReturn(15672);

        ContainerLogStreamer logStreamer = Mockito.mock(ContainerLogStreamer.class);
        RabbitMqManager manager = new RabbitMqManager(containerBuilder, lifecycleManager,
                logStreamer, Mockito.mock(ContainerDetector.class),
                portAllocator, config, regionResolver());

        Broker broker = broker("b-1");
        manager.startContainer(broker);

        assertEquals("/aws/amazonmq/broker/b-1/general", broker.generalLogGroup());
        verify(logStreamer).attachPolledForAccount(eq("000000000000"), eq("container-id"),
                eq(broker.generalLogGroup()), any(), any(), eq("amazonmq:b-1"));
    }

    /**
     * The reservation must die with the container: without the release, repeated
     * create/delete cycles exhaust the configured ranges and later brokers can
     * never start.
     */
    @Test
    void stopContainerReleasesReservedHostPorts() {
        EmulatorConfig config = configWithDefaultPortRanges();

        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of(
                        5672, new ContainerLifecycleManager.EndpointInfo("localhost", 5674),
                        15672, new ContainerLifecycleManager.EndpointInfo("localhost", 15674))));

        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        selfReturningBuilder(containerBuilder);

        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocate(5672, 5699)).thenReturn(5674);
        when(portAllocator.allocate(15672, 15699)).thenReturn(15674);

        RabbitMqManager manager = new RabbitMqManager(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerLogStreamer.class), Mockito.mock(ContainerDetector.class),
                portAllocator, config, regionResolver());

        Broker broker = broker("b-1");
        manager.startContainer(broker);
        verify(portAllocator, never()).release(Mockito.anyInt());

        manager.stopContainer(broker);

        verify(portAllocator).release(5674);
        verify(portAllocator).release(15674);
    }

    @Test
    void startContainerReleasesReservedHostPortsWhenContainerFailsToStart() {
        EmulatorConfig config = configWithDefaultPortRanges();

        ContainerLifecycleManager lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        when(lifecycleManager.createAndStart(any())).thenThrow(new RuntimeException("docker down"));

        ContainerBuilder containerBuilder = Mockito.mock(ContainerBuilder.class);
        selfReturningBuilder(containerBuilder);

        PortAllocator portAllocator = Mockito.mock(PortAllocator.class);
        when(portAllocator.allocate(5672, 5699)).thenReturn(5672);
        when(portAllocator.allocate(15672, 15699)).thenReturn(15672);

        RabbitMqManager manager = new RabbitMqManager(containerBuilder, lifecycleManager,
                Mockito.mock(ContainerLogStreamer.class), Mockito.mock(ContainerDetector.class),
                portAllocator, config, regionResolver());

        when(lifecycleManager.ownContainerId(eq("floci-aws-amazonmq-b-1"), any()))
                .thenReturn(Optional.of("partial-id"));

        assertThrows(RuntimeException.class, () -> manager.startContainer(broker("b-1")));

        // The stale-container sweep before create also clears the pre-migration name so a survivor cannot keep the
        // broker's ports. The rollback then removes what the failed start itself left.
        for (String name : List.of("floci-aws-amazonmq-b-1", "floci-amazonmq-b-1")) {
            verify(lifecycleManager).removeIfFlociCreatedExistsStrict(eq(name), eq(true), any());
        }
        verify(lifecycleManager).removeIfExists("partial-id");
        verify(portAllocator).release(5672);
        verify(portAllocator).release(15672);
    }

    @Test
    void stopContainerUsesContainerIdWhenPresent() {
        Broker broker = broker("b-1");
        broker.setContainerId("container-abc");
        when(lifecycleManager.ownContainerId(eq("container-abc"), any())).thenReturn(Optional.of("container-abc"));

        manager.stopContainer(broker);

        verify(lifecycleManager).ownContainerId(eq("container-abc"), any());
        verify(lifecycleManager).stopAndRemove(Mockito.eq("container-abc"), Mockito.any());
        verifyNoMoreInteractions(lifecycleManager);
    }

    // Catches: a delete that fails, or removes a container whose owner is not known, while Docker does not answer.
    @Test
    void aStopLeavesTheContainerWhileDockerDoesNotSayWhoseItIs() {
        Broker broker = broker("b-1");
        broker.setContainerId("container-abc");
        when(lifecycleManager.ownContainerId(eq("container-abc"), any()))
                .thenThrow(new IllegalStateException("Failed to inspect stale container container-abc"));

        manager.stopContainer(broker);

        verify(lifecycleManager).ownContainerId(eq("container-abc"), any());
        verifyNoMoreInteractions(lifecycleManager);
    }

    @Test
    void stopContainerFallsBackToDeterministicNameWhenIdMissing() {
        // With no container recorded, teardown must still remove one this Floci made under the deterministic name.
        Broker broker = broker("b-2");
        when(lifecycleManager.ownContainerId(eq("floci-aws-amazonmq-b-2"), any())).thenReturn(Optional.of("left-id"));
        when(lifecycleManager.ownContainerId(eq("floci-amazonmq-b-2"), any())).thenReturn(Optional.of("legacy-id"));

        manager.stopContainer(broker);

        verify(lifecycleManager, Mockito.times(2)).ownContainerId(anyString(), any());
        verify(lifecycleManager).removeIfExists("left-id");
        verify(lifecycleManager).removeIfExists("legacy-id");
        verifyNoMoreInteractions(lifecycleManager);
    }
}
