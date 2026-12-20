package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.model.EcsCluster;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Two CreateCluster calls for one name make one cluster: the check that the name is free and the store of the new
 * cluster are one step, so the call that loses returns the cluster the other stored and stores nothing.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsClusterCreateRaceTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private AccountAwareStorageBackend<EcsCluster> clusters;
    private EcsService service;

    @BeforeEach
    void setUp() {
        clusters = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().mock()).thenReturn(false);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        service = new EcsService(new RegionResolver(REGION, ACCOUNT), mock(EcsContainerManager.class), config,
                mock(EcsLoadBalancerRegistrar.class),
                new InMemoryStorageFactory(ACCOUNT).withStore("ecs-clusters.json", clusters), null);
        service.initializeStorage();
    }

    @Test
    void twoRacingCreatesOfOneNameProduceOneCluster() throws Exception {
        CountDownLatch firstIsStoring = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger stores = new AtomicInteger();
        // The first store of the cluster stays in the store until the second call has reached it too.
        doAnswer(invocation -> {
            if (stores.getAndIncrement() == 0) {
                firstIsStoring.countDown();
                releaseFirst.await(30, TimeUnit.SECONDS);
            }
            return invocation.callRealMethod();
        }).when(clusters).put(any(), any());

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<EcsCluster> first = CompletableFuture.supplyAsync(
                    () -> service.createCluster("raced", REGION), executor);
            firstIsStoring.await(30, TimeUnit.SECONDS);
            AtomicReference<Thread> secondThread = new AtomicReference<>();
            CompletableFuture<EcsCluster> second = CompletableFuture.supplyAsync(() -> {
                secondThread.set(Thread.currentThread());
                return service.createCluster("raced", REGION);
            }, executor);
            // Past the check that the name is free, and waiting for the write the first call holds.
            await().atMost(30, TimeUnit.SECONDS).until(
                    () -> secondThread.get() != null && secondThread.get().getState() == Thread.State.BLOCKED);
            releaseFirst.countDown();

            assertSame(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
            verify(clusters, times(1)).put(any(), any());
        } finally {
            releaseFirst.countDown();
            executor.shutdownNow();
        }
    }
}
