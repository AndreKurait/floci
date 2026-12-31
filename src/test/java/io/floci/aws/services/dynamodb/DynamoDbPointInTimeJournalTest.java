package io.floci.aws.services.dynamodb;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.DynamoDbServiceConfig.NativeEngine;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import io.floci.aws.testing.RandomText;
import io.floci.core.storage.StorageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Under persistent mode a write to a table with point-in-time recovery adds a record to the history's journal. */
class DynamoDbPointInTimeJournalTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final int WRITES = 500;
    private static final String HISTORY = "dynamodb-point-in-time.json";

    @TempDir
    Path directory;

    @Test
    void aWriteDoesNotWriteTheHistoryAnewAndTheHistorySurvivesARestart() throws IOException {
        StorageFactory factory = factory();
        DynamoDbService service = service(factory);
        service.createTable("Locks", List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S")), 5L, 5L, REGION);
        service.updateContinuousBackups("Locks", true, null, REGION);
        Path history = directory.resolve(HISTORY);
        Path journal = directory.resolve("dynamodb-point-in-time.wal");

        long[] sizes = new long[WRITES + 1];
        for (int write = 1; write <= WRITES; write++) {
            service.putItem("Locks", MAPPER.readTree("{\"id\": {\"S\": \"lock\"}, \"version\": {\"N\": \"" + write + "\"}}"),
                    null, null, null, REGION, null);
            sizes[write] = Files.size(journal);
        }

        assertFalse(Files.exists(history), "only compaction and a shutdown write the history's file");
        long early = sizes[10] - sizes[9];
        long late = sizes[WRITES] - sizes[WRITES - 1];
        assertTrue(early > 0 && late <= early + 16, "a write took " + early + " bytes at first and " + late + " later");
        factory.shutdownAll();
        assertTrue(Files.exists(history));

        assertTrue(entriesOfTheChanges(WRITES) < WRITES);
        StorageFactory reopened = factory();
        assertTrue(service(reopened).describeContinuousBackups("Locks", REGION).table().isPointInTimeRecoveryEnabled());
        reopened.shutdownAll();
    }

    /** As a version declares it that packs no changes, or one that has no mark on the packed ones. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ChangeOfAnEarlierVersion(long sequence, Instant time, String itemKey, JsonNode oldItem) {
    }

    @Test
    void aPackedHistoryIsReadAgainAndNoVersionThatDoesNotKnowItReadsPastIt() throws IOException {
        StorageFactory factory = factory();
        DynamoDbService service = service(factory);
        service.createTable("Locks", List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S")), 5L, 5L, REGION);
        service.updateContinuousBackups("Locks", true, null, REGION);
        for (int write = 0; write < 10; write++) {
            service.putItem("Locks", MAPPER.readTree("{\"id\": {\"S\": \"lock\"}, \"text\": {\"S\": \""
                    + RandomText.of(write, 40_000) + "\"}}"), null, null, null, REGION, null);
        }
        factory.shutdownAll();

        assertTrue(entriesOfTheChanges(10) < 10);
        StorageFactory earlier = factory();
        StorageException refused = assertThrows(StorageException.class, () -> earlier.create("dynamodb", HISTORY,
                new TypeReference<Map<String, ChangeOfAnEarlierVersion>>() {}, WriteProfile.APPEND_HEAVY));
        earlier.shutdownAll();
        assertTrue(refused.getMessage().contains("must-block"), refused::getMessage);

        // Builds without the mark store it under this name.
        Path history = directory.resolve(HISTORY);
        Files.writeString(history, Files.readString(history).replace("\"must-block\"", "\"block\""));
        assertTrue(entriesOfTheChanges(10) < 10);
    }

    /** Checks that the history on disk holds the first {@code changes} changes, and counts its entries. */
    private int entriesOfTheChanges(int changes) {
        StorageFactory reopened = factory();
        PointInTimeStore store = new PointInTimeStore(reopened.create("dynamodb", HISTORY,
                new TypeReference<Map<String, PointInTimeChange>>() {}, WriteProfile.APPEND_HEAVY), ACCOUNT);
        PointInTimeHistory history = store.load().iterator().next();
        List<Long> sequences = new ArrayList<>();
        store.changesFrom(0, history).forEach(change -> sequences.add(change.getSequence()));
        reopened.shutdownAll();
        assertEquals(LongStream.range(0, changes).boxed().toList(), sequences);
        return history.entriesFrom(0).size();
    }

    private static DynamoDbService service(StorageFactory factory) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().dynamodb().backend()).thenReturn("native");
        when(config.storage().services().dynamodb().itemLayout()).thenReturn("single-file");
        when(config.services().dynamodb().nativeEngine()).thenReturn(NativeEngine.V1);
        return new DynamoDbService(factory, new RegionResolver(REGION, ACCOUNT), null, null, null, MAPPER, config);
    }

    private StorageFactory factory() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.storage().persistentPath()).thenReturn(directory.toString());
        when(config.storage().wal().compactionIntervalMs()).thenReturn(600_000L);
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenReturn("persistent");
        when(access.storageFlushInterval(anyString())).thenReturn(600_000L);
        return new StorageFactory(config, access);
    }
}
