package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.VolumeOptions;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.testing.ThreadStates;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Two containers that get the same new volume, which Docker fills from the image as it creates the first. */
class ContainerLifecycleManagerSharedVolumeTest {

    private static final String REFUSAL = "failed to mkdir /volumes/_data/var: file exists";

    private final Docker docker = new Docker();
    private final ExecutorService callers = Executors.newCachedThreadPool();
    private ContainerBuilder builder;
    private ContainerLifecycleManager manager;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        builder = new ContainerBuilder(config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class));
        ImageCacheService images = mock(ImageCacheService.class);
        when(images.ensureImageExists(any())).thenAnswer(call -> call.getArgument(0));
        manager = new ContainerLifecycleManager(docker.client, docker.client, images, mock(ContainerDetector.class),
                config);
    }

    @AfterEach
    void tearDown() {
        docker.release.countDown();
        callers.shutdownNow();
    }

    @Test
    void theSecondContainerIsCreatedOnceTheFirstHasFilledTheVolumesTheyShare() throws Exception {
        Future<String> first = create("first", spec -> spec.withNamedVolume("cluster-home", "/home/hadoop")
                .withNamedVolume("cluster-mnt", "/mnt"));
        docker.awaitFirst();
        AtomicReference<Thread> waiter = new AtomicReference<>();
        // In the other order, which must not let each wait for the other.
        Future<String> second = create("second", waiter, spec -> spec.withNamedVolume("cluster-mnt", "/mnt")
                .withNamedVolume("cluster-home", "/home/hadoop"));
        ThreadStates.awaitBlockedOrDone(waiter, second);
        docker.release.countDown();

        assertEquals("first", first.get(10, TimeUnit.SECONDS));
        assertEquals("second", second.get(10, TimeUnit.SECONDS));
    }

    /** As the {@code --volume} of the Docker flags an operator configures for Lambda. */
    @Test
    void aVolumeThatABindNamesIsFilledByOneContainerToo() throws Exception {
        Future<String> first = create("first", spec -> spec.withBind("shared", "/data"));
        docker.awaitFirst();
        AtomicReference<Thread> waiter = new AtomicReference<>();
        Future<String> second = create("second", waiter, spec -> spec.withReadOnlyBind("shared", "/data"));
        ThreadStates.awaitBlockedOrDone(waiter, second);
        docker.release.countDown();

        assertEquals("first", first.get(10, TimeUnit.SECONDS));
        assertEquals("second", second.get(10, TimeUnit.SECONDS));
    }

    @Test
    void aCreateThatFailsLetsTheNextOneGo() throws Exception {
        docker.refusesFirst = true;
        Future<String> first = create("first", spec -> spec.withNamedVolume("cluster-mnt", "/mnt"));
        docker.awaitFirst();
        AtomicReference<Thread> waiter = new AtomicReference<>();
        Future<String> second = create("second", waiter, spec -> spec.withNamedVolume("cluster-mnt", "/mnt"));
        ThreadStates.awaitBlockedOrDone(waiter, second);
        docker.release.countDown();

        assertThrows(ExecutionException.class, () -> first.get(10, TimeUnit.SECONDS));
        assertEquals("second", second.get(10, TimeUnit.SECONDS));
    }

    @Test
    void whoeverIsInterruptedWhileWaitingHoldsNoVolumeUp() throws Exception {
        Future<String> first = create("first", spec -> spec.withNamedVolume("b", "/mnt"));
        docker.awaitFirst();
        AtomicReference<Thread> waiter = new AtomicReference<>();
        Future<String> second = create("second", waiter, spec -> spec.withNamedVolume("a", "/home")
                .withNamedVolume("b", "/mnt"));
        ThreadStates.awaitBlockedOrDone(waiter, second);
        waiter.get().interrupt();

        ExecutionException failure = assertThrows(ExecutionException.class, () -> second.get(10, TimeUnit.SECONDS));
        assertInstanceOf(InterruptedException.class, failure.getCause().getCause());
        assertEquals("third", create("third", spec -> spec.withNamedVolume("a", "/home")).get(10, TimeUnit.SECONDS));
        docker.release.countDown();
        assertEquals("first", first.get(10, TimeUnit.SECONDS));
    }

    @Test
    void containersThatFillNoVolumeTogetherAreCreatedAtOnce() throws Exception {
        Future<String> first = create("first", spec -> spec.withNamedVolume("cluster-mnt", "/mnt")
                .withBind("/srv/data", "/data"));
        docker.awaitFirst();

        assertEquals("other", create("other", spec -> spec.withNamedVolume("other-mnt", "/mnt"))
                .get(10, TimeUnit.SECONDS));
        assertEquals("filled", create("filled", spec -> spec.withMount(new Mount().withType(MountType.VOLUME)
                .withSource("cluster-mnt").withTarget("/mnt").withVolumeOptions(new VolumeOptions().withNoCopy(true))))
                .get(10, TimeUnit.SECONDS));
        assertEquals("bound", create("bound", spec -> spec.withBind("/srv/data", "/data")).get(10, TimeUnit.SECONDS));
        assertFalse(first.isDone(), "the first create is still under way");
        docker.release.countDown();
        assertEquals("first", first.get(10, TimeUnit.SECONDS));
    }

    private Future<String> create(String name, UnaryOperator<ContainerBuilder.Builder> mounts) {
        return create(name, new AtomicReference<>(), mounts);
    }

    private Future<String> create(String name, AtomicReference<Thread> caller, UnaryOperator<ContainerBuilder.Builder> mounts) {
        ContainerSpec spec = mounts.apply(builder.newContainer("app:latest").withName(name)).build();
        return callers.submit(() -> {
            caller.set(Thread.currentThread());
            return manager.create(spec);
        });
    }

    /** Refuses a create that fills a volume which another one is filling, and holds the one named "first" back. */
    private static final class Docker {

        private final DockerClient client = mock(DockerClient.class);
        private final CountDownLatch firstArrived = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final Set<String> filling = ConcurrentHashMap.newKeySet();
        private volatile boolean refusesFirst;

        private Docker() {
            when(client.createContainerCmd("app:latest")).thenAnswer(call -> command());
        }

        private CreateContainerCmd command() {
            AtomicReference<String> name = new AtomicReference<>();
            AtomicReference<HostConfig> hostConfig = new AtomicReference<>();
            return mock(CreateContainerCmd.class, call -> {
                switch (call.getMethod().getName()) {
                    case "withName" -> name.set(call.getArgument(0));
                    case "withHostConfig" -> hostConfig.set(call.getArgument(0));
                    case "exec" -> {
                        return create(name.get(), hostConfig.get());
                    }
                    default -> {
                    }
                }
                return RETURNS_SELF.answer(call);
            });
        }

        private CreateContainerResponse create(String name, HostConfig hostConfig) throws InterruptedException {
            List<String> volumes = Stream.concat(
                    Objects.requireNonNullElse(hostConfig.getMounts(), List.<Mount>of()).stream()
                            .filter(mount -> mount.getVolumeOptions() == null).map(Mount::getSource),
                    Arrays.stream(hostConfig.getBinds()).map(Bind::getPath).filter(path -> !path.startsWith("/")))
                    .toList();
            List<String> filled = volumes.stream().filter(filling::add).toList();
            try {
                if (filled.size() < volumes.size()) {
                    throw new InternalServerErrorException(REFUSAL);
                }
                if (name.equals("first")) {
                    firstArrived.countDown();
                    assertTrue(release.await(10, TimeUnit.SECONDS), "the test lets the first create go");
                    if (refusesFirst) {
                        throw new InternalServerErrorException("no space left on device");
                    }
                }
                CreateContainerResponse response = new CreateContainerResponse();
                response.setId(name);
                return response;
            } finally {
                filled.forEach(filling::remove);
            }
        }

        private void awaitFirst() throws InterruptedException {
            assertTrue(firstArrived.await(10, TimeUnit.SECONDS), "the first create reaches Docker");
        }
    }
}
