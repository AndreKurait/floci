package io.floci.aws.core.storage;

import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.StorageBatch;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RegionScopedStorageCustomRegionTest {

    private static final String ACCOUNT = "000000000000";
    private static final String FILE = "custom-region-records.json";
    private static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() {};

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void customRecordsAreAbsentFromTheDefaultRegionsKeyView(String mode) {
        StorageFactory factory = StorageFactories.open(directory, mode, "000000000000");
        try {
            RegionScopedStorage<String> custom = store(factory, "lab-cd-1");
            custom.put("item", "custom");
            assertEquals(Set.of(), store(factory, "us-east-1").keys());
            assertEquals(Set.of("item"), custom.keys());
            assertEquals(Set.of(new RegionScopedStorage.RegionEntry<>("lab-cd-1", "item", "custom")),
                    Set.copyOf(custom.scanEveryRegion()));
        } finally {
            factory.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void clearingTheDefaultRegionKeepsTheCustomRegionsRecords(String mode) {
        StorageFactory factory = StorageFactories.open(directory, mode, "000000000000");
        try {
            RegionScopedStorage<String> custom = store(factory, "lab-cd-1");
            custom.put("item", "custom");
            store(factory, "us-east-1").clear();
            assertEquals(Optional.of("custom"), custom.get("item"));
        } finally {
            factory.shutdownAll();
        }
    }

    /**
     * What an older Floci stored in a custom Region has the key {@code <region>/<key>}: it was found from that Region
     * and, under the whole key, from the default one. Both still find it after the upgrade, in every mode and account.
     */
    @ParameterizedTest
    @CsvSource({"persistent,DEFAULT", "hybrid,DEFAULT", "wal,DEFAULT", "persistent,APPEND_HEAVY",
            "hybrid,APPEND_HEAVY", "wal,APPEND_HEAVY"})
    void anEarlierCustomRegionRecordIsFoundWhereverItWasFound(String mode, WriteProfile profile) {
        storeEarlier(mode, profile, Map.of("lab-cd-1/item", "custom", "lab-cd-1/app/env", "nested",
                "us-west-2/item", "west", "us-east-1/item", "east", "older", "regionless", "older/path", "slash"));
        for (int start = 0; start < 2; start++) {
            StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
            try {
                RegionScopedStorage<String> custom = view(factory, "lab-cd-1", profile);
                RegionScopedStorage<String> east = view(factory, "us-east-1", profile);
                assertEquals(Set.of("item", "app/env"), custom.keys());
                assertEquals(Optional.of("custom"), custom.get("item"));
                assertEquals(Optional.of("nested"), custom.get("app/env"));
                assertEquals(Set.of("custom", "nested"), Set.copyOf(custom.scan(key -> true)));
                assertEquals(Set.of("item", "older", "older/path", "lab-cd-1/item", "lab-cd-1/app/env"), east.keys());
                assertEquals(Optional.of("custom"), east.get("lab-cd-1/item"));
                assertEquals(Optional.of("east"), east.get("item"));
                assertEquals(Optional.of("regionless"), east.get("older"));
                assertEquals(Optional.of("slash"), east.get("older/path"));
                assertEquals(Set.of("item"), view(factory, "us-west-2", profile).keys());
                assertEquals(Set.of(), view(factory, "lab-cd-2", profile).keys());
                assertEquals(Optional.of("custom"), east.readInAccount(ACCOUNT, "lab-cd-1", "item"));
                assertEquals(Optional.of("other"), east.readInAccount("111111111111", "lab-cd-1", "item"));
                assertEquals(6, east.scanEveryRegion().size(), "each record once");
            } finally {
                factory.shutdownAll();
            }
        }
    }

    /** It is one record: a write or a deletion in its Region leaves no older copy to be found or to come back. */
    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void anEarlierCustomRegionRecordIsReplacedAndDeletedOnce(String mode) {
        storeEarlier(mode, WriteProfile.DEFAULT, Map.of("lab-cd-1/put", "old", "lab-cd-1/batch", "old",
                "lab-cd-1/atomic", "old", "lab-cd-1/deleted", "old", "lab-cd-1/durably", "old",
                "lab-cd-1/matched", "match", "lab-cd-1/taken", "old", "lab-cd-1/kept", "old"));
        StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            RegionScopedStorage<String> custom = store(factory, "lab-cd-1");
            custom.put("put", "new");
            custom.apply(StorageBatch.of(Map.of("batch", "new"), Set.of("taken")));
            custom.putAllAtomically(Map.of("atomic", "new"));
            custom.delete("deleted");
            custom.deleteDurably("durably");
            StorageOperations.deleteMatchingAtomically(custom, "match"::equals);
            assertEquals(Set.of("put", "batch", "atomic", "kept"), custom.keys());
            assertEquals(Set.of("lab-cd-1/kept"), store(factory, "us-east-1").keys());
        } finally {
            factory.shutdownAll();
        }
        StorageFactory restarted = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            RegionScopedStorage<String> custom = store(restarted, "lab-cd-1");
            assertEquals(Set.of("put", "batch", "atomic", "kept"), custom.keys());
            for (String key : List.of("put", "batch", "atomic")) {
                assertEquals(Optional.of("new"), custom.get(key));
            }
            custom.clear();
            assertEquals(Set.of(), custom.keys());
            assertEquals(Set.of(), store(restarted, "us-east-1").keys());
        } finally {
            restarted.shutdownAll();
        }
    }

    /** A deployment whose default Region is a custom label finds what it stored there, under its own keys. */
    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void aCustomDefaultRegionKeepsItsRecords(String mode) {
        storeEarlier(mode, WriteProfile.DEFAULT, Map.of("lab-cd-1/item", "scoped", "item", "shadowed",
                "older", "regionless", "lab-cd-2/item", "other-custom"));
        StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            RegionScopedStorage<String> home = view(factory, "lab-cd-1", "lab-cd-1");
            assertEquals(Optional.of("scoped"), home.get("item"));
            assertEquals(Optional.of("regionless"), home.get("older"));
            assertEquals(Set.of("item", "older", "lab-cd-2/item"), home.keys());
            assertEquals(Optional.of("other-custom"), view(factory, "lab-cd-2", "lab-cd-1").get("item"));
        } finally {
            factory.shutdownAll();
        }
    }

    /** The imported records stay where the import put them, so a later change of the default Region hides none. */
    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void aLaterDefaultRegionStillFindsTheCustomRegionsRecords(String mode) {
        storeEarlier(mode, WriteProfile.DEFAULT, Map.of("lab-cd-1/item", "custom", "lab-cd-1/other", "second"));
        StorageFactory first = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            assertEquals(Optional.of("custom"), store(first, "lab-cd-1").get("item"));
        } finally {
            first.shutdownAll();
        }
        StorageFactory second = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            RegionScopedStorage<String> custom = view(second, "lab-cd-1", "eu-west-1");
            assertEquals(Set.of("item", "other"), custom.keys());
            custom.delete("item");
            assertEquals(Set.of("other"), custom.keys());
            assertEquals(Set.of("other"), view(second, "lab-cd-1", "lab-cd-1").keys());
        } finally {
            second.shutdownAll();
        }
    }

    /** Writes {@code records} as the version before this layout did: under {@code <region>/<key>} in the plain store. */
    private void storeEarlier(String mode, WriteProfile profile, Map<String, String> records) {
        StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            AccountAwareStorageBackend<String> stored = factory.create("appconfig", FILE, TYPE, profile);
            records.forEach(stored::put);
            stored.putForAccount("111111111111", "lab-cd-1/item", "other");
        } finally {
            factory.shutdownAll();
        }
    }

    private static RegionScopedStorage<String> view(StorageFactory factory, String region, WriteProfile profile) {
        return new RegionScopedStorage<>(factory, RegionalStores.resolver(region), "appconfig", FILE, TYPE, profile);
    }

    private static RegionScopedStorage<String> view(StorageFactory factory, String region, String defaultRegion) {
        return new RegionScopedStorage<>(factory, RegionalStores.resolver(region, defaultRegion), "appconfig", FILE, TYPE);
    }

    private static RegionScopedStorage<String> store(StorageFactory factory, String region) {
        return RegionalStores.store(factory, region, FILE);
    }
}
