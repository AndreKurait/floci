package io.floci.aws.services.lambda.zip;

import io.floci.aws.core.common.Digests;
import io.quarkus.runtime.StartupEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class CodeStoreTest {

    private static final String ACCOUNT_A = "111111111111";
    private static final String ACCOUNT_B = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "eu-west-1";

    @Test
    void sameFunctionNameInTwoAccountsResolvesToDistinctDirectories(@TempDir Path baseDir) {
        CodeStore store = new CodeStore(baseDir);

        Path a = store.getCodePath(ACCOUNT_A, REGION, "shared-name");
        Path b = store.getCodePath(ACCOUNT_B, REGION, "shared-name");

        assertNotEquals(a, b, "two accounts must not share one on-disk extraction directory");
        assertTrue(a.startsWith(baseDir.resolve(ACCOUNT_A)));
        assertTrue(b.startsWith(baseDir.resolve(ACCOUNT_B)));
    }

    @Test
    void newRegionLayoutCannotNestInsideAlegacyRegionNamedFunction(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir);
        Path legacyFunction = baseDir.resolve(ACCOUNT_A).resolve(REGION);
        Path newFunction = store.getCodePath(ACCOUNT_A, REGION, REGION);

        writeHandler(legacyFunction, "legacy");
        writeHandler(newFunction, "new");

        assertFalse(newFunction.normalize().startsWith(legacyFunction.normalize()),
                "new extraction paths must not be children of a legacy region-named function");
        assertEquals("legacy", Files.readString(legacyFunction.resolve("index.js")));
        assertEquals("new", Files.readString(newFunction.resolve("index.js")));
    }

    @Test
    void deleteRemovesOnlyTheOwningAccountsCode(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir);
        writeHandler(store.getCodePath(ACCOUNT_A, REGION, "shared-name"), "a");
        writeHandler(store.getCodePath(ACCOUNT_B, REGION, "shared-name"), "b");

        store.delete(ACCOUNT_B, REGION, "shared-name");

        assertTrue(store.exists(ACCOUNT_A, REGION, "shared-name"), "deleting B's code must not touch A's");
        assertFalse(store.exists(ACCOUNT_B, REGION, "shared-name"));
        assertEquals("a", Files.readString(store.getCodePath(ACCOUNT_A, REGION, "shared-name").resolve("index.js")));
    }

    // Catches: a run in memory that writes over or deletes the code of the functions another run kept.
    @Test
    void aRunInMemoryLeavesTheCodeAnotherRunKept(@TempDir Path baseDir) throws IOException {
        CodeStore kept = new CodeStore(baseDir);
        Path keptCode = kept.getCodePath(ACCOUNT_A, REGION, "shared-name");
        kept.deploy(keptCode, directory -> writeHandler(directory, "kept"));
        Path unfinished = Files.createDirectory(keptCode.resolveSibling("other" + ZipExtractor.STAGING + "1"));
        CodeStore memory = new CodeStore(baseDir, null, null, true);

        memory.deleteUnfinished(new StartupEvent());
        assertFalse(Files.exists(baseDir.resolve("@memory")), "a start without functions leaves nothing behind");
        Path code = memory.getCodePath(ACCOUNT_A, REGION, "shared-name");
        memory.deploy(code, directory -> writeHandler(directory, "memory"));
        assertEquals("memory", Files.readString(code.resolve("index.js")));
        memory.delete(ACCOUNT_A, REGION, "shared-name");
        memory.deleteLegacy(ACCOUNT_A);
        memory.purgeAccount(ACCOUNT_A);

        assertFalse(Files.exists(code));
        assertTrue(Files.exists(unfinished));
        assertEquals("kept", Files.readString(keptCode.resolve("index.js")));
    }

    // A run in memory can start from the kept records, whose functions have their code where it was.
    @Test
    void aRunInMemoryPublishesTheCodeAnotherRunKept(@TempDir Path baseDir) throws IOException {
        CodeStore kept = new CodeStore(baseDir);
        Path keptCode = kept.getCodePath(ACCOUNT_A, REGION, "seeded");
        kept.deploy(keptCode, directory -> writeHandler(directory, "kept"));
        CodeStore memory = new CodeStore(baseDir, null, null, true);

        Path version = memory.copyForVersion(ACCOUNT_A, REGION, "seeded", "1", keptCode);

        assertTrue(version.startsWith(baseDir.resolve("@memory")));
        assertEquals("kept", Files.readString(version.resolve("index.js")));
        try (CodeStore.Held held = memory.hold(keptCode)) {
            assertEquals("kept", Files.readString(held.directory().resolve("index.js")));
        }
    }

    @Test
    void accountSegmentIsSanitizedLikeTheFunctionName(@TempDir Path baseDir) {
        CodeStore store = new CodeStore(baseDir);

        Path traversal = store.getCodePath("../../etc", REGION, "fn");

        assertTrue(traversal.normalize().startsWith(baseDir.normalize()),
                "a hostile account segment must not escape the base directory");
    }

    @Test
    void bareDotDotAccountSegmentCannotEscapeTheBaseDirectory(@TempDir Path baseDir) {
        // "../../etc" contains "/", which sanitizeName replaces with "_", neutralizing it as a
        // single segment. A segment that is EXACTLY ".." consists entirely of otherwise-allowed
        // characters (dots), so it survives that replacement untouched and still resolves to the
        // parent directory once handed to Path.resolve.
        CodeStore store = new CodeStore(baseDir);

        Path traversal = store.getCodePath("..", REGION, "fn");

        assertTrue(traversal.normalize().startsWith(baseDir.normalize()),
                "a bare '..' account segment must not escape the base directory");
    }

    @Test
    void bareDotFunctionSegmentCannotResolveToTheAccountDirectoryItself(@TempDir Path baseDir) {
        CodeStore store = new CodeStore(baseDir);

        Path traversal = store.getCodePath(ACCOUNT_A, REGION, ".");

        assertTrue(traversal.normalize().startsWith(baseDir.normalize()));
        assertNotEquals(baseDir.resolve(ACCOUNT_A).normalize(), traversal.normalize(),
                "a bare '.' function segment must not collapse to the account directory itself");
    }

    @Test
    void deleteDoesNotTouchAPreAccountScopedLegacyDirectory(@TempDir Path baseDir) throws IOException {
        // The pre-account-scoped layout gave every account's same-named function the exact same
        // directory, so CodeStore itself cannot safely know whether another account's function
        // still depends on it. That decision belongs to the caller (LambdaService, which can
        // check every account's persisted functions) via the separate deleteLegacy() below -
        // delete() must only ever touch its own account-scoped path.
        CodeStore store = new CodeStore(baseDir);
        Path legacyPath = baseDir.resolve("legacy-fn");
        writeHandler(legacyPath, "legacy");
        writeHandler(store.getCodePath(ACCOUNT_A, REGION, "legacy-fn"), "current");

        store.delete(ACCOUNT_A, REGION, "legacy-fn");

        assertTrue(Files.exists(legacyPath), "delete() must not unilaterally remove the legacy directory");
        assertFalse(store.exists(ACCOUNT_A, REGION, "legacy-fn"));
    }

    @Test
    void deleteLegacyRemovesThePreAccountScopedDirectory(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir);
        Path legacyPath = store.getLegacyCodePath("legacy-fn");
        writeHandler(legacyPath, "legacy");

        store.deleteLegacy("legacy-fn");

        assertFalse(Files.exists(legacyPath));
    }

    @Test
    void aVersionDirectoryCannotCollideWithAnotherFunctionsOwnDirectory(@TempDir Path baseDir)
            throws IOException {
        // A dot is an accepted character in a function name: LambdaArnUtils validates against
        // [a-zA-Z0-9-_.]+, which is wider than the live service (issue #3238), so "foo.v1" is a
        // function a user can genuinely create. A "<name>.v<n>" sibling naming scheme handed it the
        // exact directory version 1 of "foo" would claim, so deleting either function silently
        // corrupted the other. The suffix used instead is outside the character set sanitizeName
        // can emit, which makes the two namespaces disjoint by construction rather than by a prefix
        // match that has to guess where the name ends.
        CodeStore store = new CodeStore(baseDir);
        writeHandler(store.getVersionCodePath(ACCOUNT_A, REGION, "foo", "1"), "foo-v1");
        writeHandler(store.getCodePath(ACCOUNT_A, REGION, "foo.v1"), "other-function");
        writeHandler(store.getVersionCodePath(ACCOUNT_A, REGION, "foo.v1", "1"), "other-function-v1");

        store.delete(ACCOUNT_A, REGION, "foo");

        assertTrue(store.exists(ACCOUNT_A, REGION, "foo.v1"),
                "deleting foo must not remove a function literally named foo.v1");
        assertEquals("other-function",
                Files.readString(store.getCodePath(ACCOUNT_A, REGION, "foo.v1").resolve("index.js")));
        assertEquals("other-function-v1",
                Files.readString(store.getVersionCodePath(ACCOUNT_A, REGION, "foo.v1", "1").resolve("index.js")),
                "another function's published version code must survive too");
        assertFalse(Files.exists(store.getVersionCodePath(ACCOUNT_A, REGION, "foo", "1")),
                "foo's own version code must still be reclaimed");
    }

    @Test
    void deleteVersionRemovesOneVersionAndLeavesTheRestInPlace(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir);
        writeHandler(store.getCodePath(ACCOUNT_A, REGION, "fn"), "latest");
        writeHandler(store.getVersionCodePath(ACCOUNT_A, REGION, "fn", "1"), "one");
        writeHandler(store.getVersionCodePath(ACCOUNT_A, REGION, "fn", "2"), "two");

        store.deleteVersion(ACCOUNT_A, REGION, "fn", "1");

        assertFalse(Files.exists(store.getVersionCodePath(ACCOUNT_A, REGION, "fn", "1")));
        assertEquals("two",
                Files.readString(store.getVersionCodePath(ACCOUNT_A, REGION, "fn", "2").resolve("index.js")));
        assertTrue(store.exists(ACCOUNT_A, REGION, "fn"), "$LATEST's code must be untouched");
    }

    @Test
    void versionCodeLivesOutsideTheDirectoryExtractionReplaces(@TempDir Path baseDir) {
        CodeStore store = new CodeStore(baseDir);

        Path latest = store.getCodePath(ACCOUNT_A, REGION, "fn");
        Path version = store.getVersionCodePath(ACCOUNT_A, REGION, "fn", "1");

        assertFalse(version.normalize().startsWith(latest.normalize()),
                "extraction replaces $LATEST's directory wholesale, taking any nested version with it");
        assertTrue(version.normalize().startsWith(baseDir.normalize()));
    }

    @Test
    void functionsAndVersionsLeadToOnePackageUntilTheLastIsGone(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir);
        Path first = store.getCodePath(ACCOUNT_A, REGION, "first");
        Path second = store.getCodePath(ACCOUNT_A, OTHER_REGION, "second");
        deploy(store, first, "handler");
        store.install(store.link(store.packageAt(first), second), second);
        Path version = store.copyForVersion(ACCOUNT_A, REGION, "first", "1", first);

        for (Path path : List.of(first, second, version)) {
            assertEquals("handler", Files.readString(path.resolve("index.js")));
            assertEquals(packages(baseDir), List.of(path.toRealPath()));
        }
        assertTrue(store.exists(ACCOUNT_A, OTHER_REGION, "second"));

        store.delete(ACCOUNT_A, REGION, "first");
        assertFalse(store.exists(ACCOUNT_A, REGION, "first"));
        assertFalse(Files.exists(version, LinkOption.NOFOLLOW_LINKS));
        assertEquals("handler", Files.readString(second.resolve("index.js")));

        deploy(store, second, "changed");
        assertEquals("changed", Files.readString(second.resolve("index.js")));
        assertEquals(1, packages(baseDir).size());

        store.delete(ACCOUNT_A, OTHER_REGION, "second");
        assertEquals(List.of(), packages(baseDir));
    }

    @Test
    void aPackageOfAnEarlierRunGoesWithItsLastUser(@TempDir Path baseDir) throws IOException {
        CodeStore before = new CodeStore(baseDir);
        for (String function : List.of("first", "second")) {
            Path path = before.getCodePath(ACCOUNT_A, REGION, function);
            deploy(before, path, function);
            before.copyForVersion(ACCOUNT_A, REGION, function, "1", path);
            before.copyForVersion(ACCOUNT_A, REGION, function, "2", path);
        }

        CodeStore store = new CodeStore(baseDir);
        Path first = store.getCodePath(ACCOUNT_A, REGION, "first");
        // What is left of the first package after each step: the function and version 2, and then version 2 alone.
        store.deleteVersion(ACCOUNT_A, REGION, "first", "1");
        deploy(store, first, "changed");
        assertEquals("first", Files.readString(store.getVersionCodePath(ACCOUNT_A, REGION, "first", "2").resolve("index.js")));
        assertEquals(3, packages(baseDir).size());
        store.deleteVersion(ACCOUNT_A, REGION, "first", "2");
        assertEquals(2, packages(baseDir).size());

        Path second = store.getCodePath(ACCOUNT_A, REGION, "second");
        Path version = store.copyForVersion(ACCOUNT_A, REGION, "second", "3", second);
        deploy(store, second, "changed too");
        assertEquals("second", Files.readString(version.resolve("index.js")));
        store.delete(ACCOUNT_A, REGION, "second");
        assertEquals(List.of(first.toRealPath()), packages(baseDir));
        store.delete(ACCOUNT_A, REGION, "first");
        assertEquals(List.of(), packages(baseDir));
    }

    /** A start that copies the package of a function that is deleted, or gets another package, meanwhile. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPackageStaysAsLongAsItIsHeld(boolean afterARestart, @TempDir Path baseDir) throws IOException {
        CodeStore first = new CodeStore(baseDir);
        Path path = first.getCodePath(ACCOUNT_A, REGION, "fn");
        deploy(first, path, "first");
        CodeStore store = afterARestart ? new CodeStore(baseDir) : first;
        store.hold(path).close();
        assertEquals("first", Files.readString(path.resolve("index.js")), "the function has it still");

        CodeStore.Held held = store.hold(path);
        CodeStore.Held heldToo = store.hold(path);
        deploy(store, path, "second");
        CodeStore.Held next = store.hold(path);
        store.delete(ACCOUNT_A, REGION, "fn");

        held.close();
        assertEquals("first", Files.readString(heldToo.directory().resolve("index.js")));
        assertEquals("second", Files.readString(next.directory().resolve("index.js")));
        heldToo.close();
        assertEquals(List.of(next.directory()), packages(baseDir));
        next.close();
        assertEquals(List.of(), packages(baseDir));
        assertThrows(NoSuchFileException.class, () -> store.hold(path));
    }

    @Test
    void filesAtTheFunctionsPathItselfAreReadThereAndStay(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir);
        Path path = store.getCodePath(ACCOUNT_A, REGION, "fn");
        writeHandler(path, "earlier");

        try (CodeStore.Held held = store.hold(path)) {
            assertEquals(path.toRealPath(), held.directory());
        }

        assertEquals("earlier", Files.readString(path.resolve("index.js")));
    }

    /** The users of the packages of an earlier run are counted while a function with files of its own is deleted. */
    @Test
    @Timeout(60)
    void filesThatAreDeletedMeanwhileDoNotStopTheCount(@TempDir Path baseDir) throws Exception {
        Path path = new CodeStore(baseDir).getCodePath(ACCOUNT_A, REGION, "fn");
        deploy(new CodeStore(baseDir), path, "handler");
        AtomicBoolean counted = new AtomicBoolean();
        try (ExecutorService deletions = Executors.newSingleThreadExecutor()) {
            Future<?> deletion = deletions.submit(() -> {
                Path other = path.resolveSibling("other");
                while (!counted.get()) {
                    writeHandler(other, "earlier");
                    Files.delete(other.resolve("index.js"));
                    Files.delete(other);
                }
                return null;
            });
            try {
                for (int run = 0; run < 2_000; run++) {
                    new CodeStore(baseDir).copyForVersion(ACCOUNT_A, REGION, "fn", "1", path);
                }
            } finally {
                counted.set(true);
            }
            deletion.get(10, TimeUnit.SECONDS);
        }
        assertEquals("handler", Files.readString(path.resolve("index.js")));
    }

    /** Every start holds its package, so that must not depend on what other functions have. */
    @Test
    void aHoldAfterARestartLooksAtNoOtherFunction(@TempDir Path baseDir) throws IOException {
        CodeStore before = new CodeStore(baseDir);
        Path path = before.getCodePath(ACCOUNT_A, REGION, "fn");
        deploy(before, path, "handler");
        deploy(before, before.getCodePath(ACCOUNT_A, REGION, "other"), "other");
        List<Path> looked = new ArrayList<>();
        CodeStore store = new CodeStore(baseDir) {
            @Override
            Path packageAt(Path codePath) throws IOException {
                looked.add(codePath);
                return super.packageAt(codePath);
            }
        };

        store.hold(path).close();

        assertEquals(List.of(path), looked);
        assertEquals("handler", Files.readString(path.resolve("index.js")));
    }

    /** A start that reads the path while a deployment replaces the link there. */
    @Test
    void aDeploymentNeverLeavesTheFunctionWithoutCode(@TempDir Path baseDir) throws Exception {
        CodeStore store = new CodeStore(baseDir);
        Path path = store.getCodePath(ACCOUNT_A, REGION, "fn");
        deploy(store, path, "0");
        AtomicBoolean deployed = new AtomicBoolean();
        try (ExecutorService start = Executors.newSingleThreadExecutor()) {
            Future<Integer> missing = start.submit(() -> {
                int times = 0;
                while (!deployed.get()) {
                    times += Files.isSymbolicLink(path) ? 0 : 1;
                }
                return times;
            });
            for (int deployment = 1; deployment <= 300; deployment++) {
                deploy(store, path, String.valueOf(deployment));
            }
            deployed.set(true);
            assertEquals(0, missing.get(10, TimeUnit.SECONDS));
        }
        assertEquals("300", Files.readString(path.resolve("index.js")));
        assertEquals(1, packages(baseDir).size());
    }

    @Test
    void aFailedDeploymentLeavesTheFunctionItsCode(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir);
        Path path = store.getCodePath(ACCOUNT_A, REGION, "fn");
        deploy(store, path, "handler");
        assertThrows(IOException.class, () -> store.deploy(path, directory -> {
            throw new IOException("no ZIP");
        }));
        assertEquals("handler", Files.readString(path.resolve("index.js")));
        assertEquals(List.of(path.toRealPath()), packages(baseDir));
    }

    @Test
    void theFilesOfAnEarlierFlociGoWithTheNextDeployment(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir);
        Path path = store.getCodePath(ACCOUNT_A, REGION, "fn");
        writeHandler(path, "earlier");
        writeHandler(store.getVersionCodePath(ACCOUNT_A, REGION, "fn", "1"), "version");

        deploy(store, path, "handler");

        assertEquals("handler", Files.readString(path.resolve("index.js")));
        assertEquals(List.of(path.toRealPath()), packages(baseDir));
        try (Stream<Path> region = Files.list(path.getParent())) {
            assertEquals(2, region.count(), "the function and its versions");
        }
        store.delete(ACCOUNT_A, REGION, "fn");
        assertFalse(Files.exists(store.getVersionsPath(ACCOUNT_A, REGION, "fn")));
        assertEquals(List.of(), packages(baseDir));
    }

    @Test
    void withoutSymbolicLinksEachPathHasItsOwnFiles(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir) {
            @Override
            void createLink(Path link, Path directory) throws IOException {
                throw new FileSystemException(link.toString(), null, "Operation not permitted");
            }
        };
        Path path = store.getCodePath(ACCOUNT_A, REGION, "fn");
        deploy(store, path, "first");
        Path version = store.copyForVersion(ACCOUNT_A, REGION, "fn", "1", path);
        deploy(store, path, "second");

        assertTrue(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS));
        assertEquals("second", Files.readString(path.resolve("index.js")));
        assertEquals("first", Files.readString(version.resolve("index.js")));
        assertEquals(List.of(), packages(baseDir));
        store.delete(ACCOUNT_A, REGION, "fn");
        assertFalse(Files.exists(path));
    }

    /**
     * Deployments, further functions of a package, versions, starts and deletions at once, which each leave the others
     * their code.
     */
    @Test
    @Timeout(60)
    void changesAtOnceLeaveEachFunctionItsPackage(@TempDir Path baseDir) throws Exception {
        CodeStore store = new CodeStore(baseDir);
        int functions = 8;
        List<Future<?>> changes = new ArrayList<>();
        try (ExecutorService callers = Executors.newFixedThreadPool(functions)) {
            for (int number = 0; number < functions; number++) {
                String name = "fn-" + number;
                Path path = store.getCodePath(ACCOUNT_A, REGION, name);
                Random random = new Random(number);
                changes.add(callers.submit(() -> {
                    for (int change = 0; change < 400; change++) {
                        switch (random.nextInt(5)) {
                            case 0 -> deploy(store, path, UUID.randomUUID().toString());
                            case 1 -> {
                                Path other = store.packageAt(
                                        store.getCodePath(ACCOUNT_A, REGION, "fn-" + random.nextInt(functions)));
                                Path link = other == null ? null : store.link(other, path);
                                if (link != null) {
                                    store.install(link, path);
                                }
                            }
                            case 2 -> {
                                Path version = store.copyForVersion(ACCOUNT_A, REGION, name, "1", path);
                                if (version != null) {
                                    assertEquals(36, Files.readString(version.resolve("index.js")).length());
                                }
                            }
                            case 3 -> start(store, "fn-" + random.nextInt(functions));
                            default -> store.delete(ACCOUNT_A, REGION, name);
                        }
                        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                            assertEquals(36, Files.readString(path.resolve("index.js")).length());
                        }
                    }
                    store.delete(ACCOUNT_A, REGION, name);
                    return null;
                }));
            }
            for (Future<?> change : changes) {
                change.get();
            }
        }
        assertEquals(List.of(), packages(baseDir));
    }

    /** Reads the code of a function that others deploy and delete meanwhile. */
    // Catches: code of a closed account staying on disk, another account's going with it, or a stale count of users
    // that deletes a package too late once the account ID is used again after a reset.
    @Test
    void aPurgedAccountLeavesNoCode(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir);
        Path code = store.getCodePath(ACCOUNT_A, REGION, "fn");
        deploy(store, code, "a");
        store.copyForVersion(ACCOUNT_A, REGION, "fn", "1", code);
        Path otherCode = store.getCodePath(ACCOUNT_B, REGION, "fn");
        deploy(store, otherCode, "b");

        store.purgeAccount(ACCOUNT_A);
        store.purgeAccount(ACCOUNT_A);

        assertFalse(Files.exists(baseDir.resolve(ACCOUNT_A)));
        assertEquals("b", Files.readString(otherCode.resolve("index.js")));

        deploy(store, code, "again");
        assertEquals(1, packages(baseDir).size());
        store.delete(ACCOUNT_A, REGION, "fn");
        assertEquals(List.of(), packages(baseDir));
    }

    @Test
    void whatAnUnfinishedDeploymentLeftGoesWithTheNextStart(@TempDir Path baseDir) throws IOException {
        CodeStore store = new CodeStore(baseDir);
        Path function = store.getCodePath(ACCOUNT_A, REGION, "fn");
        deploy(store, function, "current");
        Path version = store.copyForVersion(ACCOUNT_A, REGION, "fn", "1", function);
        Path current = store.packageAt(function);
        store.link(current, function);
        store.link(current, version);
        deploy(store, function.resolveSibling("new.floci-staging-1"), "of a new function");
        writeHandler(current.resolveSibling("package.floci-staging-1"), "a part");
        Files.writeString(function.resolveSibling(".floci-staging-1.zip"), "a ZIP");
        Path layer = baseDir.resolve("layers").resolve(ACCOUNT_A).resolve(REGION).resolve("layer");
        writeHandler(layer.resolve("1"), "of a layer");
        writeHandler(layer.resolve("2.floci-staging-1"), "a part");
        Files.writeString(baseDir.resolve("layers").resolve(".floci-staging-1.zip"), "a ZIP");
        Path aside = function.resolveSibling("other.floci-previous-1");
        writeHandler(aside, "the only one");

        new CodeStore(baseDir).deleteUnfinished(new StartupEvent());

        try (Stream<Path> paths = Files.walk(baseDir)) {
            assertEquals(List.of(), paths.filter(path -> path.toString().contains(".floci-staging-")).toList());
        }
        assertEquals(1, packages(baseDir).size(), "the one that the function and its version have");
        assertEquals("current", Files.readString(function.resolve("index.js")));
        assertEquals("current", Files.readString(version.resolve("index.js")));
        assertEquals("of a layer", Files.readString(layer.resolve("1/index.js")));
        assertEquals("the only one", Files.readString(aside.resolve("index.js")));
    }

    private static void start(CodeStore store, String function) throws IOException {
        CodeStore.Held held;
        try {
            held = store.hold(store.getCodePath(ACCOUNT_A, REGION, function));
        } catch (NoSuchFileException noFunction) {
            return;
        }
        try (held) {
            for (int read = 0; read < 5; read++) {
                assertEquals(36, Files.readString(held.directory().resolve("index.js")).length());
                // Time for the others, as a copy into a container takes.
                LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(200));
            }
        }
    }

    /** What {@link CodeStore#deploy} does with a package of one file. */
    private void deploy(CodeStore store, Path codePath, String content) throws IOException {
        store.deploy(codePath, directory -> writeHandler(directory, content));
    }

    private static List<Path> packages(Path baseDir) throws IOException {
        try (Stream<Path> packages = Files.list(baseDir.toRealPath().resolve(ACCOUNT_A).resolve("@packages"))) {
            return packages.toList();
        } catch (NoSuchFileException e) {
            return List.of();
        }
    }

    /** The files of a function that an earlier Floci deployed, which are at its path itself. */
    @Test
    void versionFilesRemainIndependentAfterInPlaceHostEdits(@TempDir Path baseDir)
            throws IOException {
        CodeStore store = new CodeStore(baseDir);
        Path latest = store.getCodePath(ACCOUNT_A, REGION, "fn");
        writeHandler(latest.resolve("lib"), "handler");
        Files.createSymbolicLink(latest.resolve("index.js"), Path.of("lib/index.js"));

        Path version = store.copyForVersion(ACCOUNT_A, REGION, "fn", "1", latest);

        assertFalse(Files.isSameFile(latest.resolve("lib/index.js"), version.resolve("lib/index.js")));
        Files.writeString(latest.resolve("lib/index.js"), "changed in place");
        assertEquals("handler", Files.readString(version.resolve("lib/index.js")));
        assertFalse(Files.isSymbolicLink(version.resolve("index.js")));
        assertFalse(Files.isSameFile(latest.resolve("index.js"), version.resolve("index.js")));
        assertEquals("handler", Files.readString(version.resolve("index.js")));
    }

    @ParameterizedTest
    @CsvSource({"true, false", "false, true", "true, true"})
    void versionCopiesWorkAcrossFilesystemProviders(boolean zipSource, boolean zipTarget, @TempDir Path baseDir)
            throws IOException {
        try (FileSystem zip = FileSystems.newFileSystem(baseDir.resolve("code.zip"), Map.of("create", "true"))) {
            CodeStore store = new CodeStore(zipTarget ? zip.getPath("/code") : baseDir.resolve("code"));
            Path source = zipSource ? zip.getPath("/source") : baseDir.resolve("source");
            writeHandler(source.resolve("lib"), "original");

            Path version = store.copyForVersion(ACCOUNT_A, REGION, "fn", "1", source);
            writeHandler(source.resolve("lib"), "changed");

            assertEquals("original", Files.readString(version.resolve("lib/index.js")));
            store.deleteVersion(ACCOUNT_A, REGION, "fn", "1");
            assertEquals("changed", Files.readString(source.resolve("lib/index.js")));
        }
    }

    @Test
    void aPackageStaysByItsDigestAndTheNextRunFindsIt(@TempDir Path directory) throws IOException {
        String sha256 = Base64.getEncoder().encodeToString(Digests.sha256("a package".getBytes(StandardCharsets.UTF_8)));
        Path kept = directory.resolve("packages");
        CodeStore first = new CodeStore(directory.resolve("run-1"), kept, null);
        Path a = first.getCodePath(ACCOUNT_A, REGION, "a");
        assertNull(first.kept(a, sha256));

        first.deploy(a, sha256, unpacked -> writeHandler(unpacked, "whole"));

        Path stays = kept.resolve(ACCOUNT_A).resolve(HexFormat.of().formatHex(Base64.getDecoder().decode(sha256)));
        assertEquals(stays.toRealPath(), a.toRealPath());
        first.delete(ACCOUNT_A, REGION, "a");
        assertFalse(Files.exists(a, LinkOption.NOFOLLOW_LINKS));
        CodeStore next = new CodeStore(directory.resolve("run-2"), kept, null);
        assertEquals(stays, next.kept(next.getCodePath(ACCOUNT_A, REGION, "b"), sha256));
        assertNull(next.kept(next.getCodePath(ACCOUNT_B, REGION, "b"), sha256), "accounts share nothing");
        assertEquals("whole", Files.readString(stays.resolve("index.js")));

        next.purgeAccount(ACCOUNT_A);
        assertFalse(Files.exists(stays));
    }

    /** Two Flocis that run at once can have the packages' directory in common. */
    @Test
    void whatAnotherFlociIsUnpackingStaysAndWhatACrashLeftGoes(@TempDir Path directory) throws IOException {
        Path account = directory.resolve("packages").resolve(ACCOUNT_A);
        Path left = account.resolve(ZipExtractor.STAGING + "left");
        writeHandler(left, "half");
        Files.setLastModifiedTime(left, FileTime.from(Instant.now().minus(Duration.ofHours(2))));
        Path busy = account.resolve(ZipExtractor.STAGING + "busy");
        writeHandler(busy, "half");

        new CodeStore(directory.resolve("run"), directory.resolve("packages"), null).deleteUnfinished(new StartupEvent());

        assertFalse(Files.exists(left));
        assertEquals("half", Files.readString(busy.resolve("index.js")));
    }

    /** As Docker makes for a function's container whose package another Floci has just removed. */
    @Test
    void anEmptyDirectoryIsNoPackage(@TempDir Path directory) throws IOException {
        String sha256 = Base64.getEncoder().encodeToString(Digests.sha256("a package".getBytes(StandardCharsets.UTF_8)));
        CodeStore store = new CodeStore(directory.resolve("run"), directory.resolve("packages"), null);
        Path a = store.getCodePath(ACCOUNT_A, REGION, "a");
        Files.createDirectories(directory.resolve("packages").resolve(ACCOUNT_A)
                .resolve(HexFormat.of().formatHex(Base64.getDecoder().decode(sha256))));

        assertNull(store.kept(a, sha256));
        store.deploy(a, sha256, unpacked -> writeHandler(unpacked, "whole"));

        assertEquals("whole", Files.readString(store.kept(a, sha256).resolve("index.js")));
        assertEquals("whole", Files.readString(a.resolve("index.js")));
    }

    @Test
    void aPackageThatIsNotWholeHasNoName(@TempDir Path directory) throws IOException {
        String sha256 = Base64.getEncoder().encodeToString(Digests.sha256("a package".getBytes(StandardCharsets.UTF_8)));
        Path kept = directory.resolve("packages");
        CodeStore store = new CodeStore(directory.resolve("run"), kept, null);
        Path a = store.getCodePath(ACCOUNT_A, REGION, "a");

        assertThrows(IOException.class, () -> store.deploy(a, sha256, unpacked -> {
            writeHandler(unpacked, "half");
            throw new IOException("the disk is full");
        }));

        assertNull(store.kept(a, sha256));
        try (Stream<Path> left = Files.list(kept.resolve(ACCOUNT_A))) {
            assertEquals(List.of(), left.toList());
        }
        // Two deployments of one package at once: the second finds it there when it is done, and takes that one.
        store.deploy(a, sha256, unpacked -> {
            store.deploy(store.getCodePath(ACCOUNT_A, REGION, "b"), sha256, other -> writeHandler(other, "first"));
            writeHandler(unpacked, "second");
        });
        assertEquals("first", Files.readString(a.resolve("index.js")));
    }

    private void writeHandler(Path codePath, String content) throws IOException {
        Files.createDirectories(codePath);
        Files.writeString(codePath.resolve("index.js"), content);
    }
}
