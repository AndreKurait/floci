package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsCluster;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.RunTaskRequest;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * A tag write sets the new tags on the stored record and then stores it. While it is stored no other write may store
 * the record, and nothing may be made from its tags: when the store refuses the write, what is stored and what is
 * carried into a task is the tags the store accepted.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsTagWriterAgreementTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final Map<String, String> TAGS = Map.of("owner", "platform", "env", "prod");

    private final CountDownLatch parked = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private AccountAwareStorageBackend<EcsCluster> clusters;
    private AccountAwareStorageBackend<TaskDefinition> definitions;
    private EcsService service;

    @BeforeEach
    void setUp() {
        clusters = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        definitions = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().mock()).thenReturn(true);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        service = new EcsService(new RegionResolver(REGION, ACCOUNT), mock(EcsContainerManager.class), config,
                mock(EcsLoadBalancerRegistrar.class),
                new InMemoryStorageFactory(ACCOUNT).withStore("ecs-clusters.json", clusters)
                        .withStore("ecs-task-definitions.json", definitions), null);
        service.initializeStorage();
    }

    /** The next write to {@code store} is held until {@link #release}, then refused. */
    private <V> void parkNextWrite(AccountAwareStorageBackend<V> store) {
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(call -> {
            if (first.compareAndSet(true, false)) {
                parked.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS), "the parked write was never released");
                throw new IllegalStateException("the store refused the write");
            }
            return call.callRealMethod();
        }).when(store).put(any(), any());
    }

    @Test
    void aWriterOfAClusterWaitsForATagWriteBeingStoredAndStoresTheTagsTheStoreAccepted() throws Exception {
        String arn = service.createCluster("guarded", new LinkedHashMap<>(TAGS), REGION).getClusterArn();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            parkNextWrite(clusters);
            Future<?> tagging = pool.submit(() -> service.tagResource(arn, Map.of("env", "dev", "extra", "x")));
            assertTrue(parked.await(10, TimeUnit.SECONDS), "the tag write never reached the store");

            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<?> writer = pool.submit(() -> {
                thread.set(Thread.currentThread());
                return service.updateClusterSettings("guarded", List.of(), REGION);
            });
            awaitBlockedOrDone(thread, writer);
            assertFalse(writer.isDone(), "a write stored the cluster while its tags were still being stored");

            release.countDown();
            assertThrows(ExecutionException.class, () -> tagging.get(10, TimeUnit.SECONDS));
            writer.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertEquals(TAGS, service.listTagsForResource(arn));
        assertEquals(TAGS, clusters.scan(key -> true).getFirst().getTags());
    }

    /** "All task definition tags that were added by users", and none of those AWS gave it. */
    @Test
    void aTaskGetsTheTagsUsersGaveItsTaskDefinition() {
        service.createCluster("guarded", REGION);
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("busybox:latest");
        Map<String, String> tags = new LinkedHashMap<>(TAGS);
        tags.put("aws:cloudformation:stack-name", "stack");
        service.registerTaskDefinition("family", List.of(container), null, null, null, null, null, List.of(), tags,
                REGION);
        RunTaskRequest request = EcsService.runTaskRequest("guarded", "family", 1, LaunchType.FARGATE, null, null,
                List.of(), null);
        request.setPropagateTags(EcsService.PROPAGATE_TAGS_TASK_DEFINITION);

        assertEquals(TAGS, service.runTask(request, REGION).getFirst().getTags());
    }

    @Test
    void aTaskLaunchedDuringARefusedTagWriteOnItsTaskDefinitionCarriesTheTagsTheStoreAccepted() throws Exception {
        service.createCluster("guarded", REGION);
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("busybox:latest");
        String arn = service.registerTaskDefinition("family", List.of(container), null, null, null, null, null,
                List.of(), new LinkedHashMap<>(TAGS), REGION).getTaskDefinitionArn();
        RunTaskRequest request = EcsService.runTaskRequest("guarded", "family", 1, LaunchType.FARGATE, null, null,
                List.of(), null);
        request.setPropagateTags(EcsService.PROPAGATE_TAGS_TASK_DEFINITION);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<EcsTask> tasks;
        try {
            parkNextWrite(definitions);
            Future<?> tagging = pool.submit(() -> service.tagResource(arn, Map.of("env", "dev", "extra", "x")));
            assertTrue(parked.await(10, TimeUnit.SECONDS), "the tag write never reached the store");

            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<List<EcsTask>> launch = pool.submit(() -> {
                thread.set(Thread.currentThread());
                return service.runTask(request, REGION);
            });
            awaitBlockedOrDone(thread, launch);
            assertFalse(launch.isDone(), "a task took the task definition's tags while they were still being stored");

            release.countDown();
            assertThrows(ExecutionException.class, () -> tagging.get(10, TimeUnit.SECONDS));
            tasks = launch.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertEquals(TAGS, tasks.getFirst().getTags());
        assertEquals(TAGS, service.listTagsForResource(arn));
    }
}
