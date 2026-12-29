package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.HybridStorage;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.WalStorage;
import io.floci.aws.services.amazonmq.model.ConfigurationState;
import io.floci.aws.services.amazonmq.model.ConfigurationState.Configuration;
import io.floci.aws.services.amazonmq.model.ConfigurationState.Scope;
import io.floci.aws.services.amazonmq.model.MqConfiguration;
import io.floci.aws.services.amazonmq.model.MqConfiguration.Revision;
import io.floci.aws.services.amazonmq.model.MqEngine;
import io.floci.core.storage.StorageJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmazonMqConfigurationStorageTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111122223333";
    private static final TypeReference<Map<String, JsonNode>> TYPE = new TypeReference<>() {};
    private static final String SIXTY = encoded("heartbeat = 60\n");
    private static final String TWICE = encoded("heartbeat = 120\n");

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void aRestartKeepsEveryRevisionAndTagAndWhichAreDeleted(String mode) {
        StorageBackend<String, JsonNode> backend = open(mode, TYPE);
        MqConfiguration expected;
        String deleted;
        try {
            AmazonMqConfigurationService service = service(backend, "cn-north-1");
            String id = create(service, "stored").id();
            service.update(id, TWICE, "second");
            expected = service.update(id, SIXTY, null).configuration();
            deleted = create(service, "deleted").id();
            service.delete(deleted, held -> false);
            backend.flush();
        } finally {
            shutdown(backend);
        }
        StorageBackend<String, JsonNode> reopened = open(mode, TYPE);
        try {
            AmazonMqConfigurationService service = service(reopened, "cn-north-1");
            assertEquals(expected, service.describe(expected.id()));
            assertEquals(Map.of("owner", "stored"), service.storedTags(expected.arn()));
            assertStatus(409, () -> service.update(deleted, SIXTY, "refused"));
            assertStatus(404, () -> service(reopened, "us-east-1").describe(expected.id()));
        } finally {
            shutdown(reopened);
        }
    }

    /** Floci once kept the configurations of an account and Region in one record, whose first revisions had no data. */
    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void configurationsStoredInOneRecordAreKept(String mode) {
        Instant created = Instant.parse("2026-11-13T10:11:12.123456789Z");
        Instant changed = created.plusSeconds(60);
        String first = "c-" + new UUID(0, 1);
        String second = "c-" + new UUID(0, 2);
        String deleted = "c-" + new UUID(0, 3);
        StorageBackend<String, ConfigurationState> old = open(mode, new TypeReference<>() {});
        try {
            AccountAwareStorageBackend<ConfigurationState> accounts =
                    new AccountAwareStorageBackend<>(old, null, ACCOUNT);
            Scope china = new Scope("aws-cn", ACCOUNT, "cn-north-1");
            accounts.putAllAtomicallyForAccount(ACCOUNT, Map.of(china.key(), new ConfigurationState(china,
                    Map.of(first, old(china, first, "orders", created, Map.of("team", "data"), List.of(
                                    new ConfigurationState.Revision(1, created, "", null),
                                    new ConfigurationState.Revision(2, changed, "longer", TWICE),
                                    // Not what RabbitMQ takes, which an update once let pass.
                                    new ConfigurationState.Revision(3, changed, "", encoded("x")))),
                            second, old(china, second, "bills", created, Map.of(), List.of(
                                    new ConfigurationState.Revision(1, created, "", null)))),
                    Map.of(deleted, changed))));
            Scope home = new Scope("aws", OTHER_ACCOUNT, "us-east-1");
            accounts.putAllAtomicallyForAccount(OTHER_ACCOUNT, Map.of(home.key(), new ConfigurationState(home,
                    Map.of(first, old(home, first, "theirs", created, Map.of("team", "ops"), List.of(
                            new ConfigurationState.Revision(1, created, "", null)))), Map.of())));
            old.flush();
        } finally {
            shutdown(old);
        }
        for (int start = 0; start < 2; start++) {
            StorageBackend<String, JsonNode> reopened = open(mode, TYPE);
            try {
                AmazonMqConfigurationService service = service(reopened, "cn-north-1");
                String arn = "arn:aws-cn:mq:cn-north-1:" + ACCOUNT + ":configuration:";
                assertEquals(new MqConfiguration(first, arn + first, "orders", MqEngine.RABBITMQ, "3.13", "simple",
                        created, Map.of("team", "data"), List.of(
                                AmazonMqConfigurationService.firstRevision("orders", MqEngine.RABBITMQ, "3.13", created),
                                new Revision(2, changed, "longer", TWICE),
                                new Revision(3, changed, null, encoded("x"))), false), service.describe(first));
                assertEquals(List.of(first, second), service.list(5, null).items().stream()
                        .map(MqConfiguration::id).toList());
                assertEquals(Map.of("team", "data"), service.storedTags(arn + first));
                assertEquals(Map.of("team", "ops"),
                        service.storedTags("arn:aws:mq:us-east-1:" + OTHER_ACCOUNT + ":configuration:" + first));
                assertStatus(404, () -> service.describe(deleted));
                assertStatus(409, () -> service.update(deleted, SIXTY, null));
                assertEquals(Map.of(), service.storedTags(arn + deleted));
                assertEquals(4, reopened.keys().size());
                reopened.flush();
            } finally {
                shutdown(reopened);
            }
        }
    }

    /** A record in the old form that can't be read keeps only its own account and Region from their configurations. */
    @Test
    void anOldRecordThatCannotBeReadStaysAndStopsNobodyElse() {
        StorageBackend<String, JsonNode> backend = open("persistent", TYPE);
        AccountAwareStorageBackend<JsonNode> accounts = new AccountAwareStorageBackend<>(backend, null, ACCOUNT);
        Instant created = Instant.parse("2026-11-13T10:11:12Z");
        String id = "c-" + new UUID(0, 1);
        Scope china = new Scope("aws-cn", ACCOUNT, "cn-north-1");
        accounts.putAllAtomicallyForAccount(ACCOUNT, Map.of(china.key(), record(china, id, created)));
        Scope home = new Scope("aws", OTHER_ACCOUNT, "us-east-1");
        accounts.putAllAtomicallyForAccount(OTHER_ACCOUNT, Map.of(home.key(), record(home, id, created)));
        JsonNode damaged = StorageJson.mapper().createObjectNode().put("scope", "damaged");
        accounts.putAllAtomicallyForAccount(ACCOUNT, Map.of("aws/us-east-1", damaged));

        for (int start = 0; start < 2; start++) {
            assertEquals(id, service(backend, "cn-north-1").describe(id).id());
            AmazonMqConfigurationService service = service(backend, "us-east-1");
            String theirs = "arn:aws:mq:us-east-1:" + OTHER_ACCOUNT + ":configuration:" + id;
            assertEquals(Map.of("team", "ops"), service.storedTags(theirs));
            assertEquals(1, service.getResources().size());

            String own = theirs.replace(OTHER_ACCOUNT, ACCOUNT);
            for (Executable asked : List.<Executable>of(() -> service.describe(id), () -> service.list(5, null),
                    () -> create(service, "new"), () -> service.storedTags(own))) {
                assertTrue(assertThrows(IllegalStateException.class, asked).getMessage().contains("aws/us-east-1"));
            }
            assertEquals(damaged, accounts.getForAccount(ACCOUNT, "aws/us-east-1").orElseThrow());
        }
    }

    @Test
    void aConfigurationIsReadPastTheMembersOfALaterVersion() {
        StorageBackend<String, JsonNode> backend = open("persistent", TYPE);
        String id = create(service(backend, "us-east-1"), "stored").id();
        MqConfiguration expected = service(backend, "us-east-1").describe(id);
        AccountAwareStorageBackend<JsonNode> accounts = new AccountAwareStorageBackend<>(backend, null, ACCOUNT);
        String key = AmazonMqConfigurationStore.key("us-east-1", id);
        ObjectNode later = ((ObjectNode) accounts.get(key).orElseThrow()).put("since", "later");
        ((ObjectNode) later.path("revisions").get(0)).putObject("author").put("name", "x");
        accounts.put(key, later);

        assertEquals(expected, service(backend, "us-east-1").describe(id));
    }

    private static JsonNode record(Scope scope, String id, Instant created) {
        return StorageJson.mapper().valueToTree(new ConfigurationState(scope, Map.of(id, old(scope, id, "orders",
                created, Map.of("team", "ops"), List.of(new ConfigurationState.Revision(1, created, "", null)))),
                Map.of()));
    }

    @Test
    void anUpdateThatCannotBeWrittenLeavesTheConfigurationInMemoryAndOnDisk() throws Exception {
        StorageBackend<String, JsonNode> backend = open("persistent", TYPE);
        AmazonMqConfigurationService service = service(backend, "us-east-1");
        String id = create(service, "persistent").id();
        MqConfiguration before = service.update(id, SIXTY, "accepted").configuration();
        Path path = directory.resolve("state.json");
        Path retained = directory.resolve("retained.json");
        byte[] committed = Files.readAllBytes(path);
        Files.move(path, retained);
        Files.createDirectory(path);
        try {
            assertThrows(RuntimeException.class, () -> service.update(id, TWICE, "must-not-publish"));
            assertEquals(before, service.describe(id));
            assertArrayEquals(committed, Files.readAllBytes(retained));
        } finally {
            Files.delete(path);
            Files.move(retained, path);
        }
        assertEquals(before, service(open("persistent", TYPE), "us-east-1").describe(id));
    }

    @Test
    void aDeleteTheJournalDoesNotTakeLeavesTheConfiguration() throws Exception {
        StorageBackend<String, JsonNode> backend = open("wal", TYPE);
        AmazonMqConfigurationService service = service(backend, "us-east-1");
        String id = create(service, "wal").id();
        MqConfiguration before = service.update(id, SIXTY, "accepted").configuration();
        Path journal = directory.resolve("state.wal");
        Path retained = directory.resolve("retained.wal");
        byte[] committed = Files.readAllBytes(journal);
        Files.move(journal, retained);
        Files.createDirectory(journal);
        try {
            assertThrows(RuntimeException.class, () -> service.delete(id, held -> false));
            assertEquals(before, service.describe(id));
            assertArrayEquals(committed, Files.readAllBytes(retained));
        } finally {
            Files.delete(journal);
            Files.move(retained, journal);
            shutdown(backend);
        }
        StorageBackend<String, JsonNode> reopened = open("wal", TYPE);
        try {
            assertEquals(before, service(reopened, "us-east-1").describe(id));
        } finally {
            shutdown(reopened);
        }
    }

    private <V> StorageBackend<String, V> open(String mode, TypeReference<Map<String, V>> type) {
        Path path = directory.resolve("state.json");
        StorageBackend<String, V> backend = switch (mode) {
            case "persistent" -> new PersistentStorage<>(path, type);
            case "hybrid" -> new HybridStorage<>(path, type, 3_600_000);
            case "wal" -> new WalStorage<>(path, directory.resolve("state.wal"), type, 3_600_000);
            default -> throw new IllegalArgumentException(mode);
        };
        backend.load();
        return backend;
    }

    private static AmazonMqConfigurationService service(StorageBackend<String, JsonNode> backend, String region) {
        return new AmazonMqConfigurationService(
                new AmazonMqConfigurationStore(new AccountAwareStorageBackend<>(backend, null, ACCOUNT)),
                new RegionResolver(region, ACCOUNT), Clock.systemUTC(), () -> "c-" + UUID.randomUUID());
    }

    private static MqConfiguration create(AmazonMqConfigurationService service, String name) {
        return service.create(name, "RABBITMQ", "3.13", null, Map.of("owner", name), arn -> { });
    }

    private static Configuration old(Scope scope, String id, String name, Instant created, Map<String, String> tags,
                                     List<ConfigurationState.Revision> revisions) {
        return new Configuration(id, "arn:" + scope.partition() + ":mq:" + scope.region() + ":" + scope.accountId()
                + ":configuration:" + id, name, "RABBITMQ", "3.13", "SIMPLE", created, tags, revisions);
    }

    private static String encoded(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertStatus(int status, Runnable call) {
        assertEquals(status, assertThrows(AwsException.class, call::run).getHttpStatus());
    }

    private static void shutdown(StorageBackend<String, ?> backend) {
        if (backend instanceof WalStorage<String, ?> wal) {
            wal.shutdown();
        } else if (backend instanceof HybridStorage<String, ?> hybrid) {
            hybrid.shutdown();
        }
    }
}
