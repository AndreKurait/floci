package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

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
    void linksEachFileIntoDirectoriesOfItsOwn(@TempDir Path dir) throws IOException {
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

        FileTrees.link(source, target, FileTrees.stateOf(source));

        for (int number = 0; number < 300; number++) {
            String file = "d" + number % 7 + "/e" + number % 3 + "/f" + number;
            assertTrue(Files.isSameFile(source.resolve(file), target.resolve(file)), file);
        }
        assertEquals("content 0", Files.readString(target.resolve("link")));
        assertFalse(Files.isSymbolicLink(target.resolve("link")));
        for (String empty : List.of("empty", "directory-link")) {
            assertEquals(0, target.resolve(empty).toFile().list().length, empty);
        }

        Files.writeString(source.resolve("d0/new"), "new");
        Files.delete(source.resolve("d1/e1/f1"));
        Files.move(Files.writeString(dir.resolve("other"), "replaced"), source.resolve("d2/e2/f2"),
                StandardCopyOption.REPLACE_EXISTING);
        assertFalse(Files.exists(target.resolve("d0/new")));
        assertEquals("content 1", Files.readString(target.resolve("d1/e1/f1")));
        assertEquals("content 2", Files.readString(target.resolve("d2/e2/f2")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"edited", "added", "removed", "older", "newer"})
    void aTreeThatHasChangedSinceIsNotLinked(String change, @TempDir Path dir) throws IOException {
        Path source = dir.resolve("source");
        Path file = source.resolve("lib/file.txt");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "x");
        FileTrees.link(source, dir.resolve("older"));
        FileTrees.State state = FileTrees.stateOf(source);
        FileTrees.link(source, dir.resolve("first"), state);
        FileTrees.link(source, dir.resolve("newer"), state);
        switch (change) {
            case "edited" -> Files.writeString(file, "y");
            case "added" -> Files.writeString(file.resolveSibling("more.txt"), "y");
            case "removed" -> Files.delete(file);
            default -> {
                // Another tree at its path, which was made before its state was taken or after.
                Files.move(source, dir.resolve("aside"));
                Files.move(dir.resolve(change), source);
            }
        }

        assertThrows(IOException.class, () -> FileTrees.link(source, dir.resolve("changed"), state));
        FileTrees.link(source, dir.resolve("as-it-is"));
    }

    /**
     * A deployment moves another package to the path of the first while its files are linked. The other one's directories
     * can be newer than what is known of the first, or older, when it lay beside it already.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTreeReplacedWhileItIsLinkedGivesAllOfItsFilesOrNone(boolean olderReplacement, @TempDir Path dir) throws Exception {
        int files = 400;
        for (String name : List.of("one", "two")) {
            for (int number = 0; number < files; number++) {
                Path file = dir.resolve(name).resolve("d" + number % 10).resolve("f" + number);
                Files.createDirectories(file.getParent());
                Files.writeString(file, name);
            }
        }
        Random random = new Random(7);
        int whole = 0;
        int refused = 0;
        try (ExecutorService deployment = Executors.newSingleThreadExecutor()) {
            for (int round = 0; round < 300; round++) {
                Path current = dir.resolve("current-" + round);
                Path replacement = dir.resolve("replacement-" + round);
                if (olderReplacement) {
                    FileTrees.link(dir.resolve("two"), replacement);
                }
                FileTrees.link(dir.resolve("one"), current);
                FileTrees.State state = FileTrees.stateOf(current);
                if (!olderReplacement) {
                    FileTrees.link(dir.resolve("two"), replacement);
                }
                long delay = random.nextLong(4_000_000);
                CountDownLatch begin = new CountDownLatch(1);
                Path aside = dir.resolve("aside-" + round);
                Future<?> replaced = deployment.submit(() -> {
                    begin.await();
                    long from = System.nanoTime();
                    while (System.nanoTime() - from < delay) {
                        Thread.onSpinWait();
                    }
                    Files.move(current, aside, StandardCopyOption.ATOMIC_MOVE);
                    return Files.move(replacement, current, StandardCopyOption.ATOMIC_MOVE);
                });
                Path target = dir.resolve("target-" + round);
                begin.countDown();
                try {
                    FileTrees.link(current, target, state);
                    whole++;
                    for (int number = 0; number < files; number++) {
                        assertEquals("one", Files.readString(target.resolve("d" + number % 10).resolve("f" + number)),
                                "file " + number + " of round " + round);
                    }
                } catch (IOException replacedMeanwhile) {
                    refused++;
                }
                replaced.get(10, TimeUnit.SECONDS);
                for (Path done : List.of(current, aside, target)) {
                    FileTrees.delete(done);
                }
            }
        }
        assertTrue(whole > 0 && refused > 0, whole + " whole, " + refused + " refused: the replacement never met a link");
    }
}
