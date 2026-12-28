package io.floci.aws.testing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisabledOnOs(OS.WINDOWS)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RunnableFileTest {

    @TempDir
    Path folder;

    @Test
    void theFileHasTheContentAndRuns() throws Exception {
        Path file = folder.resolve("a 'quoted' $name");
        String content = "#!/bin/sh\nprintf 'é %s' \"$1\"\n";

        assertEquals(file, RunnableFile.write(file, "longer than what replaces it\n".repeat(20)));
        RunnableFile.write(file, content);

        assertEquals(content, Files.readString(file));
        Process process = new ProcessBuilder(file.toString(), "b").redirectErrorStream(true).start();
        assertEquals("é b", new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        assertEquals(0, process.waitFor());
    }

    @Test
    void aFileThatCannotBeWrittenIsAnError() {
        Path file = folder.resolve("missing/tool");

        IOException error = assertThrows(IOException.class, () -> RunnableFile.write(file, "#!/bin/sh\n"));

        assertTrue(error.getMessage().contains(file.toString()), error.getMessage());
    }
}
