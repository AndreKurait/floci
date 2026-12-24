package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Mount;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.DockerExitEvents;
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.lambda.LambdaLayerService;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.runtime.RuntimeApiServerFactory;
import io.floci.core.docker.DockerHostResolver;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Answers;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The container that code is copied into a volume through, against a stand-in for the Docker engine. */
class ContainerLauncherCopyHelperTest {

    @TempDir
    Path tempDir;

    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final DockerClient docker = mock(DockerClient.class);
    private final AtomicInteger ids = new AtomicInteger();
    private final Map<String, ContainerSpec> created = new ConcurrentHashMap<>();
    private final Set<String> started = new ConcurrentSkipListSet<>();
    private final Set<String> removed = new ConcurrentSkipListSet<>();
    /** The files in each volume. */
    private final Map<String, Set<String>> volumes = new ConcurrentHashMap<>();
    private final AtomicInteger uploads = new AtomicInteger();

    /** Whether the engine puts an upload for a container that never started into that container's volumes. */
    private volatile boolean uploadsReachVolumes = true;
    /** What the engine answers an upload for a container that never started with, if it refuses it. */
    private volatile RuntimeException refusal;
    private volatile Runnable duringUpload = () -> { };

    private ContainerLauncher launcher;

    @BeforeEach
    void engine() {
        when(lifecycle.getDockerClient()).thenReturn(docker);
        when(lifecycle.create(any())).thenAnswer(call -> {
            ContainerSpec spec = call.getArgument(0);
            String id = (spec.name().contains("codevolcheck-") ? "check-" : "helper-") + ids.incrementAndGet();
            created.put(id, spec);
            return id;
        });
        when(lifecycle.startCreated(anyString(), any())).thenAnswer(call -> {
            started.add(call.getArgument(0));
            return null;
        });
        doAnswer(call -> removed.add(call.getArgument(0))).when(lifecycle).removeIfExistsStrict(anyString(), anyBoolean());
        doAnswer(call -> removed.add(call.getArgument(0))).when(lifecycle).stopAndRemove(anyString(), any(), anyInt());
        when(docker.copyArchiveToContainerCmd(anyString())).thenAnswer(call -> upload(call.getArgument(0)));
        when(docker.copyArchiveFromContainerCmd(anyString(), anyString())).thenAnswer(call -> {
            CopyArchiveFromContainerCmd command = mock(CopyArchiveFromContainerCmd.class);
            String file = call.<String>getArgument(1).substring("/var/task/".length());
            Set<String> files = volumes.getOrDefault(mount(call.getArgument(0)).getSource(), Set.of());
            when(command.exec()).thenAnswer(ignored -> {
                if (!files.contains(file)) {
                    throw new NotFoundException("no such file");
                }
                return new ByteArrayInputStream(RetryingTarCopier.singleFileTar(file, new byte[]{1}, 0644));
            });
            return command;
        });
        launcher = launcher(4);
    }

    @AfterEach
    void stop() {
        launcher.shutdown();
    }

    @Test
    void aCopyStartsNoContainerAndDoesNotWaitForTheRemovalOfItsOwn() throws Exception {
        CountDownLatch removalMayEnd = new CountDownLatch(1);
        doAnswer(call -> {
            if (call.<String>getArgument(0).startsWith("helper-")) {
                assertTrue(removalMayEnd.await(30, TimeUnit.SECONDS));
            }
            return removed.add(call.getArgument(0));
        }).when(lifecycle).removeIfExistsStrict(anyString(), anyBoolean());

        populate("orders", "vol-1");

        assertEquals(Set.of("index.js"), volumes.get("vol-1"));
        assertEquals(Set.of(), started);
        assertEquals(Set.of("check-2"), removed);
        removalMayEnd.countDown();
        verify(lifecycle, timeout(30_000)).removeIfExistsStrict("helper-1", true);
        ContainerSpec helper = created.get("helper-1");
        assertEquals("none", helper.networkMode());
        assertFalse(Boolean.TRUE.equals(mount("helper-1").getReadOnly()));
        assertTrue(mount("check-2").getReadOnly());
    }

    @Test
    void onlyTheFirstCopyOfARunIsChecked() throws Exception {
        for (int i = 1; i <= 4; i++) {
            populate("fn-" + i, "vol-" + i);
        }

        assertEquals(1, created.keySet().stream().filter(id -> id.startsWith("check-")).count());
        assertEquals(5, created.size(), "one container for each copy, and the check");
        assertEquals(4, uploads.get());
        assertEquals(Set.of(), started);
    }

    @Test
    void anEngineThatKeepsTheUploadInTheContainerGetsAStartedOneFromThenOn() throws Exception {
        uploadsReachVolumes = false;

        populate("first", "vol-1");
        populate("second", "vol-2");

        assertEquals(Set.of("index.js"), volumes.get("vol-1"));
        assertEquals(Set.of("index.js"), volumes.get("vol-2"));
        assertEquals(Set.of("helper-1", "helper-3"), started);
        assertEquals(Set.of("helper-1", "check-2", "helper-3"), removed, "a started one is gone when the copy ends");
        assertEquals(3, uploads.get(), "the second copy is made once");
    }

