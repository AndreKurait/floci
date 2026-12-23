package io.floci.aws.core.common;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.stream.Stream;

public final class FileTrees {

    /** The threads that copy the files of every tree, so that many copies at once don't bring as many threads each. */
    private static final ForkJoinPool COPIES =
            new ForkJoinPool(Math.clamp(Runtime.getRuntime().availableProcessors(), 2, 8));

    private static final Duration LONGEST_CLOCK_TICK = Duration.ofSeconds(3);

    private FileTrees() {
    }

    /**
     * Deletes a file, or a directory and everything under it. A missing path is not an error. A
     * failure does not stop the rest: the first one is thrown, with the later ones suppressed.
     */
    public static void delete(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(root)) {
            paths = walk.sorted(Comparator.reverseOrder()).toList();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        IOException failure = null;
        for (Path path : paths) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /** {@link #copy(Path, Path, FileTime)} of a tree as it is now. */
    public static void copy(Path source, Path target) throws IOException {
        copy(source, target, null);
    }

    /**
     * Copies the directory {@code source} with everything under it to {@code target}, which has nothing yet. The two
     * share no file, so a change of one does not reach the other, but a filesystem that can lets them share the bytes
     * on disk until then. A link becomes the file it leads to, or an empty directory when it leads to one.
     *
     * @param unchangedSince a {@link #timeAfterChanges} of the source, which fails the copy when anything in the source
     *                       has changed since then; null to take the source as it is
     */
    public static void copy(Path source, Path target, FileTime unchangedSince) throws IOException {
        List<Path> directories = new ArrayList<>();
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                Files.createDirectories(target.resolve(source.relativize(directory).toString()));
                directories.add(directory);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (attributes.isSymbolicLink() && Files.isDirectory(file)) {
                    Files.createDirectory(target.resolve(source.relativize(file).toString()));
                } else {
                    files.add(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        try {
            COPIES.submit(() -> files.parallelStream().forEach(file ->
                    copyFile(file, target.resolve(source.relativize(file).toString()), unchangedSince))).join();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        if (unchangedSince != null) {
            // After its files: one that came or went meanwhile changed the directory it is in.
            for (Path directory : directories) {
                requireUnchanged(directory, unchangedSince);
            }
        }
    }

    private static void copyFile(Path file, Path destination, FileTime unchangedSince) {
        try {
            Files.copy(file, destination);
            if (unchangedSince != null) {
                requireUnchanged(file, unchangedSince);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void requireUnchanged(Path path, FileTime since) throws IOException {
        if (changeTime(path).compareTo(since) >= 0) {
            throw new IOException(path + " has changed");
        }
    }

    /**
     * A time of the filesystem of {@code directory} that is later than all changes made there until now, so that every
     * change from now on has this time or a later one. It is the time at which an inode changes, which no program can
     * set as it can the time of a file's last modification.
     *
     * @throws UnsupportedOperationException when the filesystem doesn't tell it
     */
    public static FileTime timeAfterChanges(Path directory) throws IOException {
        Path probe = Files.createTempFile(directory, ".floci-time-", null);
        try {
            FileTime before = changeTime(probe);
            long deadline = System.nanoTime() + LONGEST_CLOCK_TICK.toNanos();
            // The clock behind it moves every few milliseconds, or every second on an old filesystem.
            while (System.nanoTime() < deadline) {
                Files.setLastModifiedTime(probe, before);
                FileTime now = changeTime(probe);
                if (now.compareTo(before) > 0) {
                    return now;
                }
                Thread.onSpinWait();
            }
            throw new IOException("The clock of the filesystem at " + directory + " stands still");
        } finally {
            Files.deleteIfExists(probe);
        }
    }

    private static FileTime changeTime(Path path) throws IOException {
        return (FileTime) Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS);
    }
}
