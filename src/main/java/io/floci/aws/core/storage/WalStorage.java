package io.floci.aws.core.storage;

import io.floci.aws.core.common.JacksonExceptions;
import io.floci.aws.core.storage.JournalTail.UnreadableRecordException;
import io.floci.core.storage.StorageException;
import io.floci.core.storage.StorageFiles;
import io.floci.core.storage.StorageJson;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.SerializationFeature;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.CRC32C;

/**
 * Write-Ahead Log storage: in-memory reads with append-only binary WAL for durability.
 * Compaction writes a full snapshot and truncates the WAL. It runs periodically and as soon as the WAL
 * is long for the store it holds, and is skipped while nothing has changed since the last snapshot.
 * On startup: load snapshot, then replay WAL entries after snapshot.
 *
 * Binary WAL entry format:
 *   PUT:    [0x01] [4-byte key length] [key bytes] [4-byte value length] [value bytes]
 *   DELETE: [0x02] [4-byte key length] [key bytes]
 *   BATCH:  [0x03] [4-byte map length] [CBOR map bytes]
 *   DELETE_BATCH: [0x04] [4-byte array length] [CBOR key array bytes]
 *   MIXED_BATCH: [0x05] [4-byte payload length] [4-byte map length] [CBOR map bytes]
 *                [4-byte array length] [CBOR key array bytes]
 *
 * Key and value bytes are serialized via Jackson CBOR (compact binary format).
 * Snapshot files use indented JSON for debuggability.
 */
public class WalStorage<K, V> implements StorageBackend<K, V>, StorageWorkerLifecycle {

    private static final Logger LOG = Logger.getLogger(WalStorage.class);

    static final byte OP_PUT = 0x01;
    static final byte OP_DELETE = 0x02;
    static final byte OP_BATCH = 0x03;
    static final byte OP_DELETE_BATCH = 0x04;
    static final byte OP_MIXED_BATCH = 0x05;

    /** A shorter WAL is left to the compaction interval, whatever it holds. */
    private static final long COMPACTION_FLOOR_BYTES = 64L << 20;
    /** A WAL is long for its store at this many snapshots, so rewriting the snapshot costs less than what was logged. */
    static final int COMPACTION_SNAPSHOTS = 4;

    private volatile ConcurrentHashMap<K, V> store = new ConcurrentHashMap<>();
    private final Path snapshotPath;
    private final Path walPath;
    private final ObjectMapper snapshotMapper;
    private final ObjectMapper walMapper;
    private final TypeReference<Map<K, V>> typeReference;
    private final ReentrantReadWriteLock compactionLock = new ReentrantReadWriteLock();
    private final ScheduledExecutorService scheduler;
    private final ChannelSync channelSync;
    private volatile StoreFile.Sync fileSync = StoreFile::force;
    private final long compactionFloorBytes;
    private volatile DataOutputStream walWriter;
    /** The snapshot the store was last read or written as, and the journal's first record when this build began it. */
    private Fingerprint snapshotId = Fingerprint.ABSENT;
    private Fingerprint journalFirst;
    private volatile IOException walFailure;
    private volatile boolean stopped;
    // Set when the data directory is released: another emulator may own the files, so nothing writes them.
    private volatile boolean released;
    // Mutations and compaction hold the write lock; idle stores need no new snapshot.
    private volatile boolean dirty;
    // A long WAL has asked for a compaction. Stays set when that fails, which leaves the next try to the interval
    // rather than to every write; all access holds the write lock.
    private boolean compactionRequested;
    // Retired in memory but not yet appended; all access holds the write lock.
    private final Set<K> unloggedRemovals = new LinkedHashSet<>();

    @FunctionalInterface
    interface ChannelSync {
        void force(FileChannel channel) throws IOException;
    }

    public WalStorage(Path snapshotPath, Path walPath, TypeReference<Map<K, V>> typeReference,
                      long compactionIntervalMs) {
        this(snapshotPath, walPath, typeReference, compactionIntervalMs, channel -> channel.force(true));
    }

    WalStorage(Path snapshotPath, Path walPath, TypeReference<Map<K, V>> typeReference,
               long compactionIntervalMs, ChannelSync channelSync) {
        this(snapshotPath, walPath, typeReference, compactionIntervalMs, channelSync, COMPACTION_FLOOR_BYTES);
    }

    WalStorage(Path snapshotPath, Path walPath, TypeReference<Map<K, V>> typeReference,
               long compactionIntervalMs, ChannelSync channelSync, long compactionFloorBytes) {
        this.channelSync = channelSync;
        this.compactionFloorBytes = compactionFloorBytes;
        this.snapshotPath = snapshotPath;
        this.walPath = walPath;
        this.typeReference = typeReference;

        this.snapshotMapper = StorageJson.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

        this.walMapper = StorageJson.cborMapper();

        this.scheduler = StorageFiles.scheduleEvery("wal-storage-compaction", compactionIntervalMs, this::compact);
    }

