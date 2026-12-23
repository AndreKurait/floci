package io.floci.aws.services.lambda.launcher;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.VolumeRemoval;
import io.floci.aws.services.lambda.LambdaFunctionStore;
import io.floci.aws.services.lambda.launcher.LambdaCodeVolumes.CodeVolume;
import io.floci.aws.services.lambda.model.LambdaFunction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LambdaCodeVolumesTest {

    private static final String IMAGE = "public.ecr.aws/lambda/nodejs:20";
    private static final String ACCOUNT = "111111111111";
    private static final Duration GRACE = Duration.ofMillis(LambdaCodeVolumes.CLEANUP_GRACE_MS);
    /** The number of functions in the deployment this was measured in. */
    private static final int FUNCTIONS = 39;

    @TempDir
    Path tempDir;

    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final LambdaFunctionStore store = mock(LambdaFunctionStore.class);
    private final FakeVolumes docker = FakeVolumes.behind(lifecycleManager);
    private final List<LambdaFunction> functions = new CopyOnWriteArrayList<>();
    private final List<String> filled = new CopyOnWriteArrayList<>();
    private final AtomicLong nanos = new AtomicLong(1);
    /** What a filling does besides being counted. */
    private LambdaCodeVolumes.Filler filling = (volume, fn, image, tree) -> { };
    private LambdaCodeVolumes volumes;

    @BeforeEach
    void setUp() {
        when(store.listAll()).thenAnswer(call -> List.copyOf(functions));
        volumes = startFloci(null);
    }

    // ── one copy ──

    @Test
    void functionsWithTheSameCodeStartedAtOnceMakeOneCopyAndMountTheSameVolume() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        filling = (volume, fn, image, tree) -> awaitLatch(release);
        List<LambdaFunction> sameCode = functionsWithTheSameCode();

        List<Future<CodeVolume>> starts = startAll(sameCode, release);

        Set<CodeVolume> mounted = new HashSet<>();
        for (Future<CodeVolume> start : starts) {
            mounted.add(start.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, filled.size(), "copies of the code");
        assertEquals(1, mounted.size(), "volumes mounted");
        assertEquals(1, docker.labels.size(), "volumes made");
    }

    @Test
    void whenTheOneCopyFailsEachStartFailsWithItsOwnErrorAndTheNextTriesAgain() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        filling = (volume, fn, image, tree) -> {
            awaitLatch(release);
            throw new IllegalStateException("copy failed for " + fn.getFunctionName(),
                    new IOException("no space left on device"));
        };
        List<LambdaFunction> sameCode = functionsWithTheSameCode();

        List<Future<CodeVolume>> starts = startAll(sameCode, release);

        for (int i = 0; i < starts.size(); i++) {
            Future<CodeVolume> start = starts.get(i);
            Throwable failure = assertThrows(ExecutionException.class,
                    () -> start.get(10, TimeUnit.SECONDS)).getCause();
            assertTrue(failure.getMessage().contains(sameCode.get(i).getFunctionName()), failure.getMessage());
            assertTrue(failure.getMessage().contains("no space left on device")
                    || "no space left on device".equals(failure.getCause().getMessage()), failure.toString());
        }
        assertEquals(1, filled.size(), "a failed copy is not repeated once for each waiting start");
        assertTrue(docker.labels.isEmpty(), "the unfinished volume is removed");

        filling = (volume, fn, image, tree) -> { };
        assertNotNull(volumes.reserve(sameCode.getFirst(), IMAGE));
        assertEquals(2, filled.size());
    }

    @Test
    void regionsAndVersionsOfAnAccountShareButAccountsImagesAndCodeDoNot() throws IOException {
        String volume = volumes.reserve(function("orders", ACCOUNT, "sha-1", "code"), IMAGE).name();
        LambdaFunction otherRegion = function("orders-eu", ACCOUNT, "sha-1", "code");
        otherRegion.setFunctionArn("arn:aws:lambda:eu-west-1:" + ACCOUNT + ":function:orders-eu");
        LambdaFunction version = function("orders-version", ACCOUNT, "sha-1", "code");
        version.setVersion("7");

        assertEquals(volume, volumes.reserve(otherRegion, IMAGE).name());
        assertEquals(volume, volumes.reserve(version, IMAGE).name());
        assertEquals(1, filled.size());

        assertNotEquals(volume, volumes.name(function("other-account", "222222222222", "sha-1", "code"), IMAGE));
        assertNotEquals(volume, volumes.name(function("other-code", ACCOUNT, "sha-2", "code 2"), IMAGE));
        assertNotEquals(volume, volumes.name(function("other-image", ACCOUNT, "sha-1", "code"), "nodejs:22"));
    }

    @Test
    void aFunctionWhoseDirectoryIsNotWhatItsHashSaysSharesWithNoOther() throws IOException {
        LambdaFunction right = function("right", ACCOUNT, "sha-1", "code");
        LambdaFunction wrong = function("wrong", ACCOUNT, "sha-1", "code of another package");

        assertNotEquals(volumes.reserve(wrong, IMAGE).name(), volumes.reserve(right, IMAGE).name());
        assertEquals(2, filled.size());
    }

    @Test
    void functionsWithoutAPackageHashDoNotShare() throws IOException {
        LambdaFunction first = function("first", ACCOUNT, null, "code");
        LambdaFunction second = function("second", ACCOUNT, " ", "code");

        assertNotEquals(volumes.name(first, IMAGE), volumes.name(second, IMAGE));
    }

    @Test
    void theNameIsLegalInDockerAndNamesNoFunctionAccountOrHash() throws IOException {
        LambdaFunction fn = function("secret-project", ACCOUNT, "AbC123+/xyz=", "code");

        String name = volumes.name(fn, IMAGE);
        String namespaced = startFloci("ci").name(fn, IMAGE);

        assertTrue(name.matches("floci-aws-code-[0-9a-f]{64}"), name);
        assertTrue(namespaced.matches("floci-aws-ci-code-[0-9a-f]{64}-[0-9a-f]{12}"), namespaced);
        assertNotEquals(namespaced, startFloci("ci-code").name(fn, IMAGE));
    }

    @Test
    void theOnlyLabelAddedNamesTheFillingAndNothingElse() throws IOException {
        CodeVolume volume = volumes.reserve(function("orders", ACCOUNT, "sha-1", "code"), IMAGE);

        assertEquals(Map.of(LambdaCodeVolumes.FILLING_LABEL, volume.filling(), "floci", "true"),
                docker.labels.get(volume.name()));
    }

    // ── only whole copies ──

    @Test
    void aWholeCopyIsUsedAgainAfterARestart() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        CodeVolume before = volumes.reserve(fn, IMAGE);

        assertEquals(before, startFloci(null).reserve(fn, IMAGE));
        assertEquals(1, filled.size());
    }

    @Test
    void aCopyCutShortByACrashIsReplacedAndNeverMounted() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        String half = crashWhileFilling(fn);
        String halfFilling = docker.labels.get(half).get(LambdaCodeVolumes.FILLING_LABEL);

        CodeVolume volume = startFloci(null).reserve(fn, IMAGE);

        assertEquals(half, volume.name());
        assertNotEquals(halfFilling, volume.filling());
        assertEquals(List.of(half), docker.removed, "the half-filled volume is removed before the new copy");
        assertEquals(2, filled.size());
    }

    @Test
    void aVolumeWhoseRecordIsLostIsReplaced() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        CodeVolume before = volumes.reserve(fn, IMAGE);
        Files.delete(records().resolve(before.name()));

        assertNotEquals(before.filling(), startFloci(null).reserve(fn, IMAGE).filling());
        assertEquals(2, filled.size());
    }

    @Test
    void aVolumeRemovedAndMadeAgainEmptyBehindFlocisBackIsFilledAgain() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        CodeVolume before = volumes.reserve(fn, IMAGE);
        docker.labels.put(before.name(), Map.of("floci", "true"));

        CodeVolume after = volumes.reserve(fn, IMAGE);

        assertNotEquals(before.filling(), after.filling());
        assertEquals(2, filled.size());
    }

    @Test
    void anEmptyRecordOfAnEarlierVersionIsNotTakenForAWholeCopy() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        String volume = volumes.name(fn, IMAGE);
        Files.createDirectories(records());
        Files.createFile(records().resolve(volume));
        docker.labels.put(volume, Map.of("floci", "true"));

        volumes.reserve(fn, IMAGE);

        assertEquals(List.of(volume), filled);
    }

    @Test
    void aVolumeRemovedWhileItIsFilledIsNotUsed() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        filling = (volume, function, image, tree) -> docker.labels.remove(volume);

        assertThrows(IllegalStateException.class, () -> volumes.reserve(fn, IMAGE));

        assertFalse(Files.exists(records().resolve(volumes.name(fn, IMAGE))));
    }

    @Test
    void aContainerCreatedOnAVolumeThatWasRemovedMeanwhileIsRefused() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        CodeVolume volume = volumes.reserve(fn, IMAGE);
        assertDoesNotThrow(() -> volumes.requireMounted(volume, fn));

        // Docker makes the missing volume for the container, with nothing in it.
        docker.labels.put(volume.name(), Map.of());

        IllegalStateException refusal = assertThrows(IllegalStateException.class,
                () -> volumes.requireMounted(volume, fn));
        assertTrue(refusal.getMessage().contains("orders"), refusal.getMessage());
    }

    @Test
    void aVolumeFlociDidNotMakeIsNeitherFilledNorRemovedNorMounted() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        docker.labels.put(volumes.name(fn, IMAGE), Map.of("someone", "else"));

        assertNull(volumes.reserve(fn, IMAGE));

        assertTrue(filled.isEmpty());
        assertTrue(docker.removed.isEmpty());
        assertEquals(0, volumes.reserved(volumes.name(fn, IMAGE)));
    }

    @Test
    void aVolumeWithoutAWholeCopyThatAContainerHasIsNotWrittenTo() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        String half = crashWhileFilling(fn);
        docker.inUse.add(half);
        filled.clear();

        assertNull(startFloci(null).reserve(fn, IMAGE));

        assertTrue(filled.isEmpty());
    }

    @Test
    void whenDockerDoesNotAnswerAWholeCopyIsNotReplaced() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        CodeVolume before = volumes.reserve(fn, IMAGE);
        docker.reachable = false;

        assertThrows(IllegalStateException.class, () -> volumes.reserve(fn, IMAGE));

        docker.reachable = true;
        assertEquals(before, volumes.reserve(fn, IMAGE));
        assertEquals(1, filled.size());
    }

    @Test
    void codeReplacedWhileItIsCopiedIsCopiedAnewUnderItsOwnName() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        String old = volumes.name(fn, IMAGE);
        filling = (volume, function, image, tree) -> {
            if (filled.size() == 1) {
                deploy(fn, "sha-2", "new code");
                throw new IllegalStateException("What was copied is not the code");
            }
        };

        assertThrows(CodeChangedException.class, () -> volumes.reserve(fn, IMAGE));
        CodeVolume volume = volumes.reserve(fn, IMAGE);

        assertNotEquals(old, volume.name());
        assertEquals(volumes.name(fn, IMAGE), volume.name());
        assertEquals(List.of(old, volume.name()), filled);
        assertEquals(Set.of(volume.name()), docker.labels.keySet(), "the mixed copy is gone");
    }

    @Test
    void codeChangedInPlaceFailsTheStartAndTheNextOneWorks() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        filling = (volume, function, image, tree) -> {
            // Changed in place, which the directory itself does not show.
            write(Path.of(fn.getCodeLocalPath()).resolve("lib/index.js"), "code " + filled.size());
            throw new IllegalStateException("What was copied is not the code");
        };

        RuntimeException failure = assertThrows(RuntimeException.class, () -> volumes.reserve(fn, IMAGE));

        assertTrue(failure.getMessage().contains("'orders' changed while it was copied"), failure.getMessage());
        assertTrue(docker.labels.isEmpty());
        filling = (volume, function, image, tree) -> { };
        assertNotNull(volumes.reserve(fn, IMAGE));
    }

    // ── lifetime ──

    @Test
    void aVolumeIsRemovedOnlyAfterItsLastFunctionIsGoneForTheGracePeriod() throws IOException {
        LambdaFunction first = function("first", ACCOUNT, "sha-1", "code");
        LambdaFunction second = function("second", ACCOUNT, "sha-1", "code");
        functions.addAll(List.of(first, second));
        String volume = mount(first);
        mount(second);

        functions.remove(first);
        sweepAfter(GRACE);
        sweepAfter(GRACE);
        assertTrue(docker.labels.containsKey(volume), "the second function still has the code");

        functions.remove(second);
        volumes.removeUnused();
        sweepAfter(GRACE.minusNanos(1));
        assertTrue(docker.labels.containsKey(volume));
        sweepAfter(Duration.ofNanos(1));
        assertEquals(List.of(volume), docker.removed);
        assertFalse(Files.exists(records().resolve(volume)));
    }

    @Test
    void deployingNewCodeRetiresTheOldVolumeEvenWhenTheFunctionIsNotStartedAgain() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        functions.add(fn);
        String old = mount(fn);

        deploy(fn, "sha-2", "new code");
        // A restart in between forgets nothing: the volume is found by its record.
        volumes = startFloci(null);
        volumes.removeUnused();
        sweepAfter(GRACE);

        assertEquals(List.of(old), docker.removed);
    }

    @Test
    void codeRolledBackToWithinTheGracePeriodKeepsItsVolume() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        functions.add(fn);
        String volume = mount(fn);
        deploy(fn, "sha-2", "new code");
        volumes.removeUnused();
        deploy(fn, "sha-1", "code");
        sweepAfter(GRACE);
        sweepAfter(GRACE);

        assertEquals(volume, mount(fn));
        assertEquals(List.of(volume), filled);
    }

    @Test
    void aVolumeAContainerHasIsKeptAndTriedAgainLater() throws IOException {
        String volume = mount(function("orders", ACCOUNT, "sha-1", "code"));
        docker.inUse.add(volume);
        volumes.removeUnused();
        sweepAfter(GRACE);
        assertTrue(docker.labels.containsKey(volume));

        docker.inUse.clear();
        sweepAfter(GRACE.minusNanos(1));
        assertTrue(docker.labels.containsKey(volume));
        sweepAfter(Duration.ofNanos(1));
        assertEquals(List.of(volume), docker.removed);
    }

    @Test
    void aVolumeReservedForAContainerNotYetCreatedIsKept() throws IOException {
        CodeVolume volume = volumes.reserve(function("orders", ACCOUNT, "sha-1", "code"), IMAGE);
        volumes.removeUnused();
        sweepAfter(GRACE);
        assertTrue(docker.labels.containsKey(volume.name()));
        assertEquals(1, volumes.reserved(volume.name()));

        volumes.release(volume.name());
        sweepAfter(GRACE);
        assertEquals(List.of(volume.name()), docker.removed);
    }

    @Test
    void aStartDuringTheRemovalWaitsForItAndFillsTheVolumeAgain() throws Exception {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        String volume = mount(fn);
        volumes.removeUnused();
        CountDownLatch removing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        doAnswer(call -> {
            removing.countDown();
            awaitLatch(finish);
            docker.labels.remove(volume);
            return VolumeRemoval.REMOVED;
        }).doAnswer(call -> VolumeRemoval.REMOVED).when(lifecycleManager).removeOwnedVolumeOutcome(volume);

        nanos.addAndGet(GRACE.toNanos());
        Thread sweep = new Thread(() -> volumes.removeUnused());
        sweep.start();
        awaitLatch(removing);
        Thread start = new Thread(() -> volumes.reserve(fn, IMAGE));
        start.start();
        awaitBlocked(start);
        finish.countDown();
        sweep.join(10_000);
        start.join(10_000);

        assertEquals(List.of(volume, volume), filled);
        assertTrue(docker.labels.containsKey(volume));
    }

    @Test
    void deletingTheLastFunctionRemovesTheVolumeAtOnceAndAnEarlierDeletionDoesNot() throws IOException {
        LambdaFunction first = function("first", ACCOUNT, "sha-1", "code");
        LambdaFunction second = function("second", ACCOUNT, "sha-1", "code");
        functions.addAll(List.of(first, second));
        String volume = mount(first);

        functions.remove(first);
        volumes.retire(List.of(first));
        assertTrue(docker.labels.containsKey(volume));

        functions.remove(second);
        volumes.retire(List.of(second));
        assertEquals(List.of(volume), docker.removed);
    }

    @Test
    void whatACrashAndAnEarlierVersionLeftIsRemoved() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        functions.add(fn);
        String half = crashWhileFilling(fn);
        String earlier = "floci-aws-code-orders-shav1abcdef012345678";
        Files.createFile(records().resolve(earlier));
        docker.labels.put(earlier, Map.of("floci", "true"));

        volumes = startFloci(null);
        volumes.removeUnused();
        sweepAfter(GRACE);

        assertEquals(Set.of(half, earlier), Set.copyOf(docker.removed));
        assertEquals(List.of(), recordNames());
    }

    @Test
    void volumesOfOthersAreLeftAlone() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        String mine = mount(fn);
        docker.labels.put(mine, Map.of("someone", "else"));
        String otherNamespace = startFloci("ci").reserve(fn, IMAGE).name();
        String unrecorded = "floci-aws-code-" + "a".repeat(64);
        docker.labels.put(unrecorded, Map.of("floci", "true"));
        Files.createFile(records().resolve("unrelated"));

        volumes.removeUnused();
        sweepAfter(GRACE);
        sweepAfter(GRACE);

        assertTrue(docker.removed.isEmpty(), docker.removed.toString());
        assertEquals(List.of(otherNamespace, "unrelated"), recordNames(),
                "only the record of the volume someone else now holds is dropped");
    }

    @Test
    void nothingIsRemovedWhenTheFunctionsCannotBeReadOrThereIsNoStore() throws IOException {
        mount(function("orders", ACCOUNT, "sha-1", "code"));
        volumes.removeUnused();
        when(store.listAll()).thenThrow(new IllegalStateException("unreadable"));
        sweepAfter(GRACE);

        volumes = new LambdaCodeVolumes(config(null), lifecycleManager, null, nanos::get, filling);
        volumes.removeUnused();
        sweepAfter(GRACE);

        assertTrue(docker.removed.isEmpty());
    }

    @Test
    void aRecordIsWrittenOverALinkWithoutFollowingIt() throws IOException {
        LambdaFunction fn = function("orders", ACCOUNT, "sha-1", "code");
        Path record = records().resolve(volumes.name(fn, IMAGE));
        Path target = tempDir.resolve("outside");
        Files.createDirectories(records());
        Files.writeString(target, "keep");
        Files.createSymbolicLink(record, target);

        volumes.reserve(fn, IMAGE);

        assertEquals("keep", Files.readString(target));
        assertTrue(Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS));
    }

    // ── fixtures ──

    /** A new process over the same daemon and persistent path. */
    private LambdaCodeVolumes startFloci(String namespace) {
        return new LambdaCodeVolumes(config(namespace), lifecycleManager, store, nanos::get,
                (volume, fn, image, tree) -> {
                    assertTrue(docker.labels.containsKey(volume), "the volume exists before it is filled");
                    filled.add(volume);
                    filling.fill(volume, fn, image, tree);
                });
    }

    private EmulatorConfig config(String namespace) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        EmulatorConfig.DockerConfig dockerConfig = mock(EmulatorConfig.DockerConfig.class);
        when(config.storage()).thenReturn(storage);
        when(storage.persistentPath()).thenReturn(tempDir.resolve("data").toString());
        when(config.services()).thenReturn(services);
        when(services.lambda()).thenReturn(lambda);
        when(lambda.containerNamePrefix()).thenReturn(Optional.empty());
        when(config.docker()).thenReturn(dockerConfig);
        when(dockerConfig.resourceNamespace()).thenReturn(Optional.ofNullable(namespace));
        return config;
    }

    private Path records() {
        return tempDir.resolve("data/lambda-codevol-markers");
    }

    private List<String> recordNames() throws IOException {
        try (Stream<Path> files = Files.list(records())) {
            return files.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    /** A process that ends in the middle of a copy, so nothing after the copy runs. */
    private String crashWhileFilling(LambdaFunction fn) throws IOException {
        String volume = volumes.name(fn, IMAGE);
        filling = (name, function, image, tree) -> {
            docker.inUse.add(name);
            throw new IllegalStateException("killed");
        };
        assertThrows(IllegalStateException.class, () -> volumes.reserve(fn, IMAGE));
        docker.inUse.clear();
        filling = (name, function, image, tree) -> { };
        assertTrue(docker.labels.containsKey(volume), "the half-filled volume is still there");
        assertTrue(Files.readString(records().resolve(volume)).startsWith("filling "));
        return volume;
    }

    private List<LambdaFunction> functionsWithTheSameCode() throws IOException {
        List<LambdaFunction> sameCode = new ArrayList<>();
        for (int i = 0; i < FUNCTIONS; i++) {
            sameCode.add(function("fn-" + i + "-end", ACCOUNT, "sha-1", "code"));
        }
        return sameCode;
    }

    /** Starts every function on a thread of its own and lets the copy end once all of them wait for it. */
    private List<Future<CodeVolume>> startAll(List<LambdaFunction> started, CountDownLatch release) {
        try (ExecutorService threads = Executors.newFixedThreadPool(started.size())) {
            List<Future<CodeVolume>> starts = started.stream()
                    .map(fn -> threads.submit(() -> volumes.reserve(fn, IMAGE))).toList();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (waitingForACopy() < started.size() - 1) {
                assertTrue(System.nanoTime() < deadline, waitingForACopy() + " starts wait for the copy");
                Thread.onSpinWait();
            }
            release.countDown();
            return starts;
        }
    }

    private static long waitingForACopy() {
        return Thread.getAllStackTraces().values().stream().filter(stack -> Stream.of(stack).anyMatch(frame ->
                LambdaCodeVolumes.class.getName().equals(frame.getClassName())
                        && "await".equals(frame.getMethodName()))).count();
    }

    private LambdaFunction function(String name, String account, String sha256, String code) throws IOException {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName(name);
        fn.setAccountId(account);
        fn.setFunctionArn("arn:aws:lambda:us-east-1:" + account + ":function:" + name);
        fn.setVersion("$LATEST");
        fn.setRuntime("nodejs20.x");
        fn.setCodeLocalPath(tempDir.resolve("code").resolve(account).resolve(name).toString());
        deploy(fn, sha256, code);
        return fn;
    }

    /** Moves a new directory into place, as a deployment does, and then records its hash. */
    private void deploy(LambdaFunction fn, String sha256, String code) {
        try {
            Path target = Path.of(fn.getCodeLocalPath());
            Path staging = Files.createDirectories(tempDir.resolve("staging-" + System.nanoTime()));
            write(staging.resolve("lib/index.js"), code);
            Files.createDirectories(target.getParent());
            if (Files.exists(target)) {
                Files.move(target, tempDir.resolve("previous-" + System.nanoTime()));
            }
            Files.move(staging, target);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        fn.setCodeSha256(sha256);
    }

    private static void write(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** What a launch does: the volume is reserved until its container exists. */
    private String mount(LambdaFunction fn) {
        CodeVolume volume = volumes.reserve(fn, IMAGE);
        volumes.release(volume.name());
        return volume.name();
    }

    private void sweepAfter(Duration time) {
        nanos.addAndGet(time.toNanos());
        volumes.removeUnused();
    }

    private static void awaitBlocked(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.BLOCKED) {
            assertTrue(System.nanoTime() < deadline, "the start did not wait for the removal");
            Thread.onSpinWait();
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(20, TimeUnit.SECONDS), "timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
