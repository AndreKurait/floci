package io.floci.aws.services.lambda.launcher;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CodeTreeTest {

    @TempDir
    Path tempDir;

    @Test
    void equalTreesHaveOneDigestWhereverTheyAre() throws IOException {
        Path first = tree("first", Map.of("index.js", "code", "lib/a.js", "a", "lib/b.js", "b"));
        Path second = tempDir.resolve("elsewhere/second");
        Files.createDirectories(second.resolve("lib"));
        Files.writeString(second.resolve("lib/b.js"), "b");
        Files.writeString(second.resolve("lib/a.js"), "a");
        Files.writeString(second.resolve("index.js"), "code");

        assertEquals(CodeTree.digest(first), CodeTree.digest(second));
    }

    @Test
    void theContentsCountFilesAndBytes() throws IOException {
        CodeTree.Contents contents = CodeTree.contents(tree("counted", Map.of("index.js", "code", "lib/a.js", "a")));

        assertEquals(2, contents.files());
        assertEquals(5, contents.bytes());
    }

    @Test
    void aChangedNameOrContentOrAMissingFileChangesTheDigest() throws IOException {
        String digest = CodeTree.digest(tree("base", Map.of("a", "bc", "d", "e")));

        assertNotEquals(digest, CodeTree.digest(tree("content", Map.of("a", "bx", "d", "e"))));
        assertNotEquals(digest, CodeTree.digest(tree("name", Map.of("b", "bc", "d", "e"))));
        assertNotEquals(digest, CodeTree.digest(tree("missing", Map.of("a", "bc"))));
        // The same bytes in a row, cut into files elsewhere.
        assertNotEquals(digest, CodeTree.digest(tree("shifted", Map.of("a", "b", "d", "ce"))));
    }

    @Test
    void theTarHoldsTheTreeAsExecutableRootOwnedFilesAndItsDigestIsTheTrees() throws IOException {
        String longName = "node_modules/" + "deep/".repeat(40) + "module.js";
        Path root = tree("tar", Map.of("bootstrap", "#!/bin/sh", longName, "deep"));
        ByteArrayOutputStream digested = new ByteArrayOutputStream();
        ByteArrayOutputStream plain = new ByteArrayOutputStream();

        String digest = CodeTree.writeTarDigested(root, digested);
        CodeTree.writeTar(root, plain);

        assertEquals(CodeTree.digest(root), digest);
        Map<String, String> files = new LinkedHashMap<>();
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new ByteArrayInputStream(digested.toByteArray()))) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                assertEquals(0755, entry.getMode() & 0777);
                assertEquals(0, entry.getLongUserId());
                assertEquals(0, entry.getLongGroupId());
                files.put(entry.getName(), new String(tar.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertEquals(Map.of("bootstrap", "#!/bin/sh", longName, "deep"), files);
        assertEquals(digested.size(), plain.size());
    }

    @Test
    void aLinkInTheTreeIsReadAsTheFileItNames() throws IOException {
        Path root = tree("linked", Map.of("real.js", "code"));
        Files.createSymbolicLink(root.resolve("link.js"), Path.of("real.js"));

        assertEquals(CodeTree.digest(tree("plain", Map.of("real.js", "code", "link.js", "code"))),
                CodeTree.digest(root));
    }

    @Test
    void aMissingTreeIsAnError() {
        assertThrows(NoSuchFileException.class, () -> CodeTree.digest(tempDir.resolve("gone")));
    }

    @Test
    void contentLargerThanTheReadBufferIsWhole() throws IOException {
        byte[] content = new byte[200_000];
        content[199_999] = 7;
        Path root = Files.createDirectory(tempDir.resolve("large"));
        Files.write(root.resolve("bundle.bin"), content);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        CodeTree.writeTarDigested(root, out);

        try (TarArchiveInputStream tar = new TarArchiveInputStream(new ByteArrayInputStream(out.toByteArray()))) {
            tar.getNextEntry();
            assertArrayEquals(content, tar.readAllBytes());
        }
    }

    private Path tree(String name, Map<String, String> files) throws IOException {
        Path root = tempDir.resolve(name);
        for (Map.Entry<String, String> file : files.entrySet()) {
            Path path = root.resolve(file.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path, file.getValue());
        }
        return root;
    }
}
