package io.floci.aws.services.lambda.launcher;

import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.services.lambda.model.LambdaFunction;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

/** An unpacked package on disk: the tar that carries it into a container, and the digest of what that tar holds. */
final class CodeTree {

    private static final int BUFFER_BYTES = 64 * 1024;

    private CodeTree() {
    }

    /**
     * The directory with the files of {@code fn}, which its code path can be a symbolic link to. It is the same until a
     * deployment leads the path to another one.
     */
    static Path of(LambdaFunction fn) throws IOException {
        return Path.of(fn.getCodeLocalPath()).toRealPath();
    }

    /** Tells this directory from the one a deployment puts in its place, whose file key and times are others. */
    static String identity(Path root) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(root, BasicFileAttributes.class);
        return attributes.fileKey() + "/" + attributes.creationTime() + "/" + attributes.lastModifiedTime();
    }

    /** What a tree holds: the digest of every file's path and content, the same for equal trees wherever they are. */
    record Contents(String digest, int files, long bytes) {
    }

    /** Reads the files side by side, as a function's first start waits for this. */
    static Contents contents(Path root) throws IOException {
        List<Path> files = files(root);
        List<FileDigest> digests;
        try {
            digests = files.parallelStream().map(CodeTree::digestOf).toList();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        MessageDigest tree = sha256();
        long bytes = 0;
        for (int i = 0; i < files.size(); i++) {
            add(tree, nameOf(root, files.get(i)), digests.get(i).size(), digests.get(i).sha256());
            bytes += digests.get(i).size();
        }
        return new Contents(HexFormat.of().formatHex(tree.digest()), files.size(), bytes);
    }

    /** The {@link Contents#digest}. */
    static String digest(Path root) throws IOException {
        return contents(root).digest();
    }

    /** The path in the tree of one of its files. */
    static String anyFile(Path root) throws IOException {
        return nameOf(root, files(root).getFirst());
    }

    /**
     * Writes the tree as a tar. GNU long names keep a path of any length whole. Every file is executable, as a
     * package is unpacked without its file modes.
     */
    static void writeTar(Path root, OutputStream out) throws IOException {
        writeTar(root, out, null);
    }

    /** {@link #writeTar}, returning the {@link #digest} of what was written. */
    static String writeTarDigested(Path root, OutputStream out) throws IOException {
        MessageDigest tree = sha256();
        writeTar(root, out, tree);
        return HexFormat.of().formatHex(tree.digest());
    }

    private static void writeTar(Path root, OutputStream out, MessageDigest tree) throws IOException {
        byte[] buffer = new byte[BUFFER_BYTES];
        try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out)) {
            for (Path file : files(root)) {
                String name = nameOf(root, file);
                TarArchiveEntry entry = new TarArchiveEntry(name);
                entry.setSize(Files.size(file));
                entry.setMode(0755);
                tar.putArchiveEntry(entry);
                FileDigest written = read(file, buffer, tree == null ? null : sha256(), tar);
                tar.closeArchiveEntry();
                if (tree != null) {
                    add(tree, name, written.size(), written.sha256());
                }
            }
        }
    }

    private record FileDigest(long size, byte[] sha256) {
    }

    private static FileDigest digestOf(Path file) {
        try {
            int buffer = (int) Math.clamp(Files.size(file) + 1, 1, BUFFER_BYTES);
            return read(file, new byte[buffer], sha256(), OutputStream.nullOutputStream());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static FileDigest read(Path file, byte[] buffer, MessageDigest digest, OutputStream out) throws IOException {
        long size = 0;
        try (InputStream in = Files.newInputStream(file)) {
            int read;
            while ((read = in.read(buffer)) >= 0) {
                size += read;
                if (digest != null) {
                    digest.update(buffer, 0, read);
                }
                out.write(buffer, 0, read);
            }
        }
        return new FileDigest(size, digest == null ? null : digest.digest());
    }

    /** The size and the zero byte keep a path and what follows it apart, whatever the path holds. */
    private static void add(MessageDigest tree, String name, long size, byte[] sha256) {
        tree.update(name.getBytes(StandardCharsets.UTF_8));
        tree.update((byte) 0);
        tree.update(ByteBuffer.allocate(Long.BYTES).putLong(size).flip());
        tree.update(sha256);
    }

    private static String nameOf(Path root, Path file) {
        return root.relativize(file).toString();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** Sorted, since equal trees may be listed in different orders. */
    private static List<Path> files(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(path -> !Files.isDirectory(path)).sorted().toList();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }
}
