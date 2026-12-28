package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;

/** One durable pending exec per exact helper; never infer that a missing record is clean. */
class PolicyWriterJournal {
    private static final ObjectMapper JSON = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private static final int MAX_RECORD_BYTES = 8192;
    private static final Set<String> FIELDS = Set.of("version", "owner", "helperId", "state", "execId");
    private final EmulatorConfig config;
    private final String owner;

    PolicyWriterJournal(EmulatorConfig config) {
        this.config = config;
        this.owner = ContainerStorageHelper.ownerIdentity(config);
    }

    /** Only the caller that just created this exact Docker helper may establish its first clean state. */
    void initialize(String helperId) {
        try (Lease lease = lock(helperId)) {
            if (Files.exists(lease.record, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Policy writer record already exists for " + helperId);
            }
            lease.write(null);
        }
    }

    Lease acquire(String helperId) {
        Lease lease = lock(helperId);
        try {
            List<Path> earlier = recordsOfEarlierPorts(lease);
            // More than one tells nothing about the helper, and neither does none: the record stays missing.
            if (earlier.size() == 1 && Files.notExists(lease.record, LinkOption.NOFOLLOW_LINKS)) {
                Path record = earlier.getFirst();
                lease.write(execPendingIn(record, helperId,
                        recorded -> ownerKey(recorded).equals(record.getParent().getFileName().toString())));
            }
            lease.read();
            // Also what a crash after the write above left, which a later port change would find out of date.
            earlier.forEach(record -> remove(record, helperId));
            return lease;
        } catch (RuntimeException failure) {
            try {
                lease.close();
            } catch (RuntimeException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    /**
     * The helper's records under the owners this Floci was before its API port changed. Only in a state directory of
     * its own, where every record is this Floci's.
     */
    private List<Path> recordsOfEarlierPorts(Lease lease) {
        if (!FlociOwnership.hasState(config)) {
            return List.of();
        }
        try (Stream<Path> owners = Files.list(lease.directory.getParent())) {
            return owners.filter(owner -> !owner.equals(lease.directory))
                    .map(owner -> owner.resolve(lease.record.getFileName()))
                    .filter(record -> Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS)).toList();
        } catch (IOException failure) {
            throw new IllegalStateException("Could not list policy writer records", failure);
        }
    }

    private static void remove(Path record, String helperId) {
        try {
            Files.delete(record);
            Files.deleteIfExists(record.resolveSibling(helperId + ".lock"));
            forceDirectory(record.getParent());
        } catch (IOException failure) {
            throw new IllegalStateException("Could not move policy writer record for " + helperId, failure);
        }
    }

    /** The caller has confirmed removal of the exact helper, not just a successful stop response. */
    void forget(String helperId) {
        Path directory = directory();
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Lease lease = lock(helperId)) {
            Files.deleteIfExists(lease.record);
            Files.deleteIfExists(lease.temporary);
            forceDirectory(directory);
        } catch (IOException failure) {
            throw new IllegalStateException("Could not remove policy writer record for " + helperId, failure);
        }
        try {
            Files.deleteIfExists(directory.resolve(helperId + ".lock"));
            forceDirectory(directory);
        } catch (IOException failure) {
            throw new IllegalStateException("Could not remove policy writer lock for " + helperId, failure);
        }
    }

    List<String> helpers() {
        Path directory = directory();
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(directory)) {
            return entries.map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(".json") || name.endsWith(".tmp") || name.endsWith(".lock"))
                    .map(name -> name.substring(0, name.lastIndexOf('.')))
                    .peek(PolicyWriterJournal::identity).distinct().sorted().toList();
        } catch (IOException failure) {
            throw new IllegalStateException("Could not list policy writer records", failure);
        }
    }

    private Path directory() {
        String persistent = config.storage().persistentPath();
        if (persistent == null || persistent.isBlank()) {
            throw new IllegalStateException("Security-group writer fencing requires the persistent data path");
        }
        return Path.of(persistent).toAbsolutePath().resolve(SecurityGroupFirewallManager.POLICY_WRITERS_DIRECTORY).resolve(ownerKey(owner));
    }

    private static String ownerKey(String owner) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(owner.getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
    }

