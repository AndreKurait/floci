package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.dynamodb.model.PointInTimeBlock;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.zip.Deflater;

/**
 * Stores the point-in-time histories of all tables and answers what a restore or an export asks of them. The newest
 * changes of a table are stored each on its own, under {@code <storage key>#<sequence>}. Once they fill a block, one
 * entry with all of them, packed, takes their place under the key of the oldest.
 *
 * <p>{@link PointInTimeHistory} chooses the changes of a block and counts its size. Only this class packs and unpacks
 * one.
 */
final class PointInTimeStore {

    private static final Logger LOG = Logger.getLogger(PointInTimeStore.class);

    /** A backend with a journal waits for the disk once for each step. */
    private static final int BLOCKS_PER_STEP = 100;

    /**
     * What a restore to a time needs to know.
     *
     * @param firstAfter the first change after that time of each item that has one
     * @param unchangedSince the other items with a change in the history
     */
    record FirstChanges(Map<String, PointInTimeChange> firstAfter, Set<String> unchangedSince) {}

    private final StorageBackend<String, PointInTimeChange> backend;
    private final String defaultAccountId;
    private final PackedJson<PointInTimeChange> json;
    private final PackedJson<String> itemKeysJson;
    private final int blockBytes;
    private boolean packingSuspended;

    PointInTimeStore(StorageBackend<String, PointInTimeChange> backend, String defaultAccountId) {
        // The fastest level packs in half the time of the default one and keeps about 12% fewer changes.
        this(backend, defaultAccountId, BlockCompression.gzip(Deflater.BEST_SPEED), PackedJson.BLOCK_BYTES);
    }

    /** @param blockBytes the item data that fills a block */
    PointInTimeStore(StorageBackend<String, PointInTimeChange> backend, String defaultAccountId,
                     BlockCompression compression, int blockBytes) {
        this.backend = backend;
        this.defaultAccountId = defaultAccountId;
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        this.json = new PackedJson<>(mapper, PointInTimeChange.class, compression);
        this.itemKeysJson = new PackedJson<>(mapper, String.class, compression);
        this.blockBytes = blockBytes;
    }

    Collection<PointInTimeHistory> load() {
        Map<String, PointInTimeChange> stored = new HashMap<>();
        if (backend instanceof AccountAwareStorageBackend<PointInTimeChange> aware) {
            stored.putAll(aware.scanAllAccountsRaw());
        } else {
            for (String key : backend.keys()) {
                backend.get(key).ifPresent(change -> stored.put(defaultAccountId + "/" + key, change));
            }
        }
        Map<String, PointInTimeHistory> histories = new LinkedHashMap<>();
        stored.entrySet().stream()
                .sorted(Comparator.comparingLong(entry -> entry.getValue().getSequence()))
                .forEach(entry -> histories
                        .computeIfAbsent(entry.getKey().substring(0, entry.getKey().lastIndexOf('#')),
                                scopedKey -> new PointInTimeHistory(
                                        scopedKey.substring(0, scopedKey.indexOf('/')),
                                        scopedKey.substring(scopedKey.indexOf('/') + 1)))
                        .load(entry.getValue()));
        return histories.values();
    }

    /**
     * Saves the newest entry with the start of the history before the removed entries are deleted, so a reload never
     * advertises missing history. Call it under the lock of the history.
     */
    void saveNewest(PointInTimeHistory history, List<PointInTimeChange> removed) {
        PointInTimeChange newest = history.newest();
        newest.setHistoryStartDateTime(history.start());
        AccountAwareStorageBackend.putInAccount(backend, history.accountId(), key(history, newest), newest);
        delete(history, removed);
    }

    /** Call it under the lock of the history. */
    void delete(PointInTimeHistory history, List<PointInTimeChange> removed) {
        for (PointInTimeChange change : removed) {
            AccountAwareStorageBackend.deleteInAccount(backend, history.accountId(), key(history, change));
        }
    }

