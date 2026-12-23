package io.floci.aws.core.common;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.ProviderMismatchException;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

public final class FileTrees {

    /** More of them only wait for each other in the filesystem. */
    private static final int LINKED_AT_A_TIME = 8;

    private static final Duration LONGEST_CLOCK_TICK = Duration.ofMillis(100);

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

    /**
     * A tree as {@link #stateOf} found it: which directory it is, and a time later than all modifications made to it.
     * Another tree that is moved to its path is another directory, or a newer one that got the key of the deleted one.
     */
    public record State(Object directory, FileTime since) { }

    /** {@link #link(Path, Path, State)} of a tree as it is now, which nothing changes or moves meanwhile. */
    public static void link(Path source, Path target) throws IOException {
        link(source, target, null);
    }

    /**
     * Gives {@code target}, which has nothing yet, the files of the directory {@code source} and everything under it as
     * hard links, so that a file is on disk and in memory once, however many trees have it, and is quickly gone. The
     * directories are its own: a file that one tree gets, loses or has replaced stays as it is in the other. Only a
     * file that is written in place changes in both. A file that cannot be linked is copied. A symbolic link becomes
     * the file it leads to, or an empty directory when it leads to one.
     *
     * @param state what the source was like, which fails the call when it is no longer that at its end: a file or
     *              directory of it was modified, or another tree is at its path; null to take the source as it is
     */
    public static void link(Path source, Path target, State state) throws IOException {
        List<Path> directories = new ArrayList<>();
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                requireUnchanged(directory, attributes.lastModifiedTime(), state);
                Files.createDirectories(target.resolve(source.relativize(directory).toString()));
                directories.add(directory);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                requireUnchanged(file, attributes.lastModifiedTime(), state);
                if (!attributes.isSymbolicLink()) {
                    files.add(file);
                } else if (Files.isDirectory(file)) {
                    Files.createDirectory(target.resolve(source.relativize(file).toString()));
                } else {
                    Files.copy(file, target.resolve(source.relativize(file).toString()));
                }
                return FileVisitResult.CONTINUE;
            }
        });
        int share = Math.ceilDiv(files.size(), LINKED_AT_A_TIME);
        try {
            IntStream.range(0, LINKED_AT_A_TIME).parallel().forEach(part ->
                    files.stream().skip((long) part * share).limit(share)
                            .forEach(file -> linkFile(file, target.resolve(source.relativize(file).toString()))));
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        if (state != null) {
            // After the last link: a file that came or went meanwhile modified its directory, and a tree that was moved
            // to the path meanwhile gave this one files of its own.
            for (Path directory : directories) {
                requireUnchanged(directory, Files.getLastModifiedTime(directory), state);
            }
            if (!state.directory().equals(directoryKey(source))) {
                throw new IOException(source + " has been replaced");
            }
        }
    }

    private static void linkFile(Path file, Path destination) {
        try {
            try {
                Files.createLink(destination, file);
            } catch (UnsupportedOperationException | ProviderMismatchException | FileSystemException e) {
                Files.copy(file, destination);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void requireUnchanged(Path path, FileTime modified, State state) throws IOException {
        if (state != null && modified.compareTo(state.since()) >= 0) {
            throw new IOException(path + " has changed");
        }
    }

    /**
     * The state of the directory {@code tree} now, by which {@link #link} tells later whether it is still the same.
     *
     * @throws UnsupportedOperationException when the filesystem doesn't tell directories or the times of changes apart
     */
    public static State stateOf(Path tree) throws IOException {
        Object directory = directoryKey(tree);
        if (directory == null) {
            throw new UnsupportedOperationException("The filesystem of " + tree + " doesn't tell its directories apart");
        }
        return new State(directory, timeAfterChanges(tree.toAbsolutePath().getParent()));
    }

    private static Object directoryKey(Path tree) throws IOException {
        return Files.readAttributes(tree, BasicFileAttributes.class).fileKey();
    }

    /** A time of the filesystem of {@code directory} that whatever is modified from now on has, or a later one. */
    private static FileTime timeAfterChanges(Path directory) throws IOException {
        Path probe = Files.createTempFile(directory, ".floci-time-", null);
        try {
            FileTime before = Files.getLastModifiedTime(probe);
            long deadline = System.nanoTime() + LONGEST_CLOCK_TICK.toNanos();
            // The clock behind it moves every few milliseconds.
            while (System.nanoTime() < deadline) {
                Files.write(probe, new byte[1]);
                FileTime now = Files.getLastModifiedTime(probe);
                if (now.compareTo(before) > 0) {
                    return now;
                }
                Thread.onSpinWait();
            }
            throw new UnsupportedOperationException("The filesystem of " + directory
                    + " doesn't tell the times of quick changes apart");
        } finally {
            Files.deleteIfExists(probe);
        }
    }
}
