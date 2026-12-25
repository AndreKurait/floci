package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import io.floci.core.docker.RetryingTarCopier;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

import java.io.BufferedOutputStream;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * {@link RetryingTarCopier}'s streamed copies, sent to Docker while their tar is still being written. The JDK's pipe
 * between the two wakes a waiting reader only once it is full, flushed or closed, and a waiting writer only once it is
 * empty, or either after a second, so a large tar was read from disk and sent by turns. Here each end wakes the other
 * every {@value #WAKE_BYTES} bytes: the writer by a flush, the reader in {@link #waking}.
 */
public final class StreamedCopies {

    private static final int WAKE_BYTES = 64 * 1024;

    private StreamedCopies() {
    }

    /** As {@link RetryingTarCopier#copyStreamed(DockerClient, String, String, String, RetryingTarCopier.TarWriter)}. */
    public static void copyStreamed(DockerClient docker, String containerId, String remotePath, String label,
                                    RetryingTarCopier.TarWriter tarWriter) {
        copyStreamed(docker, containerId, remotePath, label, tarWriter, RetryingTarCopier.DEFAULT_MAX_ATTEMPTS,
                RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    public static void copyStreamed(DockerClient docker, String containerId, String remotePath, String label,
                                    RetryingTarCopier.TarWriter tarWriter, int maxAttempts, long backoffMillis) {
        RetryingTarCopier.copyStreamed(docker, containerId, remotePath, label, pipe -> {
            OutputStream out = new BufferedOutputStream(new FlushingOutput(pipe), WAKE_BYTES);
            tarWriter.write(out);
            out.flush();
        }, maxAttempts, backoffMillis);
    }

    /** As {@link RetryingTarCopier#copyFile(DockerClient, String, String, String, Path, int)}. */
    public static void copyFile(DockerClient docker, String containerId, String remotePath, String entryName,
                                Path sourceFile, int mode) {
        copyStreamed(docker, containerId, remotePath, sourceFile.toString(), out -> {
            try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out)) {
                TarArchiveEntry entry = new TarArchiveEntry(entryName);
                entry.setSize(Files.size(sourceFile));
                entry.setMode(mode);
                tar.putArchiveEntry(entry);
                try (InputStream file = Files.newInputStream(sourceFile)) {
                    file.transferTo(tar);
                }
                tar.closeArchiveEntry();
            }
        });
    }

    /** The body of an upload, as it is unless it is a pipe: then its writer is woken while the body is read. */
    static InputStream waking(InputStream body) {
        return body instanceof PipedInputStream ? new WakingInput(body) : body;
    }

    private static final class WakingInput extends FilterInputStream {

        private int sinceWake;

        WakingInput(InputStream pipe) {
            super(pipe);
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            int read = in.read(bytes, offset, length);
            sinceWake += Math.max(read, 0);
            if (sinceWake >= WAKE_BYTES) {
                sinceWake = 0;
                synchronized (in) {
                    in.notifyAll();
                }
            }
            return read;
        }
    }

    /**
     * Uses the pipe no more once it has failed. The buffer above writes its rest again when the tar is closed, and
     * {@link RetryingTarCopier} knows a connection that dropped, which it retries, from a source that cannot be read by
     * the pipe's last failure: a second one would make the first look like the source's. Every later write fails with
     * the first one as its cause, so that a writer cannot take a cut-off tar for a whole one.
     */
    private static final class FlushingOutput extends FilterOutputStream {

        private IOException failure;

        FlushingOutput(OutputStream pipe) {
            super(pipe);
        }

        @Override
        public void write(int value) throws IOException {
            write(new byte[] {(byte) value}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            failIfBroken();
            try {
                out.write(bytes, offset, length);
                out.flush();
            } catch (IOException e) {
                failure = e;
                throw e;
            }
        }

        @Override
        public void flush() throws IOException {
            failIfBroken();
            try {
                out.flush();
            } catch (IOException e) {
                failure = e;
                throw e;
            }
        }

        private void failIfBroken() throws IOException {
            if (failure != null) {
                throw new IOException(failure.getMessage(), failure);
            }
        }
    }
}