    @Test
    void anEngineThatRefusesTheUploadGetsAStartedContainer() throws Exception {
        refusal = new InternalServerErrorException("container is not running");

        populate("first", "vol-1");
        populate("second", "vol-2");

        assertEquals(Set.of("index.js"), volumes.get("vol-1"));
        assertEquals(Set.of("helper-1", "helper-2"), started);
        assertEquals(Set.of("helper-1", "helper-2"), removed);
    }

    @Test
    void onceAnUploadHasWorkedARefusalFailsItsOwnCopyOnly() throws Exception {
        populate("first", "vol-1");
        refusal = new InternalServerErrorException("no space left on device");

        RuntimeException failure = assertThrows(RuntimeException.class, () -> populate("second", "vol-2"));

        assertTrue(failure.getMessage().contains("no space left on device"), failure.toString());
        assertTrue(removed.contains("helper-3"), "the failed copy's container no longer holds the volume");
        refusal = null;
        populate("third", "vol-3");
        assertEquals(Set.of(), started);
    }

    @Test
    void aFailureThatIsNotDockersIsNotTakenForARefusal() throws Exception {
        LambdaFunction fn = function("orders");

        assertThrows(IllegalStateException.class, () -> launcher.populateCodeVolume("vol-1", fn, "img", "other-tree"));

        assertEquals(Set.of(), started);
        assertEquals(Set.of("helper-1"), removed);
    }

    @Test
    void copiesOfDifferentCodeRunSideBySideUpToTheBound() throws Exception {
        populate("warm-up", "vol-0");
        AtomicInteger running = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        CyclicBarrier four = new CyclicBarrier(4);
        duringUpload = () -> {
            most.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                four.await(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException("four copies never ran at once", e);
            } finally {
                running.decrementAndGet();
            }
        };
        List<Future<?>> copies = new ArrayList<>();
        try (ExecutorService starts = Executors.newFixedThreadPool(8)) {
            for (int i = 1; i <= 8; i++) {
                String name = "fn-" + i;
                copies.add(starts.submit(() -> {
                    populate(name, "vol-" + name);
                    return null;
                }));
            }
            for (Future<?> copy : copies) {
                copy.get();
            }
        }

        assertEquals(4, most.get());
        assertEquals(9, volumes.size());
    }

    private void populate(String name, String volume) throws IOException {
        LambdaFunction fn = function(name);
        launcher.populateCodeVolume(volume, fn, "img", CodeTree.digest(Path.of(fn.getCodeLocalPath())));
    }

    private LambdaFunction function(String name) throws IOException {
        Path code = Files.createDirectories(tempDir.resolve(name));
        Files.writeString(code.resolve("index.js"), "code of " + name);
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName(name);
        fn.setCodeLocalPath(code.toString());
        return fn;
    }

    private Mount mount(String id) {
        return created.get(id).mounts().stream().filter(mount -> "/var/task".equals(mount.getTarget()))
                .findFirst().orElseThrow();
    }

    private CopyArchiveToContainerCmd upload(String id) {
        CopyArchiveToContainerCmd command = mock(CopyArchiveToContainerCmd.class, Answers.RETURNS_SELF);
        InputStream[] tar = {null};
        when(command.withTarInputStream(any())).thenAnswer(call -> {
            tar[0] = call.getArgument(0);
            return command;
        });
        when(command.exec()).thenAnswer(call -> {
            uploads.incrementAndGet();
            Map<String, Long> files = new TreeMap<>();
            try (TarArchiveInputStream entries = new TarArchiveInputStream(tar[0])) {
                TarArchiveEntry entry;
                while ((entry = entries.getNextEntry()) != null) {
                    files.put(entry.getName(), entry.getSize());
                }
                tar[0].transferTo(OutputStream.nullOutputStream());
            }
            duringUpload.run();
            boolean running = started.contains(id);
            if (!running && refusal != null) {
                throw refusal;
            }
            if (running || uploadsReachVolumes) {
                volumes.computeIfAbsent(mount(id).getSource(), name -> new ConcurrentSkipListSet<>())
                        .addAll(files.keySet());
            }
            return null;
        });
        return command;
    }

    private ContainerLauncher launcher(int copiesAtOnce) {
        EmulatorConfig config = StateDirectories.config();
        when(config.services().lambda().codeVolumePopulateConcurrency()).thenReturn(Optional.of(copiesAtOnce));
        when(config.services().lambda().containerNamePrefix()).thenReturn(Optional.empty());
        when(config.services().lambda().dockerFlags()).thenReturn(Optional.empty());
        when(config.services().lambda().honourArchitectures()).thenReturn(false);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        return new ContainerLauncher(new ContainerBuilder(config, null, null), lifecycle, null, null,
                mock(ContainerLogStreamer.class), mock(ImageResolver.class), mock(RuntimeApiServerFactory.class),
                mock(DockerHostResolver.class), config, new RegionResolver("us-east-1", "000000000000"),
                mock(EcrRegistryManager.class), mock(LambdaLayerService.class), mock(LaunchedContainerAwsEnv.class),
                mock(LambdaExecutionRoleCredentials.class), null, null, mock(DockerExitEvents.class));
    }
}
