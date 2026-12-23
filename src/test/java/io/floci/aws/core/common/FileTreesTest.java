package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileTreesTest {

    @Test
    void deletesADirectoryAndEverythingUnderIt(@TempDir Path dir) throws IOException {
        Path root = dir.resolve("root");
        Files.createDirectories(root.resolve("a").resolve("b"));
        Files.writeString(root.resolve("a").resolve("b").resolve("file.txt"), "x");
        Files.writeString(root.resolve("top.txt"), "y");
        Files.writeString(dir.resolve("sibling.txt"), "z");

        FileTrees.delete(root);

        assertFalse(Files.exists(root));
        assertTrue(Files.exists(dir.resolve("sibling.txt")));
    }

    @Test
    void deletesASingleFile(@TempDir Path dir) throws IOException {
        Path file = Files.writeString(dir.resolve("file.txt"), "x");

        FileTrees.delete(file);

        assertFalse(Files.exists(file));
    }

    @Test
    void aMissingPathIsNotAnError(@TempDir Path dir) {
        assertDoesNotThrow(() -> FileTrees.delete(dir.resolve("missing")));
    }

    @Test
    void aFailedCopyWritesNothingMoreOnceItHasFailed(@TempDir Path dir) throws IOException {
        Path source = Files.createDirectory(dir.resolve("source"));
        for (int number = 0; number < 40; number++) {
            Files.write(source.resolve("file-" + number), new byte[200_000]);
        }
        Files.createSymbolicLink(source.resolve("broken"), Path.of("missing"));

        for (int attempt = 0; attempt < 50; attempt++) {
            Path target = dir.resolve("target-" + attempt);
            assertThrows(IOException.class, () -> FileTrees.copy(source, target));
            FileTrees.delete(target);
            assertFalse(Files.exists(target));
        }
    }

    @Test
    void copiesATreeWhoseFilesAreItsOwn(@TempDir Path dir) throws IOException {
        Path source = dir.resolve("source");
        for (int number = 0; number < 300; number++) {
            Path file = source.resolve("d" + number % 7).resolve("e" + number % 3).resolve("f" + number);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "content " + number);
        }
        Files.createDirectories(source.resolve("empty"));
        Files.createSymbolicLink(source.resolve("link"), Path.of("d0/e0/f0"));
        Files.createSymbolicLink(source.resolve("directory-link"), Path.of("d1"));
        Path target = dir.resolve("a/b/target");

        FileTrees.copy(source, target);
        Files.writeString(source.resolve("d0/e0/f0"), "changed in place");

        for (int number = 0; number < 300; number++) {
            assertEquals("content " + number,
                    Files.readString(target.resolve("d" + number % 7).resolve("e" + number % 3).resolve("f" + number)));
        }
        assertEquals("content 0", Files.readString(target.resolve("link")));
        assertFalse(Files.isSymbolicLink(target.resolve("link")));
        for (String empty : List.of("empty", "directory-link")) {
            assertEquals(0, target.resolve(empty).toFile().list().length, empty);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"edited", "added", "removed", "replaced"})
    void aChangeOfATreeIsSeen(String change, @TempDir Path dir) throws IOException {
        Path source = dir.resolve("source");
        Path file = source.resolve("lib/file.txt");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "x");
        Files.createSymbolicLink(source.resolve("link"), Path.of("missing"));
        FileTrees.copy(source.resolve("lib"), dir.resolve("equal/lib"));
        FileTime since = FileTrees.timeAfterChanges(dir);
        assertTrue(FileTrees.isUnchangedSince(source, since));
        switch (change) {
            case "edited" -> {
                FileTime before = Files.getLastModifiedTime(file);
                Files.writeString(file, "y");
                Files.setLastModifiedTime(file, before);
            }
            case "added" -> Files.writeString(file.resolveSibling("more.txt"), "y");
            case "removed" -> Files.delete(file);
            default -> {
                Files.move(source, dir.resolve("aside"));
                Files.move(dir.resolve("equal"), source);
            }
        }

        assertFalse(FileTrees.isUnchangedSince(source, since));
        assertTrue(FileTrees.isUnchangedSince(source, FileTrees.timeAfterChanges(dir)));
    }
}
