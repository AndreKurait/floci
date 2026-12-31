package io.floci.aws.services.autoscaling;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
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

        AutoScalingGroup second = createGroup(service, 2);
        assertNotSame(first, second);
        reconciler.reconcile(second);
        assertEquals(2, second.getInstances().size());
        assertEquals(atOnce, begun.get(), "nothing begins while every place is taken");

        release.countDown();
        // The two of the new group are the last in the queue, so what waited before them has had its turn by then.
        await().atMost(Duration.ofSeconds(20)).until(() -> begun.get() >= atOnce + 2);
        await().atMost(Duration.ofSeconds(20)).until(() -> ec2.describeInstances(REGION, launched, Map.of()).stream()
                .flatMap(reservation -> reservation.getInstances().stream())
                .allMatch(instance -> "terminated".equals(instance.getState().getName())));
        assertEquals(atOnce + 2, begun.get(), "no launch begins for an instance terminated before its turn");
        assertSame(second, service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst());
        assertTrue(members(second).stream().noneMatch(launched::contains));
    }

    private static List<String> members(AutoScalingGroup group) {
        return group.getInstances().stream().map(AsgInstance::getInstanceId).toList();
    }

    private static AutoScalingGroup createGroup(AutoScalingService service, int size) {
        service.createAutoScalingGroup(REGION, GROUP, TEMPLATE, null, null, null, null, 0, INSTANCES, size, 300,
                List.of(REGION + "a"), List.of(), List.of(), List.of(), "EC2", 0, List.of("Default"), Map.of(), Map.of(),
                AsgOptionalFields.none());
        return service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst();
    }

    private static EmulatorConfig config() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services().ec2().mockPublicAddresses())
                .thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        when(config.services().ec2().mockPublicAddress()).thenReturn(Optional.empty());
        // Stubbed before launches run side by side: a deep stub's first call is not safe among threads.
        when(config.services().ec2().imdsPort()).thenReturn(9169);
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        when(config.services().autoscaling().maxCapacityReservationIds()).thenReturn(1);
        when(config.services().autoscaling().multipleCapacityReservationScopes()).thenReturn(Optional.empty());
        when(config.services().autoscaling().additionalScalingProcesses()).thenReturn(Optional.empty());
        return config;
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
        when(images.resolveImage(anyString())).thenReturn(ResolvedAmiImage.minimal("floci/base:latest"));
        return new Ec2Service(config, containers, portForwards, images, mock(Ec2ImageCatalog.class),
                new Ec2InstanceTypeCatalog(), new InMemoryStorageFactory(ACCOUNT));
    }
}