    /** The exec {@code record} names as pending for {@code helperId}, null when it names none. */
    private static String execPendingIn(Path record, String helperId, Predicate<String> owned) {
        try (InputStream input = Files.newInputStream(record, LinkOption.NOFOLLOW_LINKS)) {
            byte[] content = input.readNBytes(MAX_RECORD_BYTES + 1);
            if (content.length > MAX_RECORD_BYTES) {
                throw new IllegalStateException("Policy writer record is too large");
            }
            JsonNode value = JSON.readTree(content);
            if (value == null || !value.isObject() || value.size() != FIELDS.size()
                    || !value.has("version") || !value.get("version").isIntegralNumber()
                    || !value.get("version").canConvertToInt()
                    || value.get("version").intValue() != 1
                    || value.path("owner").textValue() == null
                    || !owned.test(value.path("owner").textValue())
                    || !helperId.equals(value.path("helperId").textValue())
                    || !value.has("execId")) {
                throw new IllegalStateException("Invalid policy writer ownership record");
            }
            if ("ready".equals(value.path("state").textValue()) && value.get("execId").isNull()) {
                return null;
            }
            if (!"pending".equals(value.path("state").textValue())) {
                throw new IllegalStateException("Invalid policy writer record state");
            }
            String execId = value.get("execId").textValue();
            identity(execId);
            return execId;
        } catch (IOException | JacksonException failure) {
            throw new IllegalStateException("Cannot read policy writer record for " + helperId, failure);
        }
    }

    private Lease lock(String helperId) {
        identity(helperId);
        Path directory = directory();
        FileChannel channel = null;
        try {
            Files.createDirectories(directory);
            // Persist the owner directory and its entry under the existing durable data root.
            forceDirectory(directory);
            forceDirectory(directory.getParent());
            forceDirectory(directory.getParent().getParent());
            channel = FileChannel.open(directory.resolve(helperId + ".lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            FileLock lock = channel.tryLock();
            if (lock == null) {
                throw new IllegalStateException("Another process owns the policy writer for " + helperId);
            }
            return new Lease(helperId, directory, channel, lock);
        } catch (IOException | RuntimeException failure) {
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            throw new IllegalStateException("Could not own policy writer for " + helperId, failure);
        }
    }

    private static void identity(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalStateException("Invalid exact policy writer identity");
        }
    }

    private static void forceDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    class Lease implements AutoCloseable {
        private final String helperId;
        private final Path directory;
        private final Path record;
        private final Path temporary;
        private final FileChannel channel;
        private final FileLock lock;
        private String pendingExecId;

        private Lease(String helperId, Path directory, FileChannel channel, FileLock lock) {
            this.helperId = helperId;
            this.directory = directory;
            this.record = directory.resolve(helperId + ".json");
            this.temporary = directory.resolve(helperId + ".tmp");
            this.channel = channel;
            this.lock = lock;
        }

        String pendingExecId() {
            return pendingExecId;
        }

        void started(String execId) {
            identity(execId);
            if (pendingExecId != null) {
                throw new IllegalStateException("A policy writer is already pending for " + helperId);
            }
            write(execId);
        }

        void completed(String execId) {
            if (execId == null || !execId.equals(pendingExecId)) {
                throw new IllegalStateException("Policy writer identity changed for " + helperId);
            }
            write(null);
        }

        private void read() {
            pendingExecId = execPendingIn(record, helperId, owner::equals);
        }

        private void write(String execId) {
            try {
                byte[] content = JSON.writeValueAsBytes(new Entry(1, owner, helperId,
                        execId == null ? "ready" : "pending", execId));
                if (content.length > MAX_RECORD_BYTES) {
                    throw new IllegalStateException("Policy writer record is too large");
                }
                try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    ByteBuffer bytes = ByteBuffer.wrap(content);
                    while (bytes.hasRemaining()) {
                        output.write(bytes);
                    }
                    output.force(true);
                }
                Files.move(temporary, record, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                forceDirectory(directory);
                pendingExecId = execId;
            } catch (IOException | JacksonException failure) {
                throw new IllegalStateException("Cannot persist policy writer record for " + helperId, failure);
            }
        }

        @Override
        public void close() {
            try {
                lock.release();
            } catch (IOException failure) {
                throw new IllegalStateException("Could not release policy writer lock for " + helperId, failure);
            } finally {
                try {
                    channel.close();
                } catch (IOException failure) {
                    throw new IllegalStateException("Could not close policy writer lock for " + helperId, failure);
                }
            }
        }
    }

    @RegisterForReflection
    private record Entry(int version, String owner, String helperId, String state, String execId) {}
}
