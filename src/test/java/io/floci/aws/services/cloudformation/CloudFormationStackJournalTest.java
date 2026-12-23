package io.floci.aws.services.cloudformation;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.UpdateCleanupResult;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.mock;

/** What persistent storage keeps of the stacks: a file an older Floci wrote whole, and the journal beside it. */
class CloudFormationStackJournalTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String FILE = "cloudformation-stacks.json";
    private static final String JOURNAL = "cloudformation-stacks.wal";
    private static final TypeReference<Map<String, Stack>> STACKS = new TypeReference<>() {};
    private static final String THREE_QUEUES = """
            Resources:
              First:
                Type: AWS::SQS::Queue
              Second:
                Type: AWS::SQS::Queue
                DependsOn: First
              Third:
                Type: AWS::SQS::Queue
                DependsOn: Second
            """;

    @TempDir
    Path directory;

    private final List<String> deleted = new CopyOnWriteArrayList<>();
    /** What a kill leaves, copied while the third queue is being made. */
    private volatile Path killed;
    private final CfnResourceDispatcher dispatcher = mock(CfnResourceDispatcher.class, call ->
            switch (call.getMethod().getName()) {
                case "provision" -> {
                    if (killed != null && "Third".equals(call.getArgument(0))) {
                        copy(directory.resolve("live"), killed);
                    }
                    yield created(call.getArgument(0), call.getArgument(1));
                }
                case "delete" -> {
                    deleted.add(call.<StackResource>getArgument(0).getLogicalId());
                    yield null;
                }
                case "completeDeleteCleanup" -> UpdateCleanupResult.notApplicable();
                default -> RETURNS_DEFAULTS.answer(call);
            });

    @Test
    void stacksAnOlderVersionStoredInOneFileAreKeptAndItCanReadTheNewOnes() throws Exception {
        Path live = directory.resolve("live");
        Stack old = new Stack();
        old.setStackName("old");
        old.setStackId("arn:aws:cloudformation:us-east-1:000000000000:stack/old/id");
        old.setRegion(REGION);
        old.setStatus("CREATE_COMPLETE");
        old.getResources().put("First", created("First", "AWS::SQS::Queue"));
        StorageFactory before = factory(live);
        before.create("cloudformation", FILE, STACKS).putForAccount(ACCOUNT, key("old"), old);
        before.shutdownAll();

        StorageFactory now = factory(live);
        CloudFormationService service = start(now);
        assertEquals("CREATE_COMPLETE", service.stackStatus("old", REGION, ACCOUNT));
        create(service, "new");
        service.stop();
        now.shutdownAll();

        StorageFactory after = factory(live);
        AccountAwareStorageBackend<Stack> oneFile = after.create("cloudformation", FILE, STACKS);
        assertEquals(Map.of("First", "CREATE_COMPLETE"), resources(oneFile, "old"));
        assertEquals(Map.of("First", "CREATE_COMPLETE", "Second", "CREATE_COMPLETE", "Third", "CREATE_COMPLETE"),
                resources(oneFile, "new"));
        after.shutdownAll();
    }

    @Test
    void aKillLosesNothingWrittenAndOneInTheMiddleOfAWriteLosesThatWriteOnly() throws Exception {
        killed = directory.resolve("killed");
        StorageFactory live = factory(directory.resolve("live"));
        CloudFormationService service = start(live);
        create(service, "stack");
        service.stop();
        live.shutdownAll();
        Path torn = directory.resolve("torn");
        copy(killed, torn);
        try (FileChannel journal = FileChannel.open(torn.resolve(JOURNAL), StandardOpenOption.WRITE)) {
            journal.truncate(journal.size() - 1);
        }

        assertEquals(Map.of("First", "CREATE_COMPLETE", "Second", "CREATE_COMPLETE", "Third", "CREATE_IN_PROGRESS"),
                stored(killed));
        assertEquals(Map.of("First", "CREATE_COMPLETE", "Second", "CREATE_COMPLETE"), stored(torn));

        StorageFactory next = factory(torn);
        CloudFormationService restarted = start(next);
        await().atMost(10, TimeUnit.SECONDS)
                .until(() -> "ROLLBACK_COMPLETE".equals(restarted.stackStatus("stack", REGION, ACCOUNT)));
        assertEquals(List.of("Second", "First"), deleted);
        restarted.stop();
        next.shutdownAll();
    }

    /** The resources a start on {@code from} would find, read from a copy so that nothing there changes. */
    private Map<String, String> stored(Path from) throws IOException {
        Path copy = Files.createTempDirectory(directory, "read");
        copy(from, copy);
        StorageFactory reader = factory(copy);
        try {
            return resources(reader.create("cloudformation", FILE, STACKS, WriteProfile.APPEND_HEAVY), "stack");
        } finally {
            reader.shutdownAll();
        }
    }

    private static Map<String, String> resources(AccountAwareStorageBackend<Stack> stacks, String name) {
        Map<String, String> statuses = new TreeMap<>();
        stacks.getForAccount(ACCOUNT, key(name)).orElseThrow().resourcesSnapshot()
                .forEach((logicalId, resource) -> statuses.put(logicalId, resource.getStatus()));
        return statuses;
    }

    private static void create(CloudFormationService service, String name) throws Exception {
        service.createChangeSet(name, "create", "CREATE", THREE_QUEUES, null, Map.of(), List.of(), Map.of(), REGION);
        service.executeChangeSet(name, "create", REGION).get(10, TimeUnit.SECONDS);
        assertEquals("CREATE_COMPLETE", service.stackStatus(name, REGION, ACCOUNT));
    }

    private CloudFormationService start(StorageFactory storage) {
        CloudFormationService service = CloudFormationServiceFixture.create(dispatcher, mock(S3Service.class),
                Clock.systemUTC(), storage);
        service.loadPersistedState();
        return service;
    }

    private static StorageFactory factory(Path path) {
        return StorageFactories.open(path, "persistent", ACCOUNT);
    }

    private static void copy(Path from, Path to) throws IOException {
        Files.createDirectories(to);
        try (Stream<Path> files = Files.list(from)) {
            for (Path file : files.toList()) {
                Files.copy(file, to.resolve(file.getFileName()));
            }
        }
        assertTrue(Files.size(to.resolve(JOURNAL)) > 0, "the journal holds what the file does not yet");
    }

    private static String key(String stackName) {
        return REGION + ":" + stackName;
    }

    private static StackResource created(String logicalId, String type) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setPhysicalId(logicalId + "-id");
        resource.setResourceType(type);
        resource.setStatus("CREATE_COMPLETE");
        return resource;
    }
}
