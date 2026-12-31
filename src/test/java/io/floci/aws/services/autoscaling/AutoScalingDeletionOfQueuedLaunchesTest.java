package io.floci.aws.services.autoscaling;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.ec2.AmiImageResolver;
import io.floci.aws.services.ec2.ContainerNetworkReachability;
import io.floci.aws.services.ec2.Ec2ContainerManager;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.ResolvedAmiImage;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A group deleted while most of its launches still wait for their turn: Auto Scaling and EC2 are real, Docker isn't. */
@Timeout(120)
class AutoScalingDeletionOfQueuedLaunchesTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String GROUP = "queued";
    private static final String TEMPLATE = "queued-config";
    /** More than run at once, and than a queue of 64 takes besides. */
    private static final int INSTANCES = 120;
    /** Below the 50 or 60 seconds after which AWS's SDKs give a request up. */
    private static final Duration CLIENT_LIMIT = Duration.ofSeconds(30);

    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger begun = new AtomicInteger();
    /** How long EC2 takes to accept one launch, while the scale-out holds its group's lock. */
    private volatile Duration acceptance = Duration.ZERO;

    @AfterEach
    void letTheLaunchesEnd() {
        release.countDown();
    }

    // Catches: a deletion that waits behind the group's own launches, a launch that begins for an instance already
    // terminated, and a deletion that takes the group made next under the name with it.
    @Test
    void theDeletionAnswersNoQueuedLaunchBeginsAndTheNextGroupOfTheNameStays() {
        EmulatorConfig config = config();
        Ec2Service ec2 = ec2(config);
        AutoScalingService service = new AutoScalingService(null, mock(ElbV2Service.class), config, null);
        service.regionResolver = new RegionResolver(REGION, ACCOUNT);
        service.ec2Service = ec2;
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(service, ec2, mock(ElbV2Service.class));
        service.createLaunchConfiguration(REGION, TEMPLATE, null, "ami-test", "t3.micro", null, List.of(), null, null,
                null);
        AutoScalingGroup first = createGroup(service, INSTANCES);

        assertTimeoutPreemptively(CLIENT_LIMIT, () -> reconciler.reconcile(first));
        List<String> launched = members(first);
        assertEquals(INSTANCES, launched.size());
        int atOnce = Math.clamp(Runtime.getRuntime().availableProcessors(), 8, 16);
        await().atMost(Duration.ofSeconds(20)).until(() -> begun.get() == atOnce);

        assertTimeoutPreemptively(CLIENT_LIMIT, () -> service.deleteAutoScalingGroup(REGION, GROUP, true));

        assertThrows(AwsException.class, () -> createGroup(service, 2), "the name is taken until every instance ended");
        await().atMost(Duration.ofSeconds(20))
                .until(() -> inState(ec2, launched, "shutting-down", "terminated") == INSTANCES);

        release.countDown();
        await().atMost(Duration.ofSeconds(20))
                .until(() -> service.describeAutoScalingGroups(REGION, List.of(GROUP)).isEmpty());
        assertEquals(INSTANCES, inState(ec2, launched, "terminated"));
        assertEquals(atOnce, begun.get(), "no launch begins for an instance terminated before its turn");
        AutoScalingGroup second = createGroup(service, 2);
        assertNotSame(first, second);
        reconciler.reconcile(second);
        await().atMost(Duration.ofSeconds(20)).until(() -> begun.get() == atOnce + 2);
        assertSame(second, service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst());
        assertTrue(members(second).stream().noneMatch(launched::contains));
    }

    // Catches: an answer that takes as long as the scale-outs under way, which a client gives up and asks for again.
    @Test
    void theAnswerDoesNotWaitForLaunchesUnderWay() throws Exception {
        EmulatorConfig config = config();
        Ec2Service ec2 = ec2(config);
        AutoScalingService service = new AutoScalingService(null, mock(ElbV2Service.class), config, null);
        service.regionResolver = new RegionResolver(REGION, ACCOUNT);
        service.ec2Service = ec2;
        AutoScalingReconciler reconciler = AutoScalingReconcilers.create(service, ec2, mock(ElbV2Service.class));
        service.createLaunchConfiguration(REGION, TEMPLATE, null, "ami-test", "t3.micro", null, List.of(), null, null,
                null);
        acceptance = Duration.ofMillis(200);
        List<AutoScalingGroup> groups = IntStream.range(0, 4)
                .mapToObj(index -> createGroup(service, GROUP + index, INSTANCES / 4)).toList();
        List<Thread> scaleOuts = groups.stream()
                .map(group -> Thread.ofPlatform().daemon().start(() -> reconciler.reconcile(group))).toList();
        await().atMost(Duration.ofSeconds(20))
                .until(() -> groups.stream().noneMatch(group -> launches(ec2, group) == 0));

        Duration slowest = Duration.ZERO;
        for (AutoScalingGroup group : groups) {
            Instant asked = Instant.now();
            service.deleteAutoScalingGroup(REGION, group.getAutoScalingGroupName(), true);
            Duration took = Duration.between(asked, Instant.now());
            slowest = took.compareTo(slowest) > 0 ? took : slowest;
        }

        assertTrue(scaleOuts.stream().anyMatch(Thread::isAlive), "the deletions came while the groups scaled out");
        assertTrue(slowest.compareTo(Duration.ofSeconds(1)) < 0, "the slowest answer took " + slowest);
        for (Thread scaleOut : scaleOuts) {
            scaleOut.join();
        }
        assertTrue(groups.stream().allMatch(group -> launches(ec2, group) < INSTANCES / 4),
                "a scale-out ends once its group is being deleted");
        release.countDown();
        await().atMost(Duration.ofSeconds(20))
                .until(() -> service.describeAutoScalingGroups(REGION, List.of()).isEmpty());
        assertTrue(ec2.describeInstances(REGION, List.of(), Map.of()).stream()
                .flatMap(reservation -> reservation.getInstances().stream())
                .allMatch(instance -> "terminated".equals(instance.getState().getName())));
    }

    private static long launches(Ec2Service ec2, AutoScalingGroup group) {
        return ec2.describeInstances(REGION, List.of(), Map.of()).stream()
                .flatMap(reservation -> reservation.getInstances().stream())
                .filter(instance -> instance.getTags().stream()
                        .anyMatch(tag -> group.getAutoScalingGroupName().equals(tag.getValue()))).count();
    }

    private static long inState(Ec2Service ec2, List<String> ids, String... states) {
        return ec2.describeInstances(REGION, ids, Map.of()).stream()
                .flatMap(reservation -> reservation.getInstances().stream())
                .filter(instance -> List.of(states).contains(instance.getState().getName())).count();
    }

    private static List<String> members(AutoScalingGroup group) {
        return group.getInstances().stream().map(AsgInstance::getInstanceId).toList();
    }

    private static AutoScalingGroup createGroup(AutoScalingService service, int size) {
        return createGroup(service, GROUP, size);
    }

    private static AutoScalingGroup createGroup(AutoScalingService service, String name, int size) {
        service.createAutoScalingGroup(REGION, name, TEMPLATE, null, null, null, null, 0, INSTANCES, size, 300,
                List.of(REGION + "a"), List.of(), List.of(), List.of(), "EC2", 0, List.of("Default"), Map.of(), Map.of(),
                AsgOptionalFields.none());
        return service.describeAutoScalingGroups(REGION, List.of(name)).getFirst();
    }

    private static EmulatorConfig config() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().ec2().mockPublicAddresses())
                .thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        when(config.services().ec2().mockPublicAddress()).thenReturn(Optional.empty());
        when(config.services().ec2().imdsPort()).thenReturn(9169);
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        when(config.services().autoscaling().maxCapacityReservationIds()).thenReturn(1);
        when(config.services().autoscaling().multipleCapacityReservationScopes()).thenReturn(Optional.empty());
        when(config.services().autoscaling().additionalScalingProcesses()).thenReturn(Optional.empty());
        return SharedStubs.among(EmulatorConfig.class, config);
    }

    /** Its launches count in {@link #begun} as they begin, wait for {@link #release} and then fail. */
    private Ec2Service ec2(EmulatorConfig config) {
        DockerHostResolver firstStep = mock(DockerHostResolver.class);
        when(firstStep.resolve()).thenAnswer(call -> {
            begun.incrementAndGet();
            assertTrue(release.await(100, TimeUnit.SECONDS));
            throw new IllegalStateException("no Docker in this test");
        });
        Ec2PortForwardManager portForwards = mock(Ec2PortForwardManager.class);
        Ec2ContainerManager containers = new Ec2ContainerManager(mock(ContainerBuilder.class),
                mock(ContainerLifecycleManager.class), mock(ContainerLogStreamer.class), mock(ContainerDetector.class),
                firstStep, mock(DockerClient.class, RETURNS_DEEP_STUBS), mock(PortAllocator.class), config,
                mock(Ec2MetadataServer.class), portForwards, new RegionResolver(REGION, ACCOUNT),
                mock(ContainerNetworkReachability.class), mock(VpcNetworkManager.class),
                mock(ContainerReachableEndpoint.class));
        AmiImageResolver images = mock(AmiImageResolver.class);
        when(images.resolveImage(anyString())).thenAnswer(call -> {
            Thread.sleep(acceptance);
            return ResolvedAmiImage.minimal("floci/base:latest");
        });
        return new Ec2Service(config, containers, portForwards, images, mock(Ec2ImageCatalog.class),
                new Ec2InstanceTypeCatalog(), new InMemoryStorageFactory(ACCOUNT));
    }
}