    /**
     * Packs the oldest open changes once they fill a block. Call it without the lock of the history: packing takes
     * time, and writes of other items go on meanwhile. The changes stay as they are when it fails, since the write
     * that packs them must not fail with it.
     */
    void packFullBlock(PointInTimeHistory history) {
        try {
            List<PointInTimeChange> changes;
            synchronized (history) {
                changes = history.selectFullBlock(blockBytes);
            }
            if (!changes.isEmpty()) {
                packAndStore(history, changes);
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not pack point-in-time changes of {0}", history.storageKey());
        }
    }

    private void packAndStore(PointInTimeHistory history, List<PointInTimeChange> changes) {
        try {
            PointInTimeChange block = pack(changes);
            synchronized (history) {
                if (history.stillHolds(changes)) {
                    storeBlock(history, changes, block);
                }
            }
        } finally {
            synchronized (history) {
                history.endPacking();
            }
        }
    }

    /** Packs all open changes but the last few that fill no block. Call it before the history is used. */
    void packLoaded(PointInTimeHistory history) {
        try {
            synchronized (history) {
                List<List<PointInTimeChange>> full = history.fullBlocks(blockBytes);
                for (int from = 0; from < full.size(); from += BLOCKS_PER_STEP) {
                    storeBlocks(history, full.subList(from, Math.min(from + BLOCKS_PER_STEP, full.size())));
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not pack the stored point-in-time changes of {0}", history.storageKey());
        }
    }

    private void storeBlocks(PointInTimeHistory history, List<List<PointInTimeChange>> full) {
        List<PointInTimeChange> blocks = new ArrayList<>();
        List<PointInTimeChange> removed = new ArrayList<>();
        for (List<PointInTimeChange> changes : full) {
            PointInTimeChange block = pack(changes);
            block.setHistoryStartDateTime(history.start());
            blocks.add(block);
            removed.addAll(changes.subList(1, changes.size()));
        }
        replace(history, removed, blocks);
        for (int i = 0; i < blocks.size(); i++) {
            history.replaceByBlock(full.get(i), blocks.get(i));
        }
    }

    /**
     * Call it before the backend is wiped: no block is stored from now on. A block that is being packed would
     * otherwise bring back changes from before the wipe.
     */
    synchronized void suspendPacking() {
        packingSuspended = true;
    }

    synchronized void resumePacking() {
        packingSuspended = false;
    }

    /** Synchronized, so that no block is being stored any more once {@link #suspendPacking} returns. */
    private synchronized void storeBlock(PointInTimeHistory history, List<PointInTimeChange> changes,
                                         PointInTimeChange block) {
        if (!packingSuspended) {
            block.setHistoryStartDateTime(history.start());
            replace(history, changes.subList(1, changes.size()), List.of(block));
            history.replaceByBlock(changes, block);
        }
    }

    private PointInTimeChange pack(List<PointInTimeChange> changes) {
        PointInTimeChange first = changes.getFirst();
        Instant lastTime = changes.stream().map(PointInTimeChange::getTime).max(Comparator.naturalOrder())
                .orElseThrow();
        long itemBytes = changes.stream().mapToLong(PointInTimeHistory::itemBytes).sum();
        List<String> itemKeys = changes.stream().map(PointInTimeChange::getItemKey).distinct().toList();
        return PointInTimeChange.ofBlock(first.getSequence(), first.getTime(),
                new PointInTimeBlock(changes.getLast().getSequence(), lastTime, itemBytes, json.pack(changes),
                        itemKeysJson.pack(itemKeys)));
    }

    /** Unpacks only the blocks with the first change of an item after {@code time}. For the others their keys do. */
    FirstChanges firstChangesAfter(Instant time, List<PointInTimeChange> entries) {
        Map<String, PointInTimeChange> firstAfter = new HashMap<>();
        Set<String> written = new HashSet<>();
        for (PointInTimeChange entry : entries) {
            PointInTimeBlock block = entry.getBlock();
            if (block != null) {
                List<String> itemKeys = itemKeysJson.unpack(block.packedKeys());
                written.addAll(itemKeys);
                if (!block.lastTime().isAfter(time) || firstAfter.keySet().containsAll(itemKeys)) {
                    continue;
                }
            }
            for (PointInTimeChange change : changesOf(entry)) {
                written.add(change.getItemKey());
                if (change.getTime().isAfter(time)) {
                    firstAfter.putIfAbsent(change.getItemKey(), change);
                }
            }
        }
        written.removeAll(firstAfter.keySet());
        return new FirstChanges(firstAfter, written);
    }

    /** The changes from {@code time} on, oldest first. One block at a time is unpacked. */
    Iterable<PointInTimeChange> changesFrom(Instant time, List<PointInTimeChange> entries) {
        return () -> entries.stream()
                .filter(entry -> entry.getBlock() == null || !entry.getBlock().lastTime().isBefore(time))
                .flatMap(entry -> changesOf(entry).stream())
                .filter(change -> !change.getTime().isBefore(time))
                .iterator();
    }

    /** The changes from {@code sequence} on, oldest first. Call it under the lock of the history. */
    Iterable<PointInTimeChange> changesFrom(long sequence, PointInTimeHistory history) {
        List<PointInTimeChange> entries = history.entriesFrom(sequence);
        return () -> entries.stream()
                .flatMap(entry -> changesOf(entry).stream())
                .filter(change -> change.getSequence() >= sequence)
                .iterator();
    }

    private List<PointInTimeChange> changesOf(PointInTimeChange entry) {
        return entry.getBlock() == null ? List.of(entry) : json.unpack(entry.getBlock().packed());
    }

    /** In one step, so a crash leaves the backend as it was before or after. */
    private void replace(PointInTimeHistory history, List<PointInTimeChange> removed,
                         List<PointInTimeChange> blocks) {
        StorageBatch<String, PointInTimeChange> batch = StorageBatch.of(
                blocks.stream().collect(Collectors.toMap(block -> key(history, block), Function.identity())),
                removed.stream().map(change -> key(history, change)).toList());
        if (backend instanceof AccountAwareStorageBackend<PointInTimeChange> aware) {
            aware.applyIn(history.accountId(), batch);
        } else {
            backend.apply(batch);
        }
    }

    private static String key(PointInTimeHistory history, PointInTimeChange change) {
        return history.storageKey() + "#" + change.getSequence();
    }
}
