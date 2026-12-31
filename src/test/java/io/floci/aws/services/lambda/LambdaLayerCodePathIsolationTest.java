package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ThreadStates;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Answers;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LambdaLayerCodePathIsolationTest {

    private static final String LAYER_NAME = "shared-layer";
    private static final Caller CALLER = Caller.signer("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE");

    @Test
    void sameLayerVersionInDifferentRegionsUsesDifferentCodePaths(@TempDir Path baseDir) throws Exception {
        LambdaLayerStore store = new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111"));
        LambdaLayerService service = serviceFor(baseDir, "111111111111", store);

        LambdaLayerVersion east = service.publishLayerVersion("us-east-1", LAYER_NAME, request("east"), null);
        LambdaLayerVersion west = service.publishLayerVersion("eu-west-1", LAYER_NAME, request("west"), null);

        assertNotEquals(east.getCodeLocalPath(), west.getCodeLocalPath());
        assertEqualsContent(east.getCodeLocalPath(), "east");
        assertEqualsContent(west.getCodeLocalPath(), "west");
    }

    @Test
    void sameLayerVersionInDifferentAccountsUsesDifferentCodePaths(@TempDir Path baseDir) throws Exception {
        LambdaLayerVersion accountA = publish(serviceFor(baseDir, "111111111111"), "A");
        LambdaLayerVersion accountB = publish(serviceFor(baseDir, "222222222222"), "B");

        assertNotEquals(accountA.getCodeLocalPath(), accountB.getCodeLocalPath());
        assertEqualsContent(accountA.getCodeLocalPath(), "A");
        assertEqualsContent(accountB.getCodeLocalPath(), "B");
    }

    @Test
    void dotSegmentsInAccountAndRegionCannotEscapeTheirDirectories(@TempDir Path baseDir) throws Exception {
        LambdaLayerStore store = new LambdaLayerStore(AccountAwareStorageBackend.inMemory(".."));
        LambdaLayerVersion layer = serviceFor(baseDir, "..", store)
                .publishLayerVersion("..", "../" + LAYER_NAME, request("dots"), null);

        Path layerRoot = baseDir.resolve("layers").toAbsolutePath().normalize();
        Path extracted = Path.of(layer.getCodeLocalPath()).toAbsolutePath().normalize();
        assertTrue(extracted.startsWith(layerRoot), "extracted path escaped layer root: " + extracted);
        Path relative = layerRoot.relativize(extracted);
        assertEquals(4, relative.getNameCount(), "expected layers/<account>/<region>/<layer>/<version>: " + relative);
        relative.forEach(segment -> assertNotEquals("..", segment.toString(), "path segment escaped: " + relative));
        assertEqualsContent(layer.getCodeLocalPath(), "dots");
    }

    @Test
    void allDotPathSegmentsUseTheSameSafePlaceholderAsCodeStore(@TempDir Path baseDir) throws Exception {
        LambdaLayerVersion layer = serviceFor(baseDir, "...")
                .publishLayerVersion("...", "...", request("dots"), null);

        assertEquals(baseDir.resolve("layers/_/_/_/1").toAbsolutePath().normalize(),
                Path.of(layer.getCodeLocalPath()).toAbsolutePath().normalize());
    }

    @Test
    void deletingLayerVersionInOneRegionKeepsTheOtherRegionsCode(@TempDir Path baseDir) throws Exception {
        LambdaLayerStore store = new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111"));
        LambdaLayerService service = serviceFor(baseDir, "111111111111", store);
        LambdaLayerVersion east = service.publishLayerVersion("us-east-1", LAYER_NAME, request("east"), null);
        LambdaLayerVersion west = service.publishLayerVersion("eu-west-1", LAYER_NAME, request("west"), null);

        service.deleteLayerVersion("us-east-1", LAYER_NAME, east.getVersion());

        assertFalse(Files.exists(Path.of(east.getCodeLocalPath())));
        assertEqualsContent(west.getCodeLocalPath(), "west");
    }

    @Test
    void deletingLayerVersionInOneAccountKeepsTheOtherAccountsCode(@TempDir Path baseDir) throws Exception {
        LambdaLayerService serviceA = serviceFor(baseDir, "111111111111");
        LambdaLayerService serviceB = serviceFor(baseDir, "222222222222");
        LambdaLayerVersion accountA = publish(serviceA, "A");
        LambdaLayerVersion accountB = publish(serviceB, "B");

        serviceA.deleteLayerVersion("us-east-1", LAYER_NAME, accountA.getVersion());

        assertFalse(Files.exists(Path.of(accountA.getCodeLocalPath())));
        assertEqualsContent(accountB.getCodeLocalPath(), "B");
    }

    // Catches: a run in memory that writes over, or deletes, the content of the layer versions another run kept. It can
    // have their records too, as seeds.
    @Test
    void aRunInMemoryLeavesTheContentAnotherRunKept(@TempDir Path baseDir) throws Exception {
        LambdaLayerStore store = new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111"));
        LambdaLayerVersion kept = publish(serviceFor(baseDir, "111111111111", store), "kept");

        LambdaLayerService fresh = inMemory(baseDir, "111111111111",
                new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111")));
        LambdaLayerVersion own = publish(fresh, "memory");
        assertEqualsContent(own.getCodeLocalPath(), "memory");
        fresh.deleteLayerVersion("us-east-1", LAYER_NAME, own.getVersion());
        fresh.purgeAccount("111111111111");
        inMemory(baseDir, "111111111111", store)
                .deleteLayerVersion("us-east-1", LAYER_NAME, kept.getVersion());

        assertEquals(kept.getVersion(), own.getVersion());
        assertFalse(Files.exists(Path.of(own.getCodeLocalPath())));
        assertEqualsContent(kept.getCodeLocalPath(), "kept");
    }

    // Catches: files kept without their record, or thrown away with the run while the record stays.
    @ParameterizedTest
    @ResourceLock(ParallelLocks.CONFIG_MAPPING)
    @CsvSource({"memory, persistent, true", "persistent, memory, false"})
    void filesGoWhereLambdasOwnStorageModePutsTheirRecords(String mode, String lambdaMode, boolean kept,
                                                           @TempDir Path directory) throws Exception {
        Path codePath = directory.resolve("code");
        EmulatorConfig config = new SmallRyeConfigBuilder()
                .withSources(new PropertiesConfigSource(Map.of("floci.storage.mode", mode,
                        "floci.storage.services.lambda.mode", lambdaMode,
                        "floci.storage.persistent-path", directory.toString(),
                        "floci.services.lambda.code-path", codePath.toString()), "storage modes", 300))
                .withMapping(EmulatorConfig.class)
                .build().getConfigMapping(EmulatorConfig.class);
        ServiceConfigAccess modes = new ServiceConfigAccess(new ResolvedServiceCatalog(config), config);
        RegionResolver regions = new RegionResolver("us-east-1", "111111111111");
        StorageFactory storage = new StorageFactory(config, modes);
        LambdaLayerVersion layer = publish(new LambdaLayerService(new LambdaLayerStore(storage),
                new LambdaFunctionStore(storage), new ZipExtractor(), config, regions, null, null, null, modes),
                "content");
        storage.shutdownAll();
        StorageFactory restarted = new StorageFactory(config, modes);
        boolean recorded = new LambdaLayerStore(restarted).get("us-east-1", LAYER_NAME, layer.getVersion()).isPresent();
        restarted.shutdownAll();

        assertEquals(kept, recorded);
        Path root = kept ? codePath : codePath.resolve("@memory");
        assertTrue(Path.of(layer.getCodeLocalPath()).startsWith(kept ? root.resolve("layers") : root));
        assertTrue(new CodeStore(config, null, modes).getCodePath("111111111111", "us-east-1", "function")
                .startsWith(kept ? root.resolve("111111111111") : root));
    }

    @Test
    void restartedServiceUsesThePersistedCodePath(@TempDir Path baseDir) throws Exception {
        LambdaLayerStore store = new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111"));
        LambdaLayerVersion published = publish(serviceFor(baseDir, "111111111111", store), "persisted");

        LambdaLayerVersion restored = serviceFor(baseDir, "111111111111", store)
                .getLayerVersion("us-east-1", LAYER_NAME, published.getVersion());

        assertEquals(published.getCodeLocalPath(), restored.getCodeLocalPath());
        assertEqualsContent(restored.getCodeLocalPath(), "persisted");
    }

    @Test
    void publishLayerVersionRejectsBareStringCompatibilityLists(@TempDir Path baseDir) throws Exception {
        // Catches: a non-list CompatibleRuntimes/CompatibleArchitectures being ignored instead of rejected
        LambdaLayerService service = serviceFor(baseDir, "111111111111");
        Map<String, Object> runtimes = Map.of("Content", Map.of("ZipFile", zipBase64("r")),
                "CompatibleRuntimes", "python3.12");
        Map<String, Object> architectures = Map.of("Content", Map.of("ZipFile", zipBase64("a")),
                "CompatibleArchitectures", "x86_64");

        AwsException badRuntimes = assertThrows(AwsException.class,
                () -> service.publishLayerVersion("us-east-1", LAYER_NAME, runtimes, null));
        AwsException badArchitectures = assertThrows(AwsException.class,
                () -> service.publishLayerVersion("us-east-1", LAYER_NAME, architectures, null));

        assertEquals("SerializationException", badRuntimes.getErrorCode());
        assertEquals("SerializationException", badArchitectures.getErrorCode());
    }

    // Catches: the content of a closed account's layers staying on disk, or another account's going with it.
    @Test
    void aPurgedAccountLeavesNoLayerContent(@TempDir Path baseDir) throws Exception {
        LambdaLayerService service = serviceFor(baseDir, "111111111111");
        LambdaLayerVersion closed = publish(service, "A");
        LambdaLayerVersion other = publish(serviceFor(baseDir, "222222222222"), "B");

        service.purgeAccount("111111111111");
        service.purgeAccount("111111111111");

        assertFalse(Files.exists(Path.of(closed.getCodeLocalPath())));
        assertFalse(Files.exists(baseDir.resolve("layers").resolve("111111111111")));
        assertEqualsContent(other.getCodeLocalPath(), "B");
    }

    /** A layer that an earlier Floci published, whose highest version is deleted, and a function that has version 1. */
    @Test
    void whatAFunctionHasOfADeletedLayerAndTheNumbersOutliveARestart(@TempDir Path baseDir) throws Exception {
        LambdaLayerStore store = new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111"));
        LambdaFunctionStore functions = new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>());
        LambdaLayerService before = serviceFor(baseDir, "111111111111", store, functions, null, null);
        LambdaLayerVersion first = publish(before, "first");
        LambdaLayerVersion second = publish(before, "second");
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("fn");
        function.setFunctionArn("arn:aws:lambda:us-east-1:111111111111:function:fn");
        function.setLayers(List.of(first.getLayerVersionArn()));
        functions.save("us-east-1", function);
        before.deleteLayerVersion("us-east-1", LAYER_NAME, first.getVersion());
        before.deleteLayerVersion("us-east-1", LAYER_NAME, second.getVersion());

        LambdaLayerService service = serviceFor(baseDir, "111111111111", store, functions, null, null);

        assertEquals(3, publish(service, "third").getVersion());
        assertFalse(Files.exists(Path.of(second.getCodeLocalPath())));
        assertEqualsContent(service.resolveLayerByArnForAccount(first.getLayerVersionArn(), "111111111111", "us-east-1")
                .getCodeLocalPath(), "first");
        service.release(function.getLayers(), "111111111111", "us-east-1");
        assertTrue(Files.exists(Path.of(first.getCodeLocalPath())), "the function has it");
        functions.delete("us-east-1", "fn");
        service.release(function.getLayers(), "111111111111", "us-east-1");
        assertFalse(Files.exists(Path.of(first.getCodeLocalPath())));
        assertNull(service.resolveLayerByArnForAccount(first.getLayerVersionArn(), "111111111111", "us-east-1"));
    }

    /** The deletion of the layer version still sees the function, which then lets go of it before it is marked deleted. */
    @Test
    void aLayerVersionGoesWithTheLastFunctionThatIsDeletedAtTheSameTime(@TempDir Path baseDir) throws Exception {
        AtomicReference<LambdaLayerService> service = new AtomicReference<>();
        AtomicReference<Thread> release = new AtomicReference<>();
        LambdaFunction function = new LambdaFunction();
        LambdaFunctionStore functions = new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>()) {
            @Override
            public List<LambdaFunction> listAll() {
                List<LambdaFunction> seen = super.listAll();
                Thread releasing = new Thread(() -> service.get().release(function.getLayers(), "111111111111", "us-east-1"));
                if (release.compareAndSet(null, releasing)) {
                    delete("us-east-1", "fn");
                    releasing.start();
                    ThreadStates.awaitBlockedOrTerminated(releasing, Duration.ofSeconds(10),
                            "the function lets go of its layer version");
                }
                return seen;
            }
        };
        service.set(serviceFor(baseDir, "111111111111",
                new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111")), functions, null, null));
        LambdaLayerVersion layer = publish(service.get(), "layer");
        function.setFunctionName("fn");
        function.setFunctionArn("arn:aws:lambda:us-east-1:111111111111:function:fn");
        function.setLayers(List.of(layer.getLayerVersionArn()));
        functions.save("us-east-1", function);

        service.get().deleteLayerVersion("us-east-1", LAYER_NAME, layer.getVersion());

        release.get().join(TimeUnit.SECONDS.toMillis(10));
        assertFalse(Files.exists(Path.of(layer.getCodeLocalPath())));
        assertNull(service.get().resolveLayerByArnForAccount(layer.getLayerVersionArn(), "111111111111", "us-east-1"));
    }

    private static LambdaLayerVersion publish(LambdaLayerService service, String content) throws Exception {
        return service.publishLayerVersion("us-east-1", LAYER_NAME, request(content), null);
    }

    private static LambdaLayerService serviceFor(Path baseDir, String account) {
        return serviceFor(baseDir, account, new LambdaLayerStore(AccountAwareStorageBackend.inMemory(account)));
    }

    @Test
    void publishLayerVersion_licenseInfoLongerThan512_isRejected(@TempDir Path baseDir) throws Exception {
        // Catches: PublishLayerVersion storing a LicenseInfo over the model's 512-character maximum
        LambdaLayerService service = serviceFor(baseDir, "111111111111",
                new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111")));
        Map<String, Object> request = Map.of("Content", Map.of("ZipFile", zipBase64("layer")),
                "LicenseInfo", "l".repeat(513));

        AwsException error = assertThrows(AwsException.class,
                () -> service.publishLayerVersion("us-east-1", LAYER_NAME, request, null));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("1 validation error detected: Value at 'licenseInfo' failed to satisfy constraint: "
                + "Member must have length less than or equal to 512", error.getMessage());
    }

    @Test
    void anArchiveInS3IsReadInTheVersionTheRequestNamesAsItsCaller(@TempDir Path baseDir) throws Exception {
        // Catches: resolveLayerContent ignoring S3ObjectVersion and fetching the latest object, or its caller.
        S3Service s3Service = mock(S3Service.class);
        byte[] zip = zipBytes("archive");
        when(s3Service.openObject(eq("layers"), eq("code.zip"), any())).thenAnswer(call ->
                new S3Service.ObjectRead(inMemoryObject(zip), new ByteArrayInputStream(zip)));
        IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
        when(enforcement.enforces()).thenReturn(true);
        when(s3Service.bucketPartition("layers")).thenReturn("aws");
        LambdaLayerService service = serviceFor(baseDir, "111111111111",
                new LambdaLayerStore(AccountAwareStorageBackend.inMemory("111111111111")), s3Service, enforcement);
        Map<String, Object> pinned = Map.of("Content",
                Map.of("S3Bucket", "layers", "S3Key", "code.zip", "S3ObjectVersion", "v1"));
        Map<String, Object> latest = Map.of("Content", Map.of("S3Bucket", "layers", "S3Key", "code.zip"));

        assertEqualsContent(service.publishLayerVersion("us-east-1", LAYER_NAME, pinned, CALLER).getCodeLocalPath(),
                "archive");
        verify(s3Service).openObject("layers", "code.zip", "v1");
        verify(enforcement).authorizeDelegatedResource(eq("s3:GetObjectVersion"), any(), any());

        service.publishLayerVersion("us-east-1", LAYER_NAME, latest, CALLER);
        verify(s3Service).openObject("layers", "code.zip", null);
        verify(enforcement, times(2)).authorizeDelegatedResource(eq("s3:GetObject"), any(), any());

        assertThrows(AwsException.class, () -> service.publishLayerVersion("us-east-1", LAYER_NAME, latest, null));
        verify(s3Service, times(2)).openObject(any(), any(), any());
    }

    private static LambdaLayerService serviceFor(Path baseDir, String account, LambdaLayerStore store) {
        return serviceFor(baseDir, account, store, null, null);
    }

    private static LambdaLayerService serviceFor(Path baseDir, String account, LambdaLayerStore store,
                                                 S3Service s3Service, IamEnforcementFilter enforcement) {
        return serviceFor(baseDir, account, store, new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>()),
                s3Service, enforcement);
    }

    private static LambdaLayerService serviceFor(Path baseDir, String account, LambdaLayerStore store,
                                                 LambdaFunctionStore functions, S3Service s3Service,
                                                 IamEnforcementFilter enforcement) {
        RegionResolver regions = new RegionResolver("us-east-1", account);
        return new LambdaLayerService(store, functions, new ZipExtractor(), config(baseDir), regions, s3Service,
                new LambdaPackageAccess(enforcement, null, mock(IamConditionContextResolver.class), s3Service,
                        regions));
    }

    private static LambdaLayerService inMemory(Path baseDir, String account, LambdaLayerStore store) {
        ServiceConfigAccess memory = mock(ServiceConfigAccess.class);
        when(memory.storageMode("lambda")).thenReturn("memory");
        return new LambdaLayerService(store, new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>()),
                new ZipExtractor(), config(baseDir), new RegionResolver("us-east-1", account), null, null, null,
                memory);
    }

    private static EmulatorConfig config(Path baseDir) {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().lambda().codePath()).thenReturn(baseDir.toString());
        when(config.services().lambda().zipMaxEntries()).thenReturn(100_000);
        when(config.services().lambda().executor()).thenReturn("docker");
        return config;
    }

    private static S3Object inMemoryObject(byte[] data) {
        S3Object object = mock(S3Object.class);
        when(object.getData()).thenReturn(data);
        return object;
    }

    private static Map<String, Object> request(String content) throws Exception {
        return Map.of("Content", Map.of("ZipFile", zipBase64(content)));
    }

    private static String zipBase64(String content) throws Exception {
        return Base64.getEncoder().encodeToString(zipBytes(content));
    }

    private static byte[] zipBytes(String content) {
        return LambdaCodeFixtures.nodeJsZip(content);
    }

    private static void assertEqualsContent(String path, String expected) throws Exception {
        assertEquals(expected, Files.readString(Path.of(path).resolve("index.js")));
    }
}