    @Override
    public boolean persistIfCurrent(K key, V value) {
        compactionLock.writeLock().lock();
        try {
            if (value == null || store.get(key) != value) {
                return false;
            }
            appendUnloggedRemovals();
            commitBufferedRecord(encodePuts(Map.of(key, value)));
            dirty = true;
            return true;
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    /**
     * Encodes under the lock, as every write of values does: a value several threads change and store is then last
     * logged as it is at its last write, not as an earlier one read it.
     */
    @Override
    public void put(K key, V value) {
        Map<K, V> entry = Map.of(key, value);
        compactionLock.writeLock().lock();
        try {
            byte[] record = encodePuts(entry);
            appendUnloggedRemovals();
            commitBufferedRecord(record);
            store.put(key, value);
            dirty = true;
        } finally {
            compactionLock.writeLock().unlock();
        }
    }


    /** Encodes every entry before publishing or appending any of the batch. */
    @Override
    public void putAll(Map<K, V> entries) {
        Map<K, V> replacements = Map.copyOf(entries);
        if (replacements.isEmpty()) {
            return;
        }
        compactionLock.writeLock().lock();
        try {
            byte[] records = encodePuts(replacements);
            appendUnloggedRemovals();
            commitBufferedRecord(records);
            store.putAll(replacements);
            dirty = true;
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    /** A batch is one length-delimited CBOR map, applied only after the entire frame decodes. */
    @Override
    public void putAllAtomically(Map<K, V> entries) {
        Map<K, V> replacements = Map.copyOf(entries);
        if (replacements.isEmpty()) {
            return;
        }
        commitBatch(OP_BATCH, () -> {
            try {
                return walMapper.writeValueAsBytes(replacements);
            } catch (JacksonException exception) {
                throw new UncheckedIOException("Failed to encode atomic WAL batch",
                        JacksonExceptions.asIOException(exception));
            }
        }, replacements, Set.of());
    }

    @Override
    public void deleteAllAtomically(Set<K> keys) {
        Set<K> deletions = Set.copyOf(keys);
        if (deletions.isEmpty()) {
            return;
        }
        commitBatch(OP_DELETE_BATCH, () -> {
            try {
                return walMapper.writeValueAsBytes(deletions);
            } catch (JacksonException exception) {
                throw new UncheckedIOException("Failed to encode atomic WAL deletions",
                        JacksonExceptions.asIOException(exception));
            }
        }, Map.of(), deletions);
    }

    @Override
    public void applyAtomically(Map<K, V> entries, Set<K> keys) {
        Map<K, V> replacements = Map.copyOf(entries);
        Set<K> deletions = Set.copyOf(keys);
        if (replacements.isEmpty() && deletions.isEmpty()) {
            return;
        }
        commitBatch(OP_MIXED_BATCH, () -> {
            try {
                byte[] puts = walMapper.writeValueAsBytes(replacements);
                byte[] removes = walMapper.writeValueAsBytes(deletions);
                return ByteBuffer.allocate(2 * Integer.BYTES + puts.length + removes.length)
                        .putInt(puts.length).put(puts).putInt(removes.length).put(removes).array();
            } catch (JacksonException exception) {
                throw new UncheckedIOException("Failed to encode mixed atomic WAL batch",
                        JacksonExceptions.asIOException(exception));
            }
        }, replacements, deletions);
    }

    private void commitBatch(byte operation, Supplier<byte[]> encoder, Map<K, V> replacements, Set<K> deletions) {
        compactionLock.writeLock().lock();
        try {
            byte[] payload = encoder.get();
            ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
            candidate.putAll(replacements);
            candidate.keySet().removeAll(deletions);
            ByteBuffer record = ByteBuffer.allocate(1 + Integer.BYTES + payload.length);
            record.put(operation).putInt(payload.length).put(payload).flip();
            appendUnloggedRemovals();
            commitRecord(record);
            store = candidate;
            dirty = true;
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    @Override
    public void putAllDurably(Map<K, V> entries) {
        putAllAtomically(entries);
    }

    @Override
    public Optional<V> get(K key) {
        return Optional.ofNullable(store.get(key));
    }

    @Override
    public void delete(K key) {
        byte[] record = encodeDelete(Objects.requireNonNull(key));
        compactionLock.writeLock().lock();
        try {
            // The native worker-stop fence remains stronger than a recoverable write failure.
            if (stopped) {
                ensureWriterOpen();
            }
            try {
                appendUnloggedRemovals();
                commitBufferedRecord(record);
            } catch (UncheckedIOException | IllegalStateException failure) {
                unloggedRemovals.add(key);
                LOG.errorv(failure, "Removed an entry from memory but could not log the removal to {0}; "
                        + "the next successful write or compaction saves it, and until then a restart brings it back",
                        walPath);
            }
            store.remove(key);
            dirty = true;
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    private void appendUnloggedRemovals() {
        if (unloggedRemovals.isEmpty()) {
            return;
        }
        ByteArrayOutputStream records = new ByteArrayOutputStream();
        for (K key : unloggedRemovals) {
            records.writeBytes(encodeDelete(key));
        }
        commitBufferedRecord(records.toByteArray());
        unloggedRemovals.clear();
    }

    @Override
    public List<V> scan(Predicate<K> keyFilter) {
        return store.entrySet().stream()
                .filter(e -> keyFilter.test(e.getKey()))
                .map(Map.Entry::getValue)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public Set<K> keys() {
        return Set.copyOf(store.keySet());
    }

    @Override
    public boolean isEmpty() {
        return store.isEmpty();
    }

    @Override
    public void flush() {
        compact();
    }

    @Override
    public void load() {
        compactionLock.writeLock().lock();
        try {
            requireOpen();
            loadLocked(false);
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    /** Loads the snapshot and the journal as {@link #load} does, leaving both files where they are. */
    void loadForRead() {
        compactionLock.writeLock().lock();
        try {
            requireOpen();
            loadLocked(true);
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    private void loadLocked(boolean readOnly) {
        VersionedWalMigration.migrate(snapshotPath, walPath, typeReference);
        snapshotId = Fingerprint.ABSENT;
        if (Files.exists(snapshotPath)) {
            try {
                try (InputStream file = Files.newInputStream(snapshotPath);
                        FingerprintingInput json = new FingerprintingInput(new BufferedInputStream(file))) {
                    Map<K, V> data = StoredRecords.json(snapshotPath, typeReference.getType()).readValue(json);
                    // The bytes after the value are part of the file too.
                    json.transferTo(OutputStream.nullOutputStream());
                    StoreFile.requireEntries(snapshotPath, data);
                    store.clear();
                    store.putAll(data);
                    snapshotId = json.fingerprint();
                }
                LOG.infov("Loaded {0} entries from snapshot {1}", store.size(), snapshotPath);
            } catch (JacksonException e) {
                throw StoreFile.unreadable(snapshotPath, e);
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to read snapshot " + snapshotPath, e);
            }
        }

        journalFirst = null;
        if (Files.exists(walPath)) {
            boolean replay = true;
            Base base = readBase();
            if (base != null && base.first().equals(journalPrefix(walPath, base.first().size()))) {
                journalFirst = base.first();
                if (!base.snapshot().equals(snapshotId)) {
                    // The journal continues a snapshot that is no longer on disk: it is not replayed over this one.
                    replay = false;
                    mergeReplacedJournal(readOnly);
                }
            }
            if (replay) {
                int replayed = replayWal(!readOnly);
                LOG.infov("Replayed {0} WAL entries from {1}", replayed, walPath);
                if (replayed > 0) {
                    // The snapshot is behind the log; the next compaction folds the log in.
                    dirty = true;
                }
            }
        } else if (!readOnly) {
            removeOrphanBase();
        }

        openWalWriter();
    }

    @Override
    public void clear() {
        compactionLock.writeLock().lock();
        try {
            if (store.isEmpty() && !dirty && walFailure == null) {
                // The files hold nothing either. A reset clears every store, and few of them were used.
                return;
            }
            store.clear();
            if (released) {
                unloggedRemovals.clear();
                LOG.debugv("Cleared {0} in memory only: it was released", walPath);
                return;
            }
            closeWalWriter();
            try {
                Files.deleteIfExists(walPath);
                journalFirst = null;
                Files.deleteIfExists(basePath());
                // Kept as an empty snapshot: a ready dataset without one is refused at the next start as lost.
                writeSnapshot();
                unloggedRemovals.clear();
                compactionRequested = false;
                dirty = false;
                walFailure = null;
            } catch (JacksonException | IOException e) {
                LOG.errorv(e, "Failed to empty WAL/snapshot files");
                // A snapshot that survived must be overwritten by the next compaction.
                dirty = true;
            }
            openWalWriter();
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    /** The files this store owns while it is open, and the ones it writes them through. */
    List<Path> files() {
        return Stream.of(snapshotPath, walPath)
                .flatMap(file -> Stream.of(file, file.resolveSibling(file.getFileName() + ".tmp"))).toList();
    }

    @Override
    public boolean stopWorkers() {
        if (!StorageFiles.stop(scheduler)) {
            return false;
        }
        compactionLock.writeLock().lock();
        try {
            closeWalWriter();
            stopped = true;
            released = true;
            return true;
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    @Override
    public boolean workersStopped() {
        return scheduler.isTerminated();
    }

    @Override
    public void shutdown() {
        StorageFiles.stop(scheduler);
        compactionLock.writeLock().lock();
        try {
            compact();
            closeWalWriter();
            stopped = true;
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    /** A size and a CRC32C: what tells one file's bytes from another's. */
    record Fingerprint(long size, long crc) {
        /** The snapshot a journal continues when there was none. */
        static final Fingerprint ABSENT = new Fingerprint(-1, 0);

        static Fingerprint of(byte[] bytes) {
            CRC32C checksum = new CRC32C();
            checksum.update(bytes);
            return new Fingerprint(bytes.length, checksum.getValue());
        }

        String describe() {
            return ABSENT.equals(this) ? "none" : size + " " + crc;
        }
    }

    /** What a journal's base file says: the snapshot the journal continues, and its first record. */
    private record Base(Fingerprint snapshot, Fingerprint first) {
    }

    private Path basePath() {
        return walPath.resolveSibling(walPath.getFileName() + ".base");
    }

    /** The base beside the journal, or {@code null} when there is none, or it cannot be read as one. */
    private Base readBase() {
        Path base = basePath();
        if (!Files.isRegularFile(base)) {
            return null;
        }
        try {
            List<String> lines = Files.readAllLines(base);
            if (lines.size() != 2 || !lines.get(0).startsWith("snapshot ") || !lines.get(1).startsWith("record ")) {
                return null;
            }
            String snapshot = lines.get(0).substring("snapshot ".length());
            Fingerprint snapshotPrint = "none".equals(snapshot) ? Fingerprint.ABSENT : parseFingerprint(snapshot);
            Fingerprint firstPrint = parseFingerprint(lines.get(1).substring("record ".length()));
            return snapshotPrint == null || firstPrint == null ? null : new Base(snapshotPrint, firstPrint);
        } catch (IOException e) {
            LOG.warnv(e, "Cannot read the journal base {0}; its journal is replayed as it was", base);
            return null;
        }
    }

    private static Fingerprint parseFingerprint(String text) {
        String[] parts = text.split(" ");
        if (parts.length != 2) {
            return null;
        }
        try {
            long size = Long.parseLong(parts[0]);
            long crc = Long.parseLong(parts[1]);
            return size > 0 && crc >= 0 ? new Fingerprint(size, crc) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Writes the base before the first record of a journal it describes is appended. A directory that takes no new file
     * still takes a rewrite of a base that exists, so that is the fallback.
     */
    private void writeBase(Fingerprint snapshot, Fingerprint first) {
        String text = "snapshot " + snapshot.describe() + "\nrecord " + first.size() + " " + first.crc() + "\n";
        try {
            putBase(text);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to write the journal base " + basePath(), e);
        }
    }

    /** Puts the text of a base in its file: a new file replaces the old one, or the old one is rewritten. */
    void putBase(String text) throws IOException {
        try {
            StorageFiles.writeAtomically(basePath(), tempFile -> Files.writeString(tempFile, text));
        } catch (IOException atomicFailure) {
            try {
                Files.writeString(basePath(), text);
            } catch (IOException rewriteFailure) {
                atomicFailure.addSuppressed(rewriteFailure);
                throw atomicFailure;
            }
        }
    }

    /** Removes the journal a compaction has folded into the snapshot. */
    void deleteJournal() throws IOException {
        Files.deleteIfExists(walPath);
    }

    /**
     * The journal stays after a compaction wrote the snapshot, so it continues that snapshot: its base names it. A
     * journal with no base is replayed as before, which is correct over that snapshot too.
     */
    private void rebaseJournal() {
        if (journalFirst == null) {
            return;
        }
        try {
            writeBase(snapshotId, journalFirst);
        } catch (UncheckedIOException e) {
            LOG.errorv(e, "The journal {0} stays after its compaction, and its base could not be moved to the "
                    + "snapshot", walPath);
            // The base names the snapshot from before this compaction, which the journal no longer continues.
            journalFirst = null;
            try {
                Files.deleteIfExists(basePath());
            } catch (IOException removeFailure) {
                LOG.errorv(removeFailure, "Cannot remove the journal base {0} either", basePath());
            }
        }
    }

    /**
     * Begins a journal: its base names the snapshot it continues and the record about to be its first. A base that
     * cannot be written does not fail the write. The journal then goes on without one, which replays as it always did,
     * and any base left from an earlier journal is removed so it cannot name this one.
     */
    private void beginJournal(byte[] record) {
        Fingerprint first = Fingerprint.of(record);
        try {
            writeBase(snapshotId, first);
            journalFirst = first;
        } catch (UncheckedIOException e) {
            LOG.errorv(e, "Cannot write the journal base {0}; the journal goes on without one", basePath());
            journalFirst = null;
            try {
                Files.deleteIfExists(basePath());
            } catch (IOException removeFailure) {
                LOG.errorv(removeFailure, "Cannot remove the journal base {0} either", basePath());
            }
        }
    }

    /** The first {@code size} bytes of a journal as a fingerprint, or {@code null} when it is shorter. */
    private static Fingerprint journalPrefix(Path journal, long size) {
        if (size > Integer.MAX_VALUE) {
            return null;
        }
        try (InputStream in = Files.newInputStream(journal)) {
            byte[] bytes = in.readNBytes((int) size);
            return bytes.length == size ? Fingerprint.of(bytes) : null;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read the journal " + journal, e);
        }
    }

    private void removeOrphanBase() {
        try {
            Files.deleteIfExists(basePath());
        } catch (IOException e) {
            LOG.errorv(e, "Failed to remove the journal base {0}, which has no journal", basePath());
        }
    }

    /**
     * The journal continues a snapshot that is no longer on disk: a build without journals wrote the file, or a
     * compaction stopped after it wrote the file and before it removed the journal. The file's values stand. A value
     * only the journal holds, whose last record is a put, is added, so a delete the journal logged is not undone. A
     * load writes the file if it added values, then sets the journal and its base aside, not deleted. A read only
     * reports it.
     */
    private void mergeReplacedJournal(boolean readOnly) {
        Map<K, V> file = new HashMap<>(store);
        store.clear();
        replayWal(false);
        Map<K, V> journal = new HashMap<>(store);
        store.clear();
        store.putAll(file);
        List<K> added = new ArrayList<>();
        for (Map.Entry<K, V> entry : journal.entrySet()) {
            if (!file.containsKey(entry.getKey())) {
                store.put(entry.getKey(), entry.getValue());
                added.add(entry.getKey());
            }
        }
        if (readOnly) {
            LOG.warnv("Read past the journal {0}, which snapshot {1} replaced: the snapshot''s values stand and {2} "
                    + "records only the journal had are added. Both files are left as they are", walPath, snapshotPath,
                    added.size());
            return;
        }
        try {
            if (!added.isEmpty()) {
                writeSnapshot();
            }
            Path archive = Files.createTempFile(walPath.toAbsolutePath().getParent(),
                    walPath.getFileName() + ".stale-", ".journal");
            Files.move(walPath, archive, StandardCopyOption.REPLACE_EXISTING);
            if (Files.exists(basePath())) {
                Files.move(basePath(), archive.resolveSibling(archive.getFileName() + ".base"),
                        StandardCopyOption.REPLACE_EXISTING);
            }
            journalFirst = null;
            LOG.warnv("Set aside the journal {0}: snapshot {1} replaced it. Its values yield to the snapshot''s, {2} "
                    + "records only the journal had were added, and the journal is kept at {3}", walPath, snapshotPath,
                    added.size(), archive);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to set aside the journal " + walPath
                    + ", which was not replayed", e);
        }
    }

    /**
     * Reads the store a snapshot and its log hold, replaying the log over the snapshot, and
     * leaves both files as they are: nothing is compacted or deleted.
     */
    static <K, V> Map<K, V> readContents(Path snapshotPath, Path walPath, TypeReference<Map<K, V>> typeReference) {
        try {
            if (VersionedWalMigration.isVersioned(walPath)) {
                return VersionedWalMigration.read(snapshotPath, walPath, typeReference);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("Failed to identify WAL format " + walPath, failure);
        }
        WalStorage<K, V> reader = new WalStorage<>(snapshotPath, walPath, typeReference, Long.MAX_VALUE);
        boolean hadLog = Files.exists(walPath);
        try {
            reader.loadForRead();
            return new HashMap<>(reader.store);
        } finally {
            StorageFiles.stop(reader.scheduler);
            reader.closeWalWriter();
            if (!hadLog) {
                // load() opens the log for appends, creating it; this read must leave no file behind.
                try {
                    Files.deleteIfExists(walPath);
                } catch (IOException e) {
                    LOG.warnv(e, "Failed to remove the empty log {0} a read created", walPath);
                }
            }
        }
    }

    @Override
    public void flushOrThrow() {
        compact(true);
    }

    private void compact() {
        compact(false);
    }

    private void compact(boolean reportFailure) {
        compactionLock.writeLock().lock();
        try {
            if (reportFailure) {
                requireOpen();
            }
            if (reportFailure && walFailure != null) {
                throw new UncheckedIOException("WAL recovery is required before checked persistence", walFailure);
            }
            if (!dirty || released || walFailure != null) {
                return;
            }
            writeSnapshot();
            closeWalWriter();
            try {
                try {
                    deleteJournal();
                } catch (IOException e) {
                    // The journal stays and goes on being appended to: its base must name the snapshot just written.
                    rebaseJournal();
                    throw e;
                }
                Files.deleteIfExists(basePath());
                journalFirst = null;
                unloggedRemovals.clear();
                compactionRequested = false;
            } finally {
                // Reopen even when the delete failed, so later records are still appended.
                openWalWriter();
            }

            dirty = false;
            LOG.debugv("Compacted {0} entries to snapshot, WAL truncated", store.size());
        } catch (JacksonException | IOException e) {
            if (reportFailure) {
                throw new UncheckedIOException("Failed to compact WAL storage", JacksonExceptions.asIOException(e));
            }
            LOG.errorv(e, "Failed to compact WAL storage");
        } finally {
            compactionLock.writeLock().unlock();
        }
    }

    void setFileSync(StoreFile.Sync sync) {
        this.fileSync = sync;
    }

    /**
     * Writes the store as the snapshot and remembers the bytes written, which the journal's base names. It is synced
     * whoever asks for it: the journal is deleted next, and then nothing else holds what the snapshot does.
     */
    private void writeSnapshot() throws IOException {
        Fingerprint[] written = new Fingerprint[1];
        StoreFile.replaceSynced(snapshotPath, tempFile -> {
            try (OutputStream file = Files.newOutputStream(tempFile)) {
                FingerprintingOutput json = new FingerprintingOutput(file);
                snapshotMapper.writeValue(json, store);
                written[0] = json.fingerprint();
            }
        }, fileSync);
        snapshotId = written[0];
    }

    /** Counts and checksums the bytes it passes on: a snapshot's fingerprint, with no copy of the snapshot in memory. */
    private static final class FingerprintingOutput extends FilterOutputStream {
        private final CRC32C checksum = new CRC32C();
        private long size;

        FingerprintingOutput(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            checksum.update(b);
            size++;
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            out.write(bytes, offset, length);
            checksum.update(bytes, offset, length);
            size += length;
        }

        Fingerprint fingerprint() {
            return new Fingerprint(size, checksum.getValue());
        }
    }

    /** Counts and checksums the bytes it reads. Closing it leaves the file to its owner, which closes it. */
    private static final class FingerprintingInput extends FilterInputStream {
        private final CRC32C checksum = new CRC32C();
        private long size;

        FingerprintingInput(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                checksum.update(b);
                size++;
            }
            return b;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            int read = super.read(bytes, offset, length);
            if (read > 0) {
                checksum.update(bytes, offset, read);
                size += read;
            }
            return read;
        }

        @Override
        public long skip(long count) throws IOException {
            byte[] buffer = new byte[8192];
            long skipped = 0;
            while (skipped < count) {
                int read = read(buffer, 0, (int) Math.min(buffer.length, count - skipped));
                if (read < 0) {
                    break;
                }
                skipped += read;
            }
            return skipped;
        }

        @Override
        public void close() {
            // The owner of the file closes it.
        }

        Fingerprint fingerprint() {
            return new Fingerprint(size, checksum.getValue());
        }
    }

    private void commitBufferedRecord(byte[] record) {
        ensureWriterOpen();
        long offset;
        try {
            BasicFileAttributes attributes = Files.readAttributes(walPath, BasicFileAttributes.class);
            if (!attributes.isRegularFile()) {
                throw new IOException("WAL path is not a regular file: " + walPath);
            }
            offset = attributes.size();
        } catch (IOException exception) {
            throw new UncheckedIOException("Failed to inspect WAL at " + walPath, exception);
        }
        if (offset == 0) {
            beginJournal(record);
        }
        DataOutputStream writer = walWriter;
        try {
            writer.write(record);
            writer.flush();
        } catch (IOException exception) {
            rollbackBufferedRecord(writer, offset, exception);
            throw new UncheckedIOException("Failed to append WAL record to " + walPath, exception);
        }
        compactWhenLong(offset + record.length);
    }

    /** Has the compaction thread rewrite the snapshot once the WAL is long, without waiting for the interval. */
    private void compactWhenLong(long walBytes) {
        if (compactionRequested || walBytes <= compactionFloorBytes
                || walBytes <= COMPACTION_SNAPSHOTS * snapshotPath.toFile().length()) {
            return;
        }
        try {
            scheduler.execute(this::compact);
            compactionRequested = true;
        } catch (RejectedExecutionException stopping) {
            LOG.debugv("WAL {0} is left to the compaction at shutdown", walPath);
        }
    }

    private void rollbackBufferedRecord(DataOutputStream writer, long offset, IOException exception) {
        walWriter = null;
        try {
            // Closing may flush pending bytes, so it must happen before truncating the failed append.
            writer.close();
        } catch (IOException closeFailure) {
            addSuppressedFailure(exception, closeFailure);
            walFailure = closeFailure;
        }
        try (FileChannel channel = FileChannel.open(walPath, StandardOpenOption.WRITE)) {
            channel.truncate(offset);
        } catch (IOException rollbackFailure) {
            addSuppressedFailure(exception, rollbackFailure);
            walFailure = rollbackFailure;
        }
        if (walFailure == null) {
            try {
                walWriter = newWalWriter();
            } catch (IOException reopenFailure) {
                addSuppressedFailure(exception, reopenFailure);
                walFailure = reopenFailure;
            }
        }
    }

    private static void addSuppressedFailure(IOException exception, IOException additionalFailure) {
        if (exception != additionalFailure) {
            exception.addSuppressed(additionalFailure);
        }
    }

    private void requireOpen() {
        if (released) {
            throw new StorageException("Storage was released: " + walPath);
        }
    }

    private void ensureWriterOpen() {
        if (walFailure != null) {
            throw new IllegalStateException("WAL recovery is required after an uncertain write", walFailure);
        }
        if (walWriter == null) {
            if (stopped) {
                throw new StorageException("WAL writer is closed");
            }
            throw new IllegalStateException("WAL writer is not open");
        }
    }

    private void commitRecord(ByteBuffer record) {
        ensureWriterOpen();
        try {
            walWriter.flush();
        } catch (IOException exception) {
            walFailure = exception;
            closeWalWriter();
            throw new UncheckedIOException("Failed to flush WAL writer at " + walPath, exception);
        }
        try {
            FileChannel channel = FileChannel.open(walPath, StandardOpenOption.WRITE);
            try {
                long offset = channel.size();
                channel.position(offset);
                if (offset == 0) {
                    byte[] first = new byte[record.remaining()];
                    record.duplicate().get(first);
                    beginJournal(first);
                }
                try {
                    while (record.hasRemaining()) {
                        channel.write(record);
                    }
                    channelSync.force(channel);
                    compactWhenLong(offset + record.limit());
                } catch (IOException exception) {
                    try {
                        channel.truncate(offset);
                        channelSync.force(channel);
                    } catch (IOException rollbackFailure) {
                        addSuppressedFailure(exception, rollbackFailure);
                        walFailure = rollbackFailure;
                        closeWalWriter();
                    }
                    throw exception;
                }
            } finally {
                try {
                    channel.close();
                } catch (IOException exception) {
                    LOG.warnv(exception, "Failed to close WAL commit channel for {0}", walPath);
                }
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("Failed to commit WAL record to " + walPath, exception);
        }
    }

    private byte[] encodePuts(Map<K, V> entries) {
        try {
            ByteArrayOutputStream batch = new ByteArrayOutputStream();
            DataOutputStream records = new DataOutputStream(batch);
            for (Map.Entry<K, V> entry : entries.entrySet()) {
                byte[] key = walMapper.writeValueAsBytes(entry.getKey());
                byte[] value = walMapper.writeValueAsBytes(entry.getValue());
                records.writeByte(OP_PUT);
                records.writeInt(key.length);
                records.write(key);
                records.writeInt(value.length);
                records.write(value);
            }
            records.flush();
            return batch.toByteArray();
        } catch (JacksonException | IOException exception) {
            throw new UncheckedIOException("Failed to encode PUT WAL entries", JacksonExceptions.asIOException(exception));
        }
    }

    private byte[] encodeDelete(K key) {
        try {
            byte[] encodedKey = walMapper.writeValueAsBytes(key);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream record = new DataOutputStream(bytes);
            record.writeByte(OP_DELETE);
            record.writeInt(encodedKey.length);
            record.write(encodedKey);
            record.flush();
            return bytes.toByteArray();
        } catch (JacksonException | IOException exception) {
            throw new UncheckedIOException("Failed to encode DELETE WAL entry", JacksonExceptions.asIOException(exception));
        }
    }

    /**
     * Replays the log on top of the snapshot and returns the number of records applied.
     * <p>
     * A crash can leave a last record that ends early or, after a power failure, one that is zero from some byte on.
     * With {@code cutTornTail} it is cut off before the writer reopens, so records appended afterwards sit behind a
     * valid record and are replayed on the next load. Any other record that cannot be read fails the load and leaves
     * the file alone: good records may follow it, and a store that went on without them would write a snapshot and
     * delete them.
     */
    @SuppressWarnings("unchecked")
    private int replayWal(boolean cutTornTail) {
        int replayed = 0;
        long fileSize;
        try {
            fileSize = Files.size(walPath);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read the size of WAL " + walPath, e);
        }
        ObjectReader entriesReader = StoredRecords.cbor(walPath, typeReference.getType());
        ObjectReader valueReader = entriesReader.forType(
                walMapper.constructType(typeReference.getType()).getContentType());
        long consumed = 0;
        long recordEnd = 0;
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(Files.newInputStream(walPath)))) {
            while (consumed < fileSize) {
                recordEnd = consumed + 1;
                int op = in.readByte();
                if (op < OP_PUT || op > OP_MIXED_BATCH) {
                    throw new UnreadableRecordException("unknown op byte " + op);
                }
                byte[] keyBytes = readFrame(in, fileSize - recordEnd);
                if (keyBytes == null) {
                    break;
                }
                recordEnd += 4 + keyBytes.length;
                if (op == OP_BATCH) {
                    Map<K, V> batch = entriesReader.readValue(keyBytes);
                    if (batch == null || batch.entrySet().stream()
                            .anyMatch(entry -> entry.getKey() == null || entry.getValue() == null)) {
                        throw new UnreadableRecordException("a batch holds a null");
                    }
                    store.putAll(batch);
                } else if (op == OP_DELETE_BATCH) {
                    List<K> keys = walMapper.readValue(keyBytes, walMapper.getTypeFactory().constructCollectionType(
                            List.class, walMapper.constructType(typeReference.getType()).getKeyType()));
                    if (keys == null || keys.stream().anyMatch(key -> key == null)) {
                        throw new UnreadableRecordException("a deletion batch holds a null");
                    }
                    keys.forEach(store::remove);
                } else if (op == OP_MIXED_BATCH) {
                    ByteBuffer payload = ByteBuffer.wrap(keyBytes);
                    if (payload.remaining() < 2 * Integer.BYTES) {
                        throw new UnreadableRecordException("a mixed batch is too short");
                    }
                    int putsLength = payload.getInt();
                    if (putsLength < 1 || putsLength > payload.remaining() - Integer.BYTES) {
                        throw new UnreadableRecordException("a mixed batch has a wrong length");
                    }
                    byte[] puts = new byte[putsLength];
                    payload.get(puts);
                    int removesLength = payload.getInt();
                    if (removesLength < 1 || removesLength != payload.remaining()) {
                        throw new UnreadableRecordException("a mixed batch has a wrong length");
                    }
                    byte[] removes = new byte[removesLength];
                    payload.get(removes);
                    Map<K, V> batch = entriesReader.readValue(puts);
                    List<K> keys = walMapper.readValue(removes, walMapper.getTypeFactory().constructCollectionType(
                            List.class, walMapper.constructType(typeReference.getType()).getKeyType()));
                    if (batch == null || batch.entrySet().stream()
                            .anyMatch(entry -> entry.getKey() == null || entry.getValue() == null)
                            || keys == null || keys.stream().anyMatch(key -> key == null)) {
                        throw new UnreadableRecordException("a mixed batch holds a null");
                    }
                    store.putAll(batch);
                    keys.forEach(store::remove);
                } else if (op == OP_PUT) {
                    byte[] valueBytes = readFrame(in, fileSize - recordEnd);
                    if (valueBytes == null) {
                        break;
                    }
                    recordEnd += 4 + valueBytes.length;
                    K key = (K) walMapper.readValue(keyBytes, Object.class);
                    V value = valueReader.readValue(valueBytes);
                    if (key == null || value == null) {
                        throw new UnreadableRecordException("a put holds a null");
                    }
                    store.put(key, value);
                } else {
                    K key = (K) walMapper.readValue(keyBytes, Object.class);
                    if (key == null) {
                        throw new UnreadableRecordException("a deletion holds a null");
                    }
                    store.remove(key);
                }
                consumed = recordEnd;
                replayed++;
            }
        } catch (EOFException e) {
            LOG.debugv("WAL {0} ends inside the record at offset {1}", walPath, consumed);
        } catch (UnreadableRecordException | JacksonException e) {
            JournalTail.requireUnwritten(snapshotPath.getFileName().toString(), walPath, consumed, recordEnd, e);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to replay WAL " + walPath + " from offset " + consumed, e);
        }
        if (cutTornTail && consumed < fileSize) {
            cutWalTail(consumed, fileSize);
        }
        return replayed;
    }

    /**
     * Reads one length-prefixed frame, or returns {@code null} when the length is larger than the
     * bytes left in the file, which marks the record as torn.
     */
    private static byte[] readFrame(DataInputStream in, long bytesLeft) throws IOException {
        int length = in.readInt();
        if (length < 0) {
            throw new UnreadableRecordException("negative length " + length);
        }
        if (length > bytesLeft - 4) {
            return null;
        }
        byte[] bytes = in.readNBytes(length);
        return bytes.length == length ? bytes : null;
    }

    private void cutWalTail(long lastGoodOffset, long fileSize) {
        try (FileChannel channel = FileChannel.open(walPath, StandardOpenOption.WRITE)) {
            channel.truncate(lastGoodOffset);
            LOG.warnv("Cut {0} unreadable bytes from the end of WAL {1} at offset {2}; "
                    + "the entries in them are lost, entries appended from now on are replayed on the next load",
                    fileSize - lastGoodOffset, walPath, lastGoodOffset);
        } catch (IOException e) {
            // A record appended behind the tail would make it one that the next load refuses.
            throw new UncheckedIOException("Failed to cut the unreadable tail of WAL " + walPath, e);
        }
    }

    private void openWalWriter() {
        if (walFailure != null) {
            return;
        }
        try {
            walWriter = newWalWriter();
            stopped = false;
        } catch (IOException e) {
            LOG.errorv(e, "Failed to open WAL writer at {0}", walPath);
        }
    }

    private DataOutputStream newWalWriter() throws IOException {
        Files.createDirectories(walPath.getParent());
        return new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(walPath,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)));
    }

    private void closeWalWriter() {
        if (walWriter != null) {
            try {
                walWriter.close();
            } catch (IOException e) {
                LOG.errorv(e, "Failed to close WAL writer");
            }
            walWriter = null;
        }
    }
}
