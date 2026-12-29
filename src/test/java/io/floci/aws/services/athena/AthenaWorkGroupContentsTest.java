package io.floci.aws.services.athena;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.HybridStorage;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.WalStorage;
import io.floci.aws.services.athena.model.CreateWorkGroupRequest;
import io.floci.aws.services.athena.model.NamedQuery;
import io.floci.aws.services.athena.model.PreparedStatement;
import io.floci.aws.services.athena.model.UpdateWorkGroupRequest;
import io.floci.aws.services.athena.model.WorkGroup;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/** The named queries and prepared statements a workgroup holds, which change and go with it. */
class AthenaWorkGroupContentsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String EARLIER = """
            {"000000000000/us-east-1:earlier": {"Name": "earlier", "State": "ENABLED", "PreparedStatements": {
                "saved": {"StatementName": "saved", "QueryStatement": "select ?", "WorkGroupName": "earlier",
                    "Description": "kept", "LastModifiedTime": 1700000000.5},
                "gone": {"StatementName": "gone", "QueryStatement": "select 1", "WorkGroupName": "earlier",
                    "LastModifiedTime": 1700000000.5}}},
             "111111111111/eu-west-1:theirs": {"Name": "theirs", "PreparedStatements": {
                "saved": {"StatementName": "saved", "QueryStatement": "select 2", "WorkGroupName": "theirs"}}},
             "000000000000/us-east-1:empty": {"Name": "empty", "PreparedStatements": null}}""";

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"prepared", "named", "both"})
    void aWorkgroupThatHoldsAnythingIsDeletedOnlyRecursively(String contents) {
        Fixture f = new Fixture();
        f.createGroup("combined");
        if (!"named".equals(contents)) {
            f.create("combined", "saved", "select ?");
        }
        String id = "prepared".equals(contents) ? null : f.named.createNamedQuery(REGION, "saved", "db", "select 1",
                null, "combined", "retry-token");

        assertEquals("InvalidRequestException", refused(() -> f.handle("DeleteWorkGroup",
                "{'WorkGroup':'combined'}")).getErrorCode());

        assertNotNull(f.athena.getWorkGroup("combined", REGION));
        if (!"named".equals(contents)) {
            assertEquals("select ?", f.statements.get(REGION, "combined", "saved").queryStatement());
        }
        if (id != null) {
            assertEquals(id, f.named.getNamedQuery(REGION, id).namedQueryId());
        }

        f.handle("DeleteWorkGroup", "{'WorkGroup':'combined','RecursiveDeleteOption':true}");
        refused(() -> f.athena.getWorkGroup("combined", REGION));
        f.createGroup("combined");
        assertFalse(f.statements.anyIn(REGION, "combined"));
        if (id != null) {
            refused(() -> f.named.getNamedQuery(REGION, id));
            assertNotEquals(id, f.named.createNamedQuery(REGION, "saved", "db", "select 1", null, "combined",
                    "retry-token"));
        }
    }

    @Test
    void anUpdateReplacesOnlyTheNamedStatementAndADeletionFreesAPlace() {
        Fixture f = new Fixture();
        f.statements.create(REGION, "primary", "first", "select ?", "original");
        f.statements.create(REGION, "primary", "second", "select 2", null);
        f.statements.update(REGION, "primary", "first", "select 3", null);
        assertEquals("original", f.statements.get(REGION, "primary", "first").description());
        f.statements.update(REGION, "primary", "first", "select 3", "replaced");
        assertEquals("replaced", f.statements.get(REGION, "primary", "first").description());
        assertEquals("select 2", f.statements.get(REGION, "primary", "second").queryStatement());
        assertFalse(f.athena.getWorkGroup("primary", REGION).containsKey("PreparedStatements"));

        for (int i = 2; i < AthenaPreparedStatements.MAX_PER_WORKGROUP; i++) {
            f.create("primary", "statement" + i, "q");
        }
        refused(() -> f.create("primary", "overflow", "q"));
        f.statements.delete(REGION, "primary", "first");
        f.create("primary", "overflow", "q");
        for (Runnable missing : List.<Runnable>of(() -> f.statements.get(REGION, "primary", "first"),
                () -> f.statements.update(REGION, "primary", "first", "select 1", null),
                () -> f.statements.delete(REGION, "primary", "first"))) {
            assertEquals("ResourceNotFoundException", refused(missing).getErrorCode());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a", "1a", "bad-name", "bad name", "aa/other", "a.b", "\u00e9a"})
    void aNameOutsideThePatternIsRefusedBeforeAnythingIsStored(String name) {
        Fixture f = new Fixture();
        refused(() -> f.handle("CreatePreparedStatement", statement(name, "select 1", null)));
        assertFalse(f.statements.anyIn(REGION, "primary"));
    }

    @Test
    void lengthsAreCountedInCodePoints() {
        Fixture f = new Fixture();
        String name = "a".repeat(256);
        String query = "\ud83d\ude00".repeat(262144);
        String description = "\ud83d\ude00".repeat(1024);
        f.handle("CreatePreparedStatement", statement(name, query, description));
        PreparedStatement stored = f.statements.get(REGION, "primary", name);
        assertEquals(query, stored.queryStatement());
        for (String invalid : List.of(statement(name + "a", "q", null), statement(name, query + "a", null),
                statement(name, "q", description + "a"), statement(name, "", null), statement(name, "q", ""),
                statement(name, "q", null).replace("primary", "bad group"))) {
            refused(() -> f.handle("UpdatePreparedStatement", invalid));
        }
        assertEquals(stored, f.statements.get(REGION, "primary", name));
    }

    @Test
    void aBatchTakes256NamesAndRefusesOneMoreOrABadOne() {
        Fixture f = new Fixture();
        f.create("primary", "saved", "original");
        List<String> names = new ArrayList<>(List.of("saved"));
        for (int i = 0; i < 255; i++) {
            names.add("missing" + i);
        }
        Map<?, ?> batch = (Map<?, ?>) f.handle("BatchGetPreparedStatement", batch(names));
        assertEquals(List.of(f.statements.get(REGION, "primary", "saved")), batch.get("PreparedStatements"));
        assertEquals(names.subList(1, 256), ((List<?>) batch.get("UnprocessedPreparedStatementNames")).stream()
                .map(entry -> ((Map<?, ?>) entry).get("StatementName")).toList());
        names.add("overflow");
        AwsException refused = refused(() -> f.handle("BatchGetPreparedStatement", batch(names)));
        assertEquals("InvalidRequestException", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("256"));
        refused(() -> f.handle("BatchGetPreparedStatement", batch(List.of("saved", "!"))));
    }

    @Test
    void aWriteTheStoreRefusesLeavesWhatWasThere() {
        Fixture f = new Fixture();
        f.createGroup("group");
        f.create("group", "saved", "original");
        PreparedStatement before = f.statements.get(REGION, "group", "saved");
        f.stored.failing = true;
        for (Runnable write : List.<Runnable>of(() -> f.create("group", "newone", "q"),
                () -> f.statements.update(REGION, "group", "saved", "changed", null),
                () -> f.statements.delete(REGION, "group", "saved"))) {
            assertThrows(IllegalStateException.class, write::run);
            assertEquals(before, f.statements.get(REGION, "group", "saved"));
        }
        f.stored.failing = false;
        f.groups.failing = true;
        assertThrows(IllegalStateException.class, () -> f.athena.removeWorkGroup("group", REGION, true));
        assertEquals(before, f.statements.get(REGION, "group", "saved"));
        f.groups.failing = false;
        f.athena.removeWorkGroup("group", REGION, true);
        assertFalse(f.statements.anyIn(REGION, "group"));
    }

    @Test
    void aDeletionThatBreaksOffLeavesNothingToANewWorkgroup() {
        Fixture f = new Fixture();
        f.createGroup("group");
        f.create("group", "saved", "select ?");
        String id = f.named.createNamedQuery(REGION, "saved", "db", "select 1", null, "group", "token");
        String deletion = "{'WorkGroup':'group','RecursiveDeleteOption':true}";
        f.queries.failing = true;
        assertThrows(IllegalStateException.class, () -> f.handle("DeleteWorkGroup", deletion));
        assertNotNull(f.athena.getWorkGroup("group", REGION));
        assertEquals(id, f.named.getNamedQuery(REGION, id).namedQueryId());

        f.queries.failing = false;
        f.stored.failing = true;
        assertThrows(IllegalStateException.class, () -> f.handle("DeleteWorkGroup", deletion));
        refused(() -> f.named.getNamedQuery(REGION, id));
        f.stored.failing = false;
        f.createGroup("group");
        assertFalse(f.statements.anyIn(REGION, "group"));
    }

    @Test
    void ofSeveralCreatesOfOneNameOneSucceedsAndNoOtherWriteIsLost() throws Exception {
        Fixture f = new Fixture();
        f.createGroup("group");
        AtomicInteger winners = new AtomicInteger();
        try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
            List<Future<?>> writes = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                int value = i;
                writes.add(executor.submit(() -> {
                    try {
                        f.create("group", "duplicate", "value" + value);
                        winners.incrementAndGet();
                    } catch (AwsException expected) {
                        assertEquals("InvalidRequestException", expected.getErrorCode());
                    }
                    f.create("group", "independent" + value, "q");
                    f.athena.changeInWorkGroup(REGION, "group", () -> f.statements.update(REGION, "group",
                            "independent" + value, "updated" + value, null));
                }));
            }
            for (Future<?> write : writes) {
                write.get(10, TimeUnit.SECONDS);
            }
        }
        assertEquals(1, winners.get());
        assertNotNull(f.statements.get(REGION, "group", "duplicate"));
        for (int i = 0; i < 24; i++) {
            assertEquals("updated" + i, f.statements.get(REGION, "group", "independent" + i).queryStatement());
        }
    }

    @Test
    void anUpdateAndADeletionOfTheWorkgroupWaitForAStatementBeingWritten() throws Exception {
        Fixture f = new Fixture();
        f.createGroup("group");
        UpdateWorkGroupRequest update = new UpdateWorkGroupRequest();
        update.setWorkGroup("group");
        update.setDescription("updated");
        f.stored.behind(() -> f.create("group", "saved", "q"), () -> f.athena.updateWorkGroup(update, REGION));
        assertEquals("updated", f.athena.getWorkGroup("group", REGION).get("Description"));
        assertEquals("q", f.statements.get(REGION, "group", "saved").queryStatement());

        f.stored.behind(() -> f.create("group", "later", "q"),
                () -> f.athena.removeWorkGroup("group", REGION, true));
        assertFalse(f.statements.anyIn(REGION, "group"));
        refused(() -> f.create("group", "later", "q"));
    }

    @Test
    void aStatementWrittenBehindADeletionIsRefusedAndBringsNothingBack() {
        Fixture f = new Fixture();
        f.createGroup("group");
        f.create("group", "saved", "original");
        ExecutionException refused = assertThrows(ExecutionException.class, () -> f.groups.behind(
                () -> f.athena.removeWorkGroup("group", REGION, true),
                () -> f.create("group", "other", "must not be stored")));
        assertInstanceOf(AwsException.class, refused.getCause());
        refused(() -> f.athena.getWorkGroup("group", REGION));
        f.createGroup("group");
        assertFalse(f.statements.anyIn(REGION, "group"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void theStatementsOfAnOlderFileAreMovedOnce(String mode) throws Exception {
        TypeReference<Map<String, WorkGroup>> groupType = new TypeReference<>() {};
        TypeReference<Map<String, PreparedStatement>> statementType = new TypeReference<>() {};
        Files.writeString(directory.resolve("groups.json"), EARLIER);
        StorageBackend<String, WorkGroup> groups = backend(mode, "groups", groupType);
        StorageBackend<String, PreparedStatement> stored = backend(mode, "statements", statementType);
        groups.load();
        stored.load();
        if ("memory".equals(mode)) {
            MAPPER.readValue(EARLIER, groupType).forEach(groups::put);
        }
        InMemoryStorageFactory storage = storage(groups, stored);
        Fixture f = new Fixture(storage);
        PreparedStatement saved = new PreparedStatement("saved", "select ?", "earlier", "kept",
                Instant.ofEpochMilli(1700000000500L));
        assertEquals(saved, f.statements.get(REGION, "earlier", "saved"));
        assertEquals("select 2", storage.create("athena", "athena-prepared-statements.json", statementType)
                .getForAccount("111111111111", "eu-west-1:theirs:saved").orElseThrow().queryStatement());
        assertFalse(f.statements.anyIn(REGION, "empty"));
        f.statements.delete(REGION, "earlier", "gone");
        f.create("earlier", "later", "select 3");
        stop(groups);
        stop(stored);

        boolean kept = "memory".equals(mode);
        StorageBackend<String, WorkGroup> groupsAgain = kept ? groups : backend(mode, "groups", groupType);
        StorageBackend<String, PreparedStatement> storedAgain = kept ? stored
                : backend(mode, "statements", statementType);
        groupsAgain.load();
        storedAgain.load();
        try {
            Fixture again = new Fixture(storage(groupsAgain, storedAgain));
            assertEquals(saved, again.statements.get(REGION, "earlier", "saved"));
            assertEquals("select 3", again.statements.get(REGION, "earlier", "later").queryStatement());
            assertTrue(again.statements.find(REGION, "earlier", "gone").isEmpty());
            assertEquals("ENABLED", again.athena.getWorkGroup("earlier", REGION).get("State"));
        } finally {
            stop(groupsAgain);
            stop(storedAgain);
        }
    }

    @Test
    void aStatementHereAlreadyWinsOverTheOneOfTheOlderFile() {
        InMemoryStorage<String, WorkGroup> groups = new InMemoryStorage<>();
        MAPPER.readValue(EARLIER, new TypeReference<Map<String, WorkGroup>>() {}).forEach(groups::put);
        InMemoryStorage<String, PreparedStatement> stored = new InMemoryStorage<>();
        PreparedStatement newer = new PreparedStatement("saved", "select 9", "earlier", null, Instant.EPOCH);
        stored.put(ACCOUNT + "/us-east-1:earlier:saved", newer);

        Fixture f = new Fixture(storage(groups, stored));

        assertEquals(newer, f.statements.get(REGION, "earlier", "saved"));
        assertEquals("select 1", f.statements.get(REGION, "earlier", "gone").queryStatement());
    }

    private <V> StorageBackend<String, V> backend(String mode, String name, TypeReference<Map<String, V>> type) {
        Path file = directory.resolve(name + ".json");
        return switch (mode) {
            case "persistent" -> new PersistentStorage<>(file, type);
            case "hybrid" -> new HybridStorage<>(file, type, 60000);
            case "wal" -> new WalStorage<>(file, directory.resolve(name + ".wal"), type, 60000);
            default -> new InMemoryStorage<>();
        };
    }

    private static void stop(StorageBackend<String, ?> backend) {
        if (backend instanceof HybridStorage<String, ?> hybrid) {
            hybrid.shutdown();
        } else if (backend instanceof WalStorage<String, ?> wal) {
            wal.shutdown();
        } else {
            backend.flush();
        }
    }

    private static InMemoryStorageFactory storage(StorageBackend<String, WorkGroup> groups,
                                                  StorageBackend<String, PreparedStatement> stored) {
        return new InMemoryStorageFactory(ACCOUNT).withStore("workgroups.json", groups)
                .withStore("athena-prepared-statements.json", stored);
    }

    private static String statement(String name, String query, String description) {
        return "{'WorkGroup':'primary','StatementName':'" + name + "','QueryStatement':'" + query + "'"
                + (description == null ? "" : ",'Description':'" + description + "'") + "}";
    }

    private static String batch(List<String> names) {
        return "{'WorkGroup':'primary','PreparedStatementNames':['" + String.join("','", names) + "']}";
    }

    private static AwsException refused(Runnable call) {
        return assertThrows(AwsException.class, call::run);
    }

    private static final class Fixture {
        private final ControlledStore<WorkGroup> groups = new ControlledStore<>();
        private final ControlledStore<PreparedStatement> stored = new ControlledStore<>();
        private final ControlledStore<NamedQuery> queries = new ControlledStore<>();
        private final AthenaPreparedStatements statements;
        private final AthenaService athena;
        private final AthenaNamedQueryService named;
        private final AthenaJsonHandler handler;

        private Fixture() {
            this(null);
        }

        private Fixture(InMemoryStorageFactory given) {
            InMemoryStorageFactory storage = given != null ? given
                    : storage(groups, stored).withStore("athena-named-queries.json", queries);
            RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
            statements = new AthenaPreparedStatements(storage, regions, Clock.systemUTC());
            athena = new AthenaService(storage, mock(FlociDuckClient.class), mock(GlueService.class),
                    mock(S3Service.class), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(Vertx.class),
                    mock(GlueViewDdlBuilder.class), regions, mock(AthenaIcebergStatements.class),
                    mock(IamEnforcementFilter.class), statements, mock(IamConditionContextResolver.class));
            named = new AthenaNamedQueryService(storage, athena, regions);
            handler = new AthenaJsonHandler(athena, named, statements, MAPPER,
                    new AthenaBatchQueryService(athena, regions, MAPPER));
        }

        private void createGroup(String name) {
            CreateWorkGroupRequest request = new CreateWorkGroupRequest();
            request.setName(name);
            athena.createWorkGroup(request, REGION);
        }

        private void create(String group, String name, String query) {
            athena.changeInWorkGroup(REGION, group, () -> statements.create(REGION, group, name, query, null));
        }

        private Object handle(String action, String request) {
            try {
                return handler.handle(action, MAPPER.readTree(request.replace('\'', '"')), REGION).getEntity();
            } catch (RuntimeException refused) {
                throw refused;
            } catch (Exception unexpected) {
                throw new AssertionError(unexpected);
            }
        }
    }

    /** Fails its writes, or holds one back. */
    private static final class ControlledStore<V> extends InMemoryStorage<String, V> {
        private volatile boolean failing;
        private volatile CountDownLatch writing;
        private volatile CountDownLatch release;

        /** Runs {@code second} while this store holds back the write of {@code first}, and waits for both. */
        private void behind(Runnable first, Runnable second) throws Exception {
            release = new CountDownLatch(1);
            writing = new CountDownLatch(1);
            try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
                Future<?> one = executor.submit(first);
                assertTrue(writing.await(5, TimeUnit.SECONDS));
                writing = null;
                Future<?> other = executor.submit(second);
                assertThrows(TimeoutException.class, () -> other.get(200, TimeUnit.MILLISECONDS));
                release.countDown();
                one.get(5, TimeUnit.SECONDS);
                other.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }

        @Override
        public void put(String key, V value) {
            beforeWrite();
            super.put(key, value);
        }

        @Override
        public void delete(String key) {
            beforeWrite();
            super.delete(key);
        }

        private void beforeWrite() {
            if (failing) {
                throw new IllegalStateException("The store refuses the write");
            }
            CountDownLatch waited = writing;
            if (waited != null) {
                waited.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
        }
    }
}
