package io.floci.aws.core.common;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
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
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.IntStream;
import java.util.stream.Stream;

public final class FileTrees {

    /** How many files of a tree are copied at a time. More of them only wait for each other in the filesystem. */
    private static final int COPIES = 8;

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
     * Copies the directory {@code source} with everything under it to {@code target}, which has nothing yet. The two
     * share no file, so a change of one does not reach the other, but a filesystem that can lets them share the bytes
     * on disk until then. A link becomes the file it leads to, or an empty directory when it leads to one.
     */
    public static void copy(Path source, Path target) throws IOException {
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                Files.createDirectories(target.resolve(source.relativize(directory).toString()));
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
        int share = Math.ceilDiv(files.size(), COPIES);
        // A part keeps its failure until all have ended: thrown at once it would come back while others still write.
        Queue<UncheckedIOException> failures = new ConcurrentLinkedQueue<>();
        IntStream.range(0, COPIES).parallel().forEach(part -> {
            try {
                files.stream().skip((long) part * share).limit(share).takeWhile(file -> failures.isEmpty())
                        .forEach(file -> copyFile(file, target.resolve(source.relativize(file).toString())));
            } catch (UncheckedIOException e) {
                failures.add(e);
            }
        });
        if (!failures.isEmpty()) {
            throw failures.peek().getCause();
        }
    }

    private static void copyFile(Path file, Path destination) {
        try {
            Files.copy(file, destination);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Whether nothing in the directory {@code tree} has changed since {@code since}, a {@link #timeAfterChanges} of its
     * filesystem. A file that came or went changed the directory it is in.
     */
    public static boolean isUnchangedSince(Path tree, FileTime since) throws IOException {
        // One look at each file, as this is all that another function with a package of thousands of files waits for.
        Map<String, Object> attributes = Files.readAttributes(tree, "unix:ctime,isDirectory", LinkOption.NOFOLLOW_LINKS);
        if (((FileTime) attributes.get("ctime")).compareTo(since) >= 0) {
            return false;
        }
        if (Boolean.TRUE.equals(attributes.get("isDirectory"))) {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(tree)) {
                for (Path entry : entries) {
                    if (!isUnchangedSince(entry, since)) {
                        return false;
                    }
                }
            } catch (DirectoryIteratorException e) {
                throw e.getCause();
            }
        }
        return true;
    }

    /**
     * A time of the filesystem of {@code directory} that is later than all changes made there until now, so that every
     * change from now on has this time or a later one. It is the time at which an inode changes, which no program can
     * set as it can the time of a file's last modification.
     *
     * @throws UnsupportedOperationException when the filesystem doesn't tell it, or only roughly
     */
    public static FileTime timeAfterChanges(Path directory) throws IOException {
        Path probe = Files.createTempFile(directory, ".floci-time-", null);
        try {
            FileTime before = changeTime(probe);
            long deadline = System.nanoTime() + LONGEST_CLOCK_TICK.toNanos();
            // The clock behind it moves every few milliseconds.
            while (System.nanoTime() < deadline) {
                Files.setLastModifiedTime(probe, before);
                FileTime now = changeTime(probe);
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

    private static FileTime changeTime(Path path) throws IOException {
        return (FileTime) Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS);
    }
}
