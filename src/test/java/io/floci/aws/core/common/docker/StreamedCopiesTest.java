package io.floci.aws.core.common.docker;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.core.MediaType;
import com.github.dockerjava.transport.DockerHttpClient;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.DockerRetry;
import io.floci.core.docker.RetryingTarCopier;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.DOCKER_ACTIVE_STREAMS, mode = ResourceAccessMode.READ)
class StreamedCopiesTest {

    @Test
    void aStreamedTarIsSentWhileItIsStillWritten() {
        int rounds = 40;
        Semaphore sent = new Semaphore(0);
        DockerClient docker = mock(DockerClient.class);
        CopyArchiveToContainerCmd cmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        InputStream[] tar = {null};
        when(cmd.withTarInputStream(any())).thenAnswer(inv -> {
            tar[0] = inv.getArgument(0);
            return cmd;
        });
        AtomicInteger received = new AtomicInteger();
        when(cmd.exec()).thenAnswer(inv -> {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = tar[0].read(buffer)) >= 0) {
                if (received.addAndGet(read) % (64 * 1024) == 0) {
                    sent.release();
                }
            }
            return null;
        });
        when(docker.copyArchiveToContainerCmd(any())).thenReturn(cmd);

        // Each round is written only once the one before was read. A reader that is not woken looks again after a
        // second, so forty rounds would take far longer than this.
        assertTimeoutPreemptively(Duration.ofSeconds(15), () ->
                StreamedCopies.copyStreamed(docker, "c-1", "/var/task", "code", out -> {
                    for (int round = 0; round < rounds; round++) {
                        out.write(new byte[64 * 1024]);
                        sent.acquireUninterruptibly();
                    }
                }));

        assertEquals(rounds * 64 * 1024, received.get());
    }

    @Test
    void aWriterWaitingForRoomIsWokenWhileItsTarIsSent() throws Exception {
        PipedOutputStream writer = new PipedOutputStream();
        PipedInputStream pipe = new PipedInputStream(writer, 256 * 1024);
        writer.write(new byte[128 * 1024]);
        CountDownLatch waiting = new CountDownLatch(1);
        Thread blocked = Thread.ofPlatform().daemon().start(() -> {
            synchronized (pipe) {
                waiting.countDown();
                try {
                    // The pipe is read only once this has let go of its monitor.
                    pipe.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        waiting.await();
        DockerHttpClient.Response accepted = mock(DockerHttpClient.Response.class);
        when(accepted.getStatusCode()).thenReturn(200);
        DockerHttpClient transport = mock(DockerHttpClient.class);
        when(transport.execute(any())).thenAnswer(inv -> {
            // Half of what the pipe holds: the pipe itself wakes its writer only once it is empty.
            assertEquals(64 * 1024, inv.<DockerHttpClient.Request>getArgument(0).body().readNBytes(64 * 1024).length);
            return accepted;
        });

        new FlociInvocationBuilder(transport, new ObjectMapper(), "/containers/c-1/archive")
                .put(pipe, MediaType.APPLICATION_X_TAR);

        assertTrue(blocked.join(Duration.ofSeconds(10)), "the writer was not woken");
    }

    @Test
    void aBodyThatIsNoPipeIsSentAsItIs() {
        InputStream body = new ByteArrayInputStream(new byte[1]);

        assertSame(body, StreamedCopies.waking(body));
    }

    @Test
    void anInterruptedCopyIsNotTriedAgain() {
        AtomicInteger attempts = new AtomicInteger();
        DockerClient docker = mock(DockerClient.class);
        CopyArchiveToContainerCmd cmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(cmd.exec()).thenAnswer(inv -> {
            attempts.incrementAndGet();
            Thread.currentThread().interrupt();
            throw new RuntimeException(new InterruptedIOException("Interrupted on the Docker socket"));
        });
        when(docker.copyArchiveToContainerCmd(any())).thenReturn(cmd);
        try {
            assertThrows(RuntimeException.class, () -> StreamedCopies.copyStreamed(docker, "c-1", "/opt", "layer",
                    out -> out.write(1), 3, 0L));

            assertTrue(Thread.interrupted(), "the caller must learn of the interrupt");
            assertThrows(RuntimeException.class, () -> RetryingTarCopier.copyArchive(docker, "c-1", "/opt", "layer",
                    new byte[512], 3, 0L));
        } finally {
            Thread.interrupted();
        }
        assertEquals(2, attempts.get(), "one attempt for each copy");
    }

    @Test
    void aFileArrivesWholeUnderItsNameAndMode(@TempDir Path dir) throws IOException {
        byte[] content = new byte[3 * 64 * 1024 + 17];
        new Random(7).nextBytes(content);
        Path source = Files.write(dir.resolve("source.bin"), content);
        List<byte[]> sent = new ArrayList<>();

        StreamedCopies.copyFile(receiving(sent), "c-1", "/opt", "target.bin", source, 0755);

        assertEquals(1, sent.size());
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new ByteArrayInputStream(sent.getFirst()))) {
            TarArchiveEntry entry = tar.getNextEntry();
            assertEquals("target.bin", entry.getName());
            assertEquals(0755, entry.getMode() & 0777);
            assertArrayEquals(content, tar.readAllBytes());
            assertNull(tar.getNextEntry());
        }
    }

    @Test
    void aMissingFileFailsTheCopyAtOnce(@TempDir Path dir) {
        List<byte[]> sent = new ArrayList<>();
        DockerClient docker = receiving(sent);

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> StreamedCopies.copyFile(docker, "c-1", "/opt", "target.bin", dir.resolve("missing"), 0644));

        assertInstanceOf(DockerRetry.LocalFailure.class, failure.getCause());
        assertInstanceOf(NoSuchFileException.class, failure.getCause().getCause());
        assertEquals(1, sent.size(), "a copy that fails on its source is not tried again");
    }

    @Test
    void aConnectionThatDropsWhileTheTarIsWrittenIsTriedAgain() throws IOException {
        byte[] content = new byte[1024 * 1024];
        new Random(7).nextBytes(content);
        CountDownLatch dropped = new CountDownLatch(1);
        AtomicReference<Thread> writer = new AtomicReference<>();
        List<byte[]> sent = new ArrayList<>();
        DockerClient docker = mock(DockerClient.class);
        CopyArchiveToContainerCmd cmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        InputStream[] tar = {null};
        when(cmd.withTarInputStream(any())).thenAnswer(inv -> {
            tar[0] = inv.getArgument(0);
            return cmd;
        });
        when(cmd.exec()).thenAnswer(inv -> {
            if (dropped.getCount() == 0) {
                sent.add(tar[0].readAllBytes());
                return null;
            }
            tar[0].readNBytes(8192);
            tar[0].close();
            dropped.countDown();
            // The writer has met the closed pipe, and closed its tar, before the client learns of the connection.
            writer.get().join();
            throw new RuntimeException(new IOException("Broken pipe"));
        });
        when(docker.copyArchiveToContainerCmd(any())).thenReturn(cmd);

        StreamedCopies.copyStreamed(docker, "c-1", "/opt", "layer", out -> {
            writer.set(Thread.currentThread());
            try (TarArchiveOutputStream archive = RetryingTarCopier.newTarStream(out)) {
                TarArchiveEntry entry = new TarArchiveEntry("target.bin");
                entry.setSize(content.length);
                archive.putArchiveEntry(entry);
                archive.write(content, 0, content.length / 2);
                awaitUninterruptibly(dropped);
                archive.write(content, content.length / 2, content.length / 2);
                archive.closeArchiveEntry();
            }
        }, 2, 0L);

        assertEquals(1, sent.size());
        try (TarArchiveInputStream archive = new TarArchiveInputStream(new ByteArrayInputStream(sent.getFirst()))) {
            assertEquals("target.bin", archive.getNextEntry().getName());
            assertArrayEquals(content, archive.readAllBytes());
        }
    }

    @Test
    void aWriterThatIgnoresTheBrokenPipeCannotEndAsIfItHadWrittenEverything() {
        CountDownLatch dropped = new CountDownLatch(1);
        AtomicInteger refused = new AtomicInteger();
        DockerClient docker = mock(DockerClient.class);
        CopyArchiveToContainerCmd cmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        InputStream[] tar = {null};
        when(cmd.withTarInputStream(any())).thenAnswer(inv -> {
            tar[0] = inv.getArgument(0);
            return cmd;
        });
        when(cmd.exec()).thenAnswer(inv -> {
            tar[0].close();
            dropped.countDown();
            return null;
        });
        when(docker.copyArchiveToContainerCmd(any())).thenReturn(cmd);

        assertThrows(RuntimeException.class, () -> StreamedCopies.copyStreamed(docker, "c-1", "/opt", "layer", out -> {
            awaitUninterruptibly(dropped);
            for (int i = 0; i < 3; i++) {
                try {
                    out.write(new byte[64 * 1024]);
                } catch (IOException e) {
                    refused.incrementAndGet();
                }
            }
            out.write(1);
        }, 1, 0L));

        assertEquals(3, refused.get());
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** A client that reads each uploaded tar to its end and keeps it. */
    private static DockerClient receiving(List<byte[]> sent) {
        DockerClient docker = mock(DockerClient.class);
        CopyArchiveToContainerCmd cmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        InputStream[] tar = {null};
        when(cmd.withTarInputStream(any())).thenAnswer(inv -> {
            tar[0] = inv.getArgument(0);
            return cmd;
        });
        when(cmd.exec()).thenAnswer(inv -> {
            sent.add(tar[0].readAllBytes());
            return null;
        });
        when(docker.copyArchiveToContainerCmd(any())).thenReturn(cmd);
        return docker;
    }
}
