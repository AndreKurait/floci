package io.floci.aws.services.s3tables;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.HybridStorage;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WalStorage;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3tables.model.TableBucket;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.StorageTestBackends;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class S3TablesMetricsPersistenceTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "111111111111";

    @Test
    void aBucketWrittenBeforeMetricsConfigurationStartsDisabled(@TempDir Path directory) throws IOException {
        Path snapshot = directory.resolve("s3tables.json");
        String arn = AwsArnUtils.Arn.of("s3tables", REGION, ACCOUNT, "bucket/metrics-legacy").toString();
        Files.writeString(snapshot, """
                {
                  "%s::metrics-legacy": {
                    "name": "metrics-legacy",
                    "arn": "%s",
                    "ownerAccountId": "%s",
                    "tags": {"owner": "warehouse"}
                  }
                }
                """.formatted(REGION, arn, ACCOUNT));
        StorageBackend<String, TableBucket> backend = open("persistent", snapshot);
        try {
            S3TablesService service = service(backend);
            AwsException missing = assertThrows(AwsException.class,
                    () -> service.getTableBucketMetricsConfiguration(arn, REGION));
            assertEquals("NotFoundException", missing.getErrorCode());
            service.putTableBucketMetricsConfiguration(arn, REGION);
            assertEquals("EntireBucket", service.getTableBucketMetricsConfiguration(arn, REGION).get("id"));
            assertEquals(Map.of("owner", "warehouse"), service.getTableBucket(arn, REGION).getTags());
            service.deleteTableBucketMetricsConfiguration(arn, REGION);
            assertDisabledSnapshot(snapshot, "metrics-legacy", arn);
        } finally {
            StorageTestBackends.close(backend);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void enabledDeletedAndReenabledStateSurvivesReload(String mode, @TempDir Path directory) throws IOException {
        Path snapshot = directory.resolve("s3tables.json");
        StorageBackend<String, TableBucket> backend = open(mode, snapshot);
        String arn;
        try {
            S3TablesService service = service(backend);
            arn = service.createTableBucket("metrics-reload", null, null, Map.of("owner", "kept"), REGION).getArn();
            service.putTableBucketMetricsConfiguration(arn, REGION);
        } finally {
            StorageTestBackends.close(backend);
        }
        for (boolean enabled : new boolean[] {true, false, true}) {
            backend = open(mode, snapshot);
            try {
                S3TablesService service = service(backend);
                if (enabled) {
                    assertEquals("EntireBucket", service.getTableBucketMetricsConfiguration(arn, REGION).get("id"));
                    service.deleteTableBucketMetricsConfiguration(arn, REGION);
                } else {
                    AwsException missing = assertThrows(AwsException.class,
                            () -> service.getTableBucketMetricsConfiguration(arn, REGION));
                    assertEquals("NotFoundException", missing.getErrorCode());
                    service.putTableBucketMetricsConfiguration(arn, REGION);
                }
                assertEquals(Map.of("owner", "kept"), service.getTableBucket(arn, REGION).getTags());
            } finally {
                StorageTestBackends.close(backend);
            }
        }
        assertDisabledSnapshot(snapshot, "metrics-reload", arn);
    }

    private static void assertDisabledSnapshot(Path snapshot, String name, String arn) throws IOException {
        JsonNode stored = StorageJson.mapper().readTree(snapshot.toFile()).path(ACCOUNT + "/" + REGION + "::" + name);
        assertEquals(arn, stored.path("arn").asString());
        assertFalse(stored.has("metricsConfigurationEnabled"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusedDiskWritePreservesThePreviousLiveAndPersistedState(boolean originallyEnabled,
                                                                   @TempDir Path directory) throws IOException {
        Path snapshot = directory.resolve("s3tables.json");
        StorageBackend<String, TableBucket> backend = open("persistent", snapshot);
        S3TablesService service = service(backend);
        String arn = service.createTableBucket("metrics-failed-write", null, null, Map.of(), REGION).getArn();
        if (originallyEnabled) {
            service.putTableBucketMetricsConfiguration(arn, REGION);
        }
        TableBucket original = service.getTableBucket(arn, REGION);
        byte[] committed = Files.readAllBytes(snapshot);
        Path staging = Files.createDirectory(snapshot.resolveSibling("s3tables.json.tmp"));
        try {
            assertThrows(UncheckedIOException.class, () -> {
                if (originallyEnabled) {
                    service.deleteTableBucketMetricsConfiguration(arn, REGION);
                } else {
                    service.putTableBucketMetricsConfiguration(arn, REGION);
                }
            });
            assertSame(original, service.getTableBucket(arn, REGION));
            assertEquals(originallyEnabled, original.isMetricsConfigurationEnabled());
        } finally {
            Files.delete(staging);
        }
        StorageBackend<String, TableBucket> reloaded = open("persistent", snapshot);
        assertEquals(originallyEnabled, service(reloaded).getTableBucket(arn, REGION).isMetricsConfigurationEnabled());
        assertArrayEquals(committed, Files.readAllBytes(snapshot));
    }

    private static S3TablesService service(StorageBackend<String, TableBucket> backend) {
        InMemoryStorageFactory factory = new InMemoryStorageFactory(ACCOUNT).withStore("s3tables.json", backend);
        return new S3TablesService(factory, new RegionResolver(REGION, ACCOUNT), mock(S3Service.class),
                mock(IcebergTableMetadataWriter.class), mock(S3TablesKeys.class));
    }

    private static StorageBackend<String, TableBucket> open(String mode, Path snapshot) {
        TypeReference<Map<String, TableBucket>> type = new TypeReference<>() {};
        StorageBackend<String, TableBucket> backend = StorageTestBackends.create(
                mode, snapshot, snapshot.resolveSibling("s3tables.wal"), type, 60_000);
        backend.load();
        return backend;
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void directBackendEnabledDeletedAndReenabledStateSurvivesReload(String mode, @TempDir Path directory) {
        Path snapshot = directory.resolve("s3tables.json");
        StorageBackend<String, TableBucket> backend = directBackendOpen(mode, snapshot);
        String arn;
        try {
            S3TablesService service = directBackendService(backend);
            arn = service.createTableBucket("metrics-reload", null, null, Map.of("owner", "kept"), REGION).getArn();
            service.putTableBucketMetricsConfiguration(arn, REGION);
        } finally {
            directBackendClose(backend);
        }
        for (boolean enabled : new boolean[] {true, false, true}) {
            backend = directBackendOpen(mode, snapshot);
            try {
                S3TablesService service = directBackendService(backend);
                if (enabled) {
                    assertEquals("EntireBucket", service.getTableBucketMetricsConfiguration(arn, REGION).get("id"));
                    service.deleteTableBucketMetricsConfiguration(arn, REGION);
                } else {
                    assertThrows(AwsException.class, () -> service.getTableBucketMetricsConfiguration(arn, REGION));
                    service.putTableBucketMetricsConfiguration(arn, REGION);
                }
                assertEquals(Map.of("owner", "kept"), service.getTableBucket(arn, REGION).getTags());
            } finally {
                directBackendClose(backend);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void directBackendRefusedDiskWritePreservesThePreviousLiveAndPersistedState(boolean originallyEnabled,
                                                                   @TempDir Path directory) throws IOException {
        Path snapshot = directory.resolve("s3tables.json");
        StorageBackend<String, TableBucket> backend = directBackendOpen("persistent", snapshot);
        S3TablesService service = directBackendService(backend);
        String arn = service.createTableBucket("metrics-failed-write", null, null, Map.of(), REGION).getArn();
        if (originallyEnabled) {
            service.putTableBucketMetricsConfiguration(arn, REGION);
        }
        TableBucket original = service.getTableBucket(arn, REGION);
        byte[] committed = Files.readAllBytes(snapshot);
        Files.delete(snapshot);
        Files.createDirectory(snapshot);
        Files.writeString(snapshot.resolve("block-replacement"), "owned test obstacle");
        try {
            assertThrows(UncheckedIOException.class, () -> {
                if (originallyEnabled) {
                    service.deleteTableBucketMetricsConfiguration(arn, REGION);
                } else {
                    service.putTableBucketMetricsConfiguration(arn, REGION);
                }
            });
            assertSame(original, service.getTableBucket(arn, REGION));
            assertEquals(originallyEnabled, original.isMetricsConfigurationEnabled());
        } finally {
            Files.delete(snapshot.resolve("block-replacement"));
            Files.delete(snapshot);
            Files.write(snapshot, committed);
        }
        StorageBackend<String, TableBucket> reloaded = directBackendOpen("persistent", snapshot);
        assertEquals(originallyEnabled, directBackendService(reloaded).getTableBucket(arn, REGION).isMetricsConfigurationEnabled());
        assertArrayEquals(committed, Files.readAllBytes(snapshot));
    }

    private static S3TablesService directBackendService(StorageBackend<String, TableBucket> backend) {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.<TableBucket>create(anyString(), anyString(), any()))
                .thenReturn(new AccountAwareStorageBackend<>(backend, null, ACCOUNT));
        return new S3TablesService(factory, new RegionResolver(REGION, ACCOUNT),
                mock(S3Service.class), mock(IcebergTableMetadataWriter.class), mock(S3TablesKeys.class));
    }

    private static StorageBackend<String, TableBucket> directBackendOpen(String mode, Path snapshot) {
        TypeReference<Map<String, TableBucket>> type = new TypeReference<>() {};
        StorageBackend<String, TableBucket> backend = switch (mode) {
            case "persistent" -> new PersistentStorage<>(snapshot, type);
            case "hybrid" -> new HybridStorage<>(snapshot, type, 60_000);
            case "wal" -> new WalStorage<>(snapshot, snapshot.resolveSibling("s3tables.wal"), type, 60_000);
            default -> throw new IllegalArgumentException(mode);
        };
        backend.load();
        return backend;
    }

    private static void directBackendClose(StorageBackend<String, TableBucket> backend) {
        if (backend instanceof HybridStorage<?, ?> hybrid) {
            hybrid.shutdown();
        } else if (backend instanceof WalStorage<?, ?> wal) {
            wal.shutdown();
        } else {
            backend.flush();
        }
    }
}
