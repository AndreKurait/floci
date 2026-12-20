package io.floci.aws.services.glue;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.HybridStorage;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WalStorage;
import io.floci.aws.services.glue.model.CustomEntityType;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.testing.ParallelLocks;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.glue.GlueCustomEntityFixtures.json;
import static io.floci.aws.services.glue.GlueCustomEntityFixtures.named;
import static io.floci.aws.services.glue.GlueCustomEntityFixtures.pattern;
import static io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingFixtures.usingStorage;
import static org.junit.jupiter.api.Assertions.*;

@ResourceLock(ParallelLocks.CONFIG_MAPPING)
class GlueCustomEntityPersistenceTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "111111111111";
    private static final String TARGET = "arn:aws:glue:us-east-1:111111111111:customEntityType/target";

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void definitionsTagsAndDeletesSurviveCloseAndReload(String mode) {
        try (Stores stores = open(mode)) {
            stores.entities.create(json("""
                    {"Name":"target","RegexString":"[A-Z]+","ContextWords":["invoice","case"],"Tags":{"group":"kept"}}
                    """), REGION);
        }
        try (Stores stores = open(mode)) {
            assertEquals(Map.of("Name", "target", "RegexString", "[A-Z]+", "ContextWords", List.of("invoice", "case")),
                    stores.entities.get(named("target"), REGION));
            assertEquals(Map.of("group", "kept"), stores.tagging.storedTags(ACCOUNT, REGION, TARGET));
            assertEquals(1, ((List<?>) stores.entities.list(json("""
                    {"Tags":{"group":"kept"}}
                    """), REGION).get("CustomEntityTypes")).size());
            stores.entities.delete(named("target"), REGION);
        }
        try (Stores stores = open(mode)) {
            assertMissing(stores.entities);
            assertTrue(stores.tagging.storedTags(ACCOUNT, REGION, TARGET).isEmpty());
            stores.entities.create(pattern("target", "replacement"), REGION);
        }
        try (Stores stores = open(mode)) {
            assertEquals(Map.of("Name", "target", "RegexString", "replacement"), stores.entities.get(named("target"), REGION));
            assertTrue(stores.entities.getTags(TARGET, REGION).isEmpty());
        }
    }

    @Test
    void memoryTaggingOverrideClearsTagsButKeepsPersistentDefinition() {
        Map<String, String> modes = Map.of(
                "floci.storage.mode", "persistent",
                "floci.storage.services.tagging.mode", "memory");
        try (Stores stores = open(modes)) {
            stores.entities.create(json("""
                    {"Name":"target","RegexString":"invoice","Tags":{"group":"billing"}}
                    """), REGION);
            assertEquals(Map.of("group", "billing"), stores.entities.getTags(TARGET, REGION));
        }
        try (Stores stores = open(modes)) {
            assertEquals("invoice", stores.entities.get(named("target"), REGION).get("RegexString"));
            assertEquals(Map.of(), stores.entities.getTags(TARGET, REGION));
            assertEquals(List.of(), stores.entities.list(json("""
                    {"Tags":{"group":"billing"}}
                    """), REGION).get("CustomEntityTypes"));
        }
    }

    @Test
    void recreatingMemoryDefinitionReplacesTagsFromPersistentTagStore() {
        Map<String, String> modes = Map.of(
                "floci.storage.mode", "memory",
                "floci.storage.services.tagging.mode", "persistent");
        try (Stores stores = open(modes)) {
            stores.entities.create(json("""
                    {"Name":"target","RegexString":"invoice","Tags":{"group":"billing"}}
                    """), REGION);
        }
        try (Stores stores = open(modes)) {
            assertMissing(stores.entities);
            assertEquals(Map.of("group", "billing"), stores.tagging.storedTags(ACCOUNT, REGION, TARGET));
            stores.entities.create(pattern("target", "replacement"), REGION);
            assertEquals(Map.of(), stores.entities.getTags(TARGET, REGION));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "custom_entity_types.json, false", "custom_entity_types.json, true",
            "tagging-resource-mappings.json, false", "tagging-resource-mappings.json, true"
    })
    void refusedCreateOrDeletePreservesDefinitionsAndTags(String file, boolean deleting) throws IOException {
        try (Stores stores = open("persistent")) {
            stores.entities.create(pattern("sibling", "preserved"), REGION);
            if (deleting) {
                stores.entities.create(json("""
                        {"Name":"target","RegexString":"old","Tags":{"group":"old"}}
                        """), REGION);
            }
            Path blocked = Files.createDirectory(directory.resolve(file + ".tmp"));
            try {
                if (deleting) {
                    assertThrows(UncheckedIOException.class, () -> stores.entities.delete(named("target"), REGION));
                } else {
                    assertThrows(UncheckedIOException.class, () -> stores.entities.create(json("""
                            {"Name":"target","RegexString":"new","Tags":{"group":"new"}}
                            """), REGION));
                }
                assertPriorState(stores, deleting);
            } finally {
                Files.delete(blocked);
            }
            // Read the disk state before the original service flushes on shutdown. The original still owns the
            // data directory, so the reload opens a copy of its files in a directory of its own.
            try (Stores reloaded = open(Map.of("floci.storage.mode", "persistent"), copyOfTheDataFiles())) {
                assertPriorState(reloaded, deleting);
            }
        }
    }

    /** The store files in the data directory as they are on disk now, copied to a directory no factory owns. */
    private Path copyOfTheDataFiles() throws IOException {
        Path copy = Files.createDirectory(directory.resolve("on-disk"));
        try (Stream<Path> files = Files.list(directory)) {
            for (Path file : files.filter(Files::isRegularFile)
                    .filter(file -> file.getFileName().toString().endsWith(".json")).toList()) {
                Files.copy(file, copy.resolve(file.getFileName()));
            }
        }
        return copy;
    }

    private static void assertPriorState(Stores stores, boolean deleting) {
        assertEquals("preserved", stores.entities.get(named("sibling"), REGION).get("RegexString"));
        if (deleting) {
            assertEquals("old", stores.entities.get(named("target"), REGION).get("RegexString"));
            assertEquals(Map.of("group", "old"), stores.tagging.storedTags(ACCOUNT, REGION, TARGET));
        } else {
            assertMissing(stores.entities);
            assertTrue(stores.tagging.storedTags(ACCOUNT, REGION, TARGET).isEmpty());
        }
    }

    private static void assertMissing(GlueCustomEntityService entities) {
        assertEquals("EntityNotFoundException", assertThrows(AwsException.class,
                () -> entities.get(named("target"), REGION)).getErrorCode());
    }

    private Stores open(String mode) {
        return open(Map.of("floci.storage.mode", mode));
    }

    private Stores open(Map<String, String> storageModes) {
        return open(storageModes, directory);
    }

    private Stores open(Map<String, String> storageModes, Path dataDirectory) {
        Map<String, String> settings = new HashMap<>(storageModes);
        settings.put("floci.default-account-id", ACCOUNT);
        settings.put("floci.storage.persistent-path", dataDirectory.toString());
        EmulatorConfig config = new SmallRyeConfigBuilder()
                .withSources(new PropertiesConfigSource(settings, "storage test", 300))
                .withMapping(EmulatorConfig.class)
                .build().getConfigMapping(EmulatorConfig.class);
        ServiceConfigAccess services = new ServiceConfigAccess(new ResolvedServiceCatalog(config), config);
        StorageFactory storage = new StorageFactory(config, services);
        ResourceGroupsTaggingService tagging = usingStorage(storage);
        GlueCustomEntityService entities = new GlueCustomEntityService(storage, new RegionResolver(REGION, ACCOUNT),
                JacksonConfig.jsonMapper(), tagging);
        return new Stores(storage, entities, tagging);
    }

    private record Stores(StorageFactory storage, GlueCustomEntityService entities,
                          ResourceGroupsTaggingService tagging) implements AutoCloseable {
        @Override
        public void close() {
            storage.shutdownAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void directBackendDefinitionsTagsAndDeletesSurviveCloseAndReload(String mode, @TempDir Path directory) {
        Path snapshot = directory.resolve("custom_entity_types.json");
        StorageBackend<String, CustomEntityType> backend = open(mode, snapshot);
        try {
            service(backend).create(json("""
                    {"Name":"saved","RegexString":"[A-Z]+","ContextWords":["invoice","case"],"Tags":{"group":"kept"}}
                    """), REGION);
        } finally {
            close(backend);
        }
        backend = open(mode, snapshot);
        try {
            GlueCustomEntityService service = service(backend);
            assertEquals(Map.of("Name", "saved", "RegexString", "[A-Z]+", "ContextWords", List.of("invoice", "case")),
                    service.get(named("saved"), REGION));
            assertEquals(1, ((List<?>) service.list(json("{\"Tags\":{\"group\":\"kept\"}}"), REGION)
                    .get("CustomEntityTypes")).size());
            service.delete(named("saved"), REGION);
        } finally {
            close(backend);
        }
        backend = open(mode, snapshot);
        try {
            GlueCustomEntityService service = service(backend);
            assertThrows(AwsException.class, () -> service.get(named("saved"), REGION));
            service.create(pattern("saved", "replacement"), REGION);
        } finally {
            close(backend);
        }
        backend = open(mode, snapshot);
        try {
            assertEquals(Map.of("Name", "saved", "RegexString", "replacement"),
                    service(backend).get(named("saved"), REGION));
            assertTrue(((List<?>) service(backend).list(json("{\"Tags\":{\"group\":\"kept\"}}"), REGION)
                    .get("CustomEntityTypes")).isEmpty());
        } finally {
            close(backend);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusedAtomicCreateOrDeletePreservesThePreviouslyCommittedState(boolean delete,
                                                                        @TempDir Path directory) throws IOException {
        Path snapshot = directory.resolve("custom_entity_types.json");
        StorageBackend<String, CustomEntityType> backend = open("persistent", snapshot);
        GlueCustomEntityService service = service(backend);
        service.create(pattern("sibling", "preserved"), REGION);
        if (delete) {
            service.create(pattern("target", "old"), REGION);
        }
        byte[] committed = Files.readAllBytes(snapshot);
        Files.delete(snapshot);
        Files.createDirectory(snapshot);
        Files.writeString(snapshot.resolve("obstacle"), "owned test obstacle");
        try {
            assertThrows(UncheckedIOException.class, () -> {
                if (delete) {
                    service.delete(named("target"), REGION);
                } else {
                    service.create(pattern("target", "new"), REGION);
                }
            });
            assertEquals("preserved", service.get(named("sibling"), REGION).get("RegexString"));
            if (delete) {
                assertEquals("old", service.get(named("target"), REGION).get("RegexString"));
            } else {
                assertThrows(AwsException.class, () -> service.get(named("target"), REGION));
            }
        } finally {
            Files.delete(snapshot.resolve("obstacle"));
            Files.delete(snapshot);
            Files.write(snapshot, committed);
        }
        StorageBackend<String, CustomEntityType> reloaded = open("persistent", snapshot);
        try {
            if (delete) {
                assertEquals("old", service(reloaded).get(named("target"), REGION).get("RegexString"));
            } else {
                assertThrows(AwsException.class, () -> service(reloaded).get(named("target"), REGION));
            }
            assertArrayEquals(committed, Files.readAllBytes(snapshot));
        } finally {
            close(reloaded);
        }
    }

    private static GlueCustomEntityService service(StorageBackend<String, CustomEntityType> backend) {
        return new GlueCustomEntityService(new AccountAwareStorageBackend<>(backend, null, ACCOUNT),
                new RegionResolver(REGION, ACCOUNT), JacksonConfig.jsonMapper());
    }

    private static StorageBackend<String, CustomEntityType> open(String mode, Path snapshot) {
        TypeReference<Map<String, CustomEntityType>> type = new TypeReference<>() {};
        StorageBackend<String, CustomEntityType> backend = switch (mode) {
            case "persistent" -> new PersistentStorage<>(snapshot, type);
            case "hybrid" -> new HybridStorage<>(snapshot, type, 60_000);
            case "wal" -> new WalStorage<>(snapshot, snapshot.resolveSibling("custom_entity_types.wal"), type, 60_000);
            default -> throw new IllegalArgumentException(mode);
        };
        backend.load();
        return backend;
    }

    private static void close(StorageBackend<String, CustomEntityType> backend) {
        if (backend instanceof HybridStorage<?, ?> hybrid) {
            hybrid.shutdown();
        } else if (backend instanceof WalStorage<?, ?> wal) {
            wal.shutdown();
        } else {
            backend.flush();
        }
    }
}
