package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.DockerExitEvents;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Directory copies retry with a fresh tar stream when the transport cannot replay its body. */
class ContainerLauncherCopyRetryTest {

    private static final int MAX_ATTEMPTS = 3;

    private static RuntimeException brokenPipe() {
        return new RuntimeException(new IOException("Broken pipe"));
    }

    private ContainerLauncher launcher() {
        // The constructor sizes its code-volume populate semaphore off the config, so a bare null
        // no longer builds; the copy paths under test read nothing else from it.
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().lambda().codeVolumePopulateConcurrency()).thenReturn(Optional.empty());
        return new ContainerLauncher(null, null, null, null, null, null, null, null, config, null, null, null, null,
                null, null, null, mock(DockerExitEvents.class));
    }

    @Test
    void copyDirToContainerRetriesTransientBrokenPipe(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("index.js"), "exports.handler = () => {};");
        DockerClient docker = mock(DockerClient.class);
        CopyArchiveToContainerCmd cmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        AtomicInteger calls = new AtomicInteger();
        when(cmd.exec()).thenAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                throw brokenPipe();
            }
            return null;
        });
        when(docker.copyArchiveToContainerCmd(any())).thenReturn(cmd);

        launcher().copyDirToContainer(docker, "container-1", dir, "/var/task", "fn",
                MAX_ATTEMPTS, 0L);

        assertEquals(2, calls.get(),
                "each attempt rebuilds the pipe and streamer thread, so the dir copy may retry");
    }

    @Test
    void aLayerIsSentAgainWhenItsConnectionDropsWhileItIsRead(@TempDir Path dir) {
        byte[] content = new byte[1024 * 1024];
        CountDownLatch dropped = new CountDownLatch(1);
        AtomicReference<Thread> writer = new AtomicReference<>();
        List<Integer> sent = new ArrayList<>();
        DockerClient docker = mock(DockerClient.class);
        CopyArchiveToContainerCmd cmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        InputStream[] tar = {null};
        when(cmd.withTarInputStream(any())).thenAnswer(invocation -> {
            tar[0] = invocation.getArgument(0);
            return cmd;
        });
        when(cmd.exec()).thenAnswer(invocation -> {
            if (dropped.getCount() == 0) {
                sent.add(tar[0].readAllBytes().length);
                return null;
            }
            tar[0].readNBytes(8192);
            tar[0].close();
            dropped.countDown();
            writer.get().join();
            throw brokenPipe();
        });
        when(docker.copyArchiveToContainerCmd(any())).thenReturn(cmd);

        ContainerLauncher.copyDirToContainer(docker, "container-1", dir, "/opt", "fn", (sourceDir, out) -> {
            writer.set(Thread.currentThread());
            try (OutputStream layer = out) {
                layer.write(content, 0, 500_000);
                try {
                    dropped.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                for (int at = 500_000; at < content.length; at += 4096) {
                    layer.write(content, at, Math.min(4096, content.length - at));
                }
            }
        }, false, MAX_ATTEMPTS, 0L);

        assertEquals(List.of(content.length), sent, "a layer cut short must not pass for a copied one");
    }

    @Test
    void aLayerThatCannotBeReadToItsEndFailsItsCopy(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("lib.js"), "module.exports = {};");
        DockerClient docker = mock(DockerClient.class);
        CopyArchiveToContainerCmd cmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        InputStream[] tar = {null};
        when(cmd.withTarInputStream(any())).thenAnswer(invocation -> {
            tar[0] = invocation.getArgument(0);
            return cmd;
        });
        when(cmd.exec()).thenAnswer(invocation -> {
            tar[0].readAllBytes();
            return null;
        });
        when(docker.copyArchiveToContainerCmd(any())).thenReturn(cmd);

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> ContainerLauncher.copyLayerToContainer(docker, "container-1", dir, "fn", (sourceDir, out) -> {
                    out.write(new byte[]{1, 2, 3});
                    throw new IOException("layer file cut short");
                }));

        assertTrue(failure.getMessage().contains("Failed to copy directory"), failure.getMessage());
        assertTrue(failure.getCause().getMessage().contains("Failed to stream tar"), failure.toString());
    }

    @Test
    void aCopyThatReadsAPartOfItsFilesFailsUnlessItIsTolerated(@TempDir Path dir) throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        CopyArchiveToContainerCmd copyCommand = mock(CopyArchiveToContainerCmd.class);
        InputStream[] capturedInput = {null};
        when(dockerClient.copyArchiveToContainerCmd("container-123")).thenReturn(copyCommand);
        when(copyCommand.withRemotePath("/var/task")).thenReturn(copyCommand);
        when(copyCommand.withTarInputStream(any()))
                .thenAnswer(invocation -> {
                    capturedInput[0] = invocation.getArgument(0);
                    return copyCommand;
                });
        doAnswer(invocation -> {
            capturedInput[0].transferTo(OutputStream.nullOutputStream());
            return null;
        }).when(copyCommand).exec();

        assertDoesNotThrow(() -> ContainerLauncher.copyDirToContainer(
                dockerClient, "container-123", dir, "/var/task", "orders",
                (sourceDir, out) -> {
                    out.write(new byte[]{1, 2, 3});
                    throw new IOException("ordinary copy producer closed");
                }));

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> ContainerLauncher.copyDirToContainerStrict(
                        dockerClient, "container-123", dir, "/var/task", "orders",
                        (sourceDir, out) -> {
                            out.write(new byte[]{1, 2, 3});
                            throw new IOException("producer failed after partial archive");
                        }));

        assertTrue(failure.getMessage().contains("Failed to copy directory"), failure.getMessage());
        assertTrue(failure.getCause().getMessage().contains("Failed to stream tar"), failure.toString());
    }
}
