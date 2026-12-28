package io.floci.aws.services.dynamodb;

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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    @TempDir
    Path directory;

    @Test
    void aWriteDoesNotWriteTheHistoryAnewAndTheHistorySurvivesARestart() throws IOException {
        StorageFactory factory = factory();
        DynamoDbService service = service(factory);
        service.createTable("Locks", List.of(new KeySchemaElement("id", "HASH")),
                List.of(new AttributeDefinition("id", "S")), 5L, 5L, REGION);
        service.updateContinuousBackups("Locks", true, null, REGION);
        Path history = directory.resolve("dynamodb-point-in-time.json");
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

        StorageFactory reopened = factory();
        assertEquals(WRITES, reopened.create("dynamodb", history.getFileName().toString(),
                new TypeReference<Map<String, PointInTimeChange>>() {}, WriteProfile.APPEND_HEAVY).keys().size());
        assertTrue(service(reopened).describeContinuousBackups("Locks", REGION).table().isPointInTimeRecoveryEnabled());
        reopened.shutdownAll();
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
