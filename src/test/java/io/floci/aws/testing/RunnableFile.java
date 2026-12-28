package io.floci.aws.testing;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/** Writes a program that a test runs right after. */
public final class RunnableFile {

    private RunnableFile() {
    }

    /**
     * Writes {@code content} to {@code file} and makes it executable. A process of its own writes it, not this JVM: a
     * process that another thread starts meanwhile takes over the files open here until it runs its own program, and
     * Linux refuses to run a file that is still open for writing ("Text file busy").
     */
    public static Path write(Path file, String content) throws IOException {
        // One that can't open the file still reads its input, so the reason comes back instead of a broken pipe.
        Process writer = new ProcessBuilder("/bin/sh", "-c",
                "cat > \"$1\" && chmod 755 \"$1\" || { cat > /dev/null; exit 1; }", "sh", file.toString())
                .redirectErrorStream(true).start();
        try {
            try (OutputStream text = writer.getOutputStream()) {
                text.write(content.getBytes(StandardCharsets.UTF_8));
            }
            String error = new String(writer.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (writer.waitFor() != 0) {
                throw new IOException("Could not write " + file + ": " + error.strip());
            }
            return file;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while writing " + file);
        } finally {
            writer.destroyForcibly();
        }
    }
}
