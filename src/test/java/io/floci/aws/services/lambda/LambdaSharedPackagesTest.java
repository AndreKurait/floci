package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.FileTrees;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3ObjectUpdatedEvent;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** A package several functions name in S3 is unpacked once, and each of them has it whatever the others do. */
class LambdaSharedPackagesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String BUCKET = "code";
    private static final String KEY = "package.zip";

    @TempDir
    Path directory;

    private final ZipExtractor extractor = spy(new ZipExtractor());
    private final WarmPool warmPool = mock(WarmPool.class);
    private S3Service s3;
    private LambdaService lambda;

    private void start(String s3Mode) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn(directory.resolve("s3").toString());
        when(config.storage().services().s3().mode()).thenReturn(Optional.of(s3Mode));
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        StorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        s3 = spy(new S3Service(storage, config, null, null, null, null, null, regions, JacksonConfig.jsonMapper(), null));
        s3.createBucket(BUCKET, REGION);
        LambdaFunctionStore functions = new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>());
        LambdaAliasStore aliases = new LambdaAliasStore(storage);
        lambda = new LambdaService(functions, null, new LambdaConcurrencyLimiter(), warmPool,
                new CodeStore(directory.resolve("lambda")), extractor, null, regions, null, aliases,
                new LambdaTargetResolver(functions, aliases), s3, null, null, null, null, storage, null, null, null, null,
                JacksonConfig.jsonMapper(), null, null, null, null, null,
                new LambdaPackageAccess(mock(IamEnforcementFilter.class), null, null, s3, regions), null, null,
                null, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent"})
    void aPackageIsUnpackedOnceForItsFunctionsAndVersions(String s3Mode) throws IOException {
        start(s3Mode);
        byte[] zip = upload("one");

        LambdaFunction first = create("first");
        LambdaFunction second = create("second");
        LambdaFunction version = lambda.publishVersion(REGION, "second", null);
        LambdaFunction third = create("third");

        assertEquals(1, extractions());
        for (LambdaFunction function : List.of(first, second, version, third)) {
            assertEquals("one", code(function));
            assertEquals("one", Files.readString(Path.of(function.getCodeLocalPath(), "lib", "deep", "part.js")));
            assertEquals(first.getCodeSha256(), function.getCodeSha256());
            assertEquals(zip.length, function.getCodeSizeBytes());
        }
        for (LambdaFunction function : List.of(first, second, third)) {
            assertArrayEquals(zip, s3.getObject(LambdaService.tasksBucketName(REGION), LambdaService.codeObjectKey(function))
                    .getData());
        }
        assertEquals(1, packages());
        lambda.updateFunctionCode(REGION, "second", Map.of("ZipFile", Base64.getEncoder().encodeToString(zip("two"))));
        lambda.deleteFunction(REGION, "first");
        assertEquals(List.of("two", "one", "one"), List.of(code(second), code(version), code(third)));
        assertEquals("one", code(create("fourth")));
        assertEquals(2, extractions());
        assertEquals(2, packages());

        for (String name : List.of("second", "third", "fourth")) {
            lambda.deleteFunction(REGION, name);
        }
        assertEquals(0, packages());
    }

    /** Whatever happened to the files of a package on the host must not go on to the next function. */
    @ParameterizedTest
    @ValueSource(strings = {"edited", "added", "removed", "deleted", "redeployed"})
    void filesThatHaveChangedAreNotShared(String change) throws IOException {
        start("persistent");
        upload("one");
        LambdaFunction last = create("last");
        Path part = Path.of(last.getCodeLocalPath(), "lib", "deep", "part.js");
        switch (change) {
            case "edited" -> {
                FileTime before = Files.getLastModifiedTime(part);
                Files.writeString(part, "two");
                Files.setLastModifiedTime(part, before);
            }
            case "added" -> Files.writeString(part.resolveSibling("more.js"), "more");
            case "removed" -> Files.delete(part);
            case "deleted" -> lambda.deleteFunction(REGION, "last");
            default -> lambda.updateFunctionCode(REGION, "last", Map.of("ZipFile",
                    Base64.getEncoder().encodeToString(zip("two"))));
        }

        LambdaFunction next = create("next");

        assertEquals("one", code(next));
        assertEquals("one", Files.readString(Path.of(next.getCodeLocalPath(), "lib", "deep", "part.js")));
        assertFalse(Files.exists(Path.of(next.getCodeLocalPath(), "lib", "deep", "more.js")));
        assertEquals("redeployed".equals(change) ? 3 : 2, extractions());
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent"})
    void aNewUploadIsAnotherPackage(String s3Mode) throws IOException {
        start(s3Mode);
        upload("one");
        create("before");
        upload("two");

        assertEquals("two", code(create("after")));
        assertEquals("two", code(create("later")));
        assertEquals("two", code(lambda.updateFunctionCode(REGION, "before", Map.of("S3Bucket", BUCKET, "S3Key", KEY))));
        assertEquals(2, extractions());
    }

    /** On AWS no upload changes a function. Here only one with another package does. */
    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent"})
    void anotherUploadOfTheSamePackageChangesNoFunctionAndIsReadOnce(String s3Mode) throws IOException {
        start(s3Mode);
        upload("one");
        List<LambdaFunction> functions = List.of(create("first"), create("second"), create("third"));
        List<String> revisions = functions.stream().map(LambdaFunction::getRevisionId).toList();
        Path directoryOfAll = Path.of(functions.getFirst().getCodeLocalPath()).toRealPath();
        clearInvocations(warmPool);
        AtomicInteger readings = new AtomicInteger();
        doAnswer(call -> {
            S3Service.ObjectRead read = (S3Service.ObjectRead) call.callRealMethod();
            return new S3Service.ObjectRead(read.object(), new FilterInputStream(read.body()) {
                @Override
                public long transferTo(OutputStream out) throws IOException {
                    readings.incrementAndGet();
                    return super.transferTo(out);
                }
            });
        }).when(s3).openObject(BUCKET, KEY, null);

        upload("one");
        lambda.onS3ObjectUpdated(new S3ObjectUpdatedEvent(BUCKET, KEY));

        assertEquals(revisions, functions.stream().map(LambdaFunction::getRevisionId).toList());
        for (LambdaFunction function : functions) {
            assertEquals(directoryOfAll, Path.of(function.getCodeLocalPath()).toRealPath());
        }
        verifyNoInteractions(warmPool);
        assertEquals(1, extractions());
        assertEquals("persistent".equals(s3Mode) ? 1 : 0, readings.get(), "readings of the ZIP from disk");

        upload("two");
        lambda.onS3ObjectUpdated(new S3ObjectUpdatedEvent(BUCKET, KEY));

        for (LambdaFunction function : functions) {
            assertEquals("two", code(function));
        }
        verify(warmPool, times(3)).pushCodeUpdate(any());
        assertEquals(1, packages());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theSamePackageEndsAFailedSyncAndBringsBackLostFiles(boolean lost) throws IOException {
        start("persistent");
        upload("one");
        LambdaFunction function = create("only");
        String revision = function.getRevisionId();
        s3.putObject(BUCKET, KEY, "no archive".getBytes(StandardCharsets.UTF_8), "application/zip", Map.of());
        lambda.onS3ObjectUpdated(new S3ObjectUpdatedEvent(BUCKET, KEY));
        assertEquals("Failed", lambda.lastUpdateStatus(function));
        if (lost) {
            FileTrees.delete(Path.of(function.getCodeLocalPath()).toRealPath());
        }

        upload("one");
        lambda.onS3ObjectUpdated(new S3ObjectUpdatedEvent(BUCKET, KEY));

        assertEquals("Successful", lambda.lastUpdateStatus(function));
        assertEquals("one", code(function));
        assertEquals(!lost, revision.equals(function.getRevisionId()));
    }

    /** An update deploys the package anew also to the function that has it already. */
    @Test
    void anUpdateWithTheSamePackageRestoresTheFunctionsFiles() throws IOException {
        start("persistent");
        upload("one");
        LambdaFunction function = create("only");
        Map<String, Object> same = Map.of("S3Bucket", BUCKET, "S3Key", KEY);

        lambda.updateFunctionCode(REGION, "only", same);
        assertEquals("one", code(function));
        assertEquals(1, extractions());

        Files.writeString(index(function), "changed on the host");
        lambda.updateFunctionCode(REGION, "only", same);
        assertEquals("one", code(function));
        assertEquals("one", code(create("next")));
        assertEquals(2, extractions());
    }

    @Test
    void functionsCreatedAtTheSameTimeWaitForTheFirst() throws Exception {
        start("persistent");
        upload("one");
        int functions = 8;
        CyclicBarrier together = new CyclicBarrier(functions);
        try (ExecutorService requests = Executors.newFixedThreadPool(functions)) {
            List<Future<LambdaFunction>> created = IntStream.range(0, functions).mapToObj(number -> requests.submit(() -> {
                together.await(10, TimeUnit.SECONDS);
                return create("function-" + number);
            })).toList();
            for (Future<LambdaFunction> function : created) {
                assertEquals("one", code(function.get(30, TimeUnit.SECONDS)));
            }
        }
        assertEquals(1, extractions());
    }

    /** The first request gives its turn to the next one also when it fails. */
    @Test
    void aPackageThatCannotBeUnpackedFailsEachFunction() throws Exception {
        start("persistent");
        s3.putObject(BUCKET, KEY, "no archive".getBytes(StandardCharsets.UTF_8), "application/zip", Map.of());
        List<String> failures = new ArrayList<>();
        for (String name : List.of("first", "second")) {
            // On a thread of its own, as a lock lets the thread that holds it in again.
            try (ExecutorService request = Executors.newSingleThreadExecutor()) {
                failures.add(request.submit(() -> assertThrows(AwsException.class, () -> create(name)).getErrorCode())
                        .get(30, TimeUnit.SECONDS));
            }
        }
        assertEquals(List.of("InvalidParameterValueException", "InvalidParameterValueException"), failures);

        upload("one");
        assertEquals("one", code(create("third")));
    }

    /** The package was opened by then, and other functions wait for it until it is closed. */
    @Test
    void anObjectThatCannotBeClosedHoldsUpNoOtherFunction() throws Exception {
        start("memory");
        upload("one");
        S3Service.ObjectRead read = s3.openObject(BUCKET, KEY, null);
        AtomicInteger closed = new AtomicInteger();
        InputStream closesOnce = new FilterInputStream(read.body()) {
            @Override
            public void close() throws IOException {
                if (closed.incrementAndGet() > 1) {
                    throw new IOException("closed again");
                }
            }
        };
        doReturn(new S3Service.ObjectRead(read.object(), closesOnce)).doCallRealMethod()
                .when(s3).openObject(BUCKET, KEY, null);

        assertThrows(AwsException.class, () -> create("first"));
        // On a thread of its own, as a lock lets the thread that holds it in again.
        try (ExecutorService request = Executors.newSingleThreadExecutor()) {
            assertEquals("one", code(request.submit(() -> create("second")).get(30, TimeUnit.SECONDS)));
        }
    }

    private byte[] upload(String content) throws IOException {
        byte[] zip = zip(content);
        s3.putObject(BUCKET, KEY, zip, "application/zip", Map.of());
        return zip;
    }

    private static byte[] zip(String content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (String name : List.of("index.js", "lib/deep/part.js")) {
                ZipEntry entry = new ZipEntry(name);
                // The time of writing would make two uploads of the same content differ.
                entry.setTimeLocal(LocalDateTime.of(2026, 1, 1, 0, 0));
                zip.putNextEntry(entry);
                zip.write(content.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private LambdaFunction create(String name) {
        return lambda.createFunction(REGION, new HashMap<>(Map.of("FunctionName", name, "Runtime", "nodejs22.x",
                "Role", "arn:aws:iam::" + ACCOUNT + ":role/any", "Handler", "index.handler",
                "Code", Map.of("S3Bucket", BUCKET, "S3Key", KEY))));
    }

    private static Path index(LambdaFunction function) {
        return Path.of(function.getCodeLocalPath(), "index.js");
    }

    private static String code(LambdaFunction function) throws IOException {
        return Files.readString(index(function));
    }

    /** How many packages are on disk. */
    private long packages() throws IOException {
        try (Stream<Path> packages = Files.list(directory.resolve("lambda").resolve(ACCOUNT).resolve("@packages"))) {
            return packages.count();
        }
    }

    /** How often a ZIP was unpacked, from memory or from disk. */
    private long extractions() {
        return mockingDetails(extractor).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("extractTo") && call.getArguments().length == 4).count();
    }
}
