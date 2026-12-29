package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaRuntimeManagementConfig;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class LambdaRuntimeManagementTest {

    static final String PIN = "arn:aws:lambda:us-east-1::runtime:owned-opaque-build";
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TypeReference<Map<String, LambdaFunction>> FUNCTIONS = new TypeReference<>() {};
    private static final TypeReference<Map<String, LambdaRuntimeManagementConfig>> SETTINGS = new TypeReference<>() {};
    @TempDir
    Path directory;

    @Test
    void arnlessLegacyRowsKeepAccountIsolationAndBytesAcrossSaveAndRead() throws Exception {
        String otherAccount = "222222222222";
        String logical = "lambda::" + REGION + "::legacy-no-arn::$LATEST";
        InMemoryStorage<String, LambdaFunction> raw = new InMemoryStorage<>();
        LambdaFunctionStore functions = store(raw);
        LambdaFunction one = function("legacy-no-arn", "$LATEST", ACCOUNT, REGION);
        LambdaFunction two = function("legacy-no-arn", "$LATEST", otherAccount, REGION);
        one.setFunctionArn(null);
        two.setFunctionArn(null);
        one.setDescription("default account");
        two.setDescription("other account");
        byte[] first = MAPPER.writeValueAsBytes(one);
        byte[] second = MAPPER.writeValueAsBytes(two);
        functions.save(REGION, one);
        functions.saveForAccount(otherAccount, REGION, two);
        assertSame(one, functions.getForAccount(ACCOUNT, REGION, "legacy-no-arn").orElseThrow());
        assertSame(two, functions.getForAccount(otherAccount, REGION, "legacy-no-arn").orElseThrow());
        assertEquals(Set.of(ACCOUNT + "/" + logical, otherAccount + "/" + logical), raw.keys());
        raw.put(logical, one);
        raw.delete(ACCOUNT + "/" + logical);
        Set<String> keys = raw.keys();
        assertTrue(functions.getReadOnlyForAccount(ACCOUNT, REGION, "legacy-no-arn", "$LATEST").isEmpty());
        assertTrue(functions.getReadOnlyForAccount(otherAccount, REGION, "legacy-no-arn", "$LATEST").isEmpty());
        assertEquals(keys, raw.keys());
        assertArrayEquals(first, MAPPER.writeValueAsBytes(raw.get(logical).orElseThrow()));
        assertArrayEquals(second, MAPPER.writeValueAsBytes(raw.get(otherAccount + "/" + logical).orElseThrow()));
        assertNull(one.getRuntimeManagementGeneration());
        assertNull(two.getRuntimeManagementGeneration());
    }

    @Test
    void ambientAndExplicitLegacySavesShareOnlyTheirActualAccountLock() {
        String otherAccount = "222222222222";
        InMemoryStorage<String, LambdaFunction> raw = new InMemoryStorage<>();
        List<Object> acquired = new ArrayList<>();
        LambdaFunctionStore functions = new LambdaFunctionStore(
                new AccountAwareStorageBackend<>(raw, null, ACCOUNT)) {
            @Override
            Object lockForConcurrencyOp(String key) {
                Object monitor = super.lockForConcurrencyOp(key);
                acquired.add(monitor);
                return monitor;
            }
        };
        LambdaFunction one = function("missing-owner-metadata", "$LATEST", ACCOUNT, REGION);
        LambdaFunction two = function("missing-owner-metadata", "$LATEST", otherAccount, REGION);
        one.setFunctionArn(null);
        one.setAccountId(null);
        two.setFunctionArn(null);
        two.setAccountId(null);
        functions.save(REGION, one);
        functions.saveForAccount(ACCOUNT, REGION, one);
        functions.saveForAccount(otherAccount, REGION, two);
        assertEquals(3, acquired.size());
        assertSame(acquired.get(0), acquired.get(1));
        assertNotSame(acquired.get(1), acquired.get(2));
        String logical = "/lambda::" + REGION + "::missing-owner-metadata::$LATEST";
        assertSame(one, raw.get(ACCOUNT + logical).orElseThrow());
        assertSame(two, raw.get(otherAccount + logical).orElseThrow());
        assertNull(one.getFunctionArn());
        assertNull(one.getAccountId());
        assertNull(one.getRuntimeManagementGeneration());
        assertNull(two.getRuntimeManagementGeneration());
    }

    @Test
    void ordinarySavesOfValidArnsKeepTheCanonicalFunctionLock() {
        AtomicReference<LambdaFunctionStore> owner = new AtomicReference<>();
        AtomicInteger writes = new AtomicInteger();
        InMemoryStorage<String, LambdaFunction> raw = new InMemoryStorage<>() {
            @Override
            public void put(String key, LambdaFunction value) {
                assertTrue(Thread.holdsLock(owner.get().lockForConcurrencyOp(value.getFunctionArn())));
                writes.incrementAndGet();
                super.put(key, value);
            }
        };
        LambdaFunctionStore functions = store(raw);
        owner.set(functions);
        LambdaFunction valid = function("canonical", "$LATEST", ACCOUNT, REGION);
        functions.create(REGION, valid);
        functions.save(REGION, valid);
        functions.saveForAccount(ACCOUNT, REGION, valid);
        assertEquals(2, writes.get());
    }

    @Test
    void theFileOfAnEarlierVersionMovesIntoTheRecords() {
        String otherAccount = "222222222222";
        AccountAwareStorageBackend<LambdaFunction> functions = functionsFile();
        LambdaFunctionStore store = new LambdaFunctionStore(functions);
        store.create(REGION, function("moved", "$LATEST", ACCOUNT, REGION));
        LambdaFunction captured = function("moved", "1", ACCOUNT, REGION);
        captured.setUpdateRuntimeOn("FunctionUpdate");
        store.save(REGION, captured);
        LambdaFunction second = function("moved", "2", ACCOUNT, REGION);
        second.setUpdateRuntimeOn("FunctionUpdate");
        store.save(REGION, second);
        store.create(REGION, function("untouched", "$LATEST", ACCOUNT, REGION));
        LambdaFunction foreign = function("moved", "$LATEST", otherAccount, REGION);
        foreign.setRuntimeManagementGeneration("of-the-other-account");
        functions.putForAccount(otherAccount, "lambda::us-east-1::moved::$LATEST", foreign);
        String prefix = "runtime::us-east-1::" + store.get(REGION, "moved").orElseThrow()
                .getRuntimeManagementGeneration() + "::";
        AccountAwareStorageBackend<LambdaRuntimeManagementConfig> settings = settingsFile();
        settings.putAllDurablyForAccount(ACCOUNT, Map.of(
                prefix + "$LATEST", new LambdaRuntimeManagementConfig("Manual", PIN),
                prefix + "1", new LambdaRuntimeManagementConfig("Auto", null),
                prefix + "7", new LambdaRuntimeManagementConfig("Manual", PIN),
                "runtime::us-east-1::of-a-deleted-function::$LATEST",
                new LambdaRuntimeManagementConfig("Manual", PIN)));
        settings.putAllDurablyForAccount(otherAccount, Map.of("runtime::us-east-1::of-the-other-account::$LATEST",
                new LambdaRuntimeManagementConfig("FunctionUpdate", null)));

        LambdaFunctionStore.moveRuntimeManagement(settingsFile(), functionsFile());

        AccountAwareStorageBackend<LambdaFunction> reloaded = functionsFile();
        assertEquals(Set.of("moved::$LATEST Manual " + PIN, "moved::1 Auto null", "moved::2 FunctionUpdate null",
                        "untouched::$LATEST null null"),
                reloaded.scanForAccount(ACCOUNT, key -> true).stream()
                        .map(LambdaRuntimeManagementTest::setting).collect(Collectors.toSet()));
        assertEquals(List.of("moved::$LATEST FunctionUpdate null"),
                reloaded.scanForAccount(otherAccount, key -> true).stream()
                        .map(LambdaRuntimeManagementTest::setting).toList());
        assertTrue(settingsFile().isEmptyInAllAccounts());
    }

    @ParameterizedTest
    @ValueSource(strings = {"one", ACCOUNT + ":function:one", "function:one", "one:$LATEST", ACCOUNT + ":one",
            REGION + ":" + ACCOUNT + ":one",
            "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:one"})
    void everyReferenceSelectsTheSameFunction(String reference) {
        LambdaService lambda = lambdaWithFunctions();
        lambda.putRuntimeManagementConfig(REGION, reference, null, "Manual", PIN);
        assertEquals("one::$LATEST Manual " + PIN,
                setting(lambda.getRuntimeManagementConfig(REGION, "one", "$LATEST")));
        assertEquals("one::1 null null", setting(lambda.getRuntimeManagementConfig(REGION, "one", "1")));
        assertEquals("two::$LATEST null null", setting(lambda.getRuntimeManagementConfig(REGION, "two", null)));
    }

    @Test
    void latestAndVersionSettingsAreIndependent() {
        LambdaService lambda = lambdaWithFunctions();
        lambda.putRuntimeManagementConfig(REGION, "one", null, "Manual", PIN);
        lambda.putRuntimeManagementConfig(REGION, "one", "1", "FunctionUpdate", null);
        assertEquals("one::$LATEST Manual " + PIN, setting(lambda.getRuntimeManagementConfig(REGION, "one", null)));
        assertEquals("one::1 FunctionUpdate null", setting(lambda.getRuntimeManagementConfig(REGION, "one:1", null)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Auto", "FunctionUpdate"})
    void nonManualAcceptsValidSuppliedPinAndClearsIt(String mode) {
        LambdaService lambda = lambdaWithFunctions();
        lambda.putRuntimeManagementConfig(REGION, "one", null, "Manual", PIN);
        lambda.putRuntimeManagementConfig(REGION, "one", null, mode, PIN);
        assertEquals("one::$LATEST " + mode + " null", setting(lambda.getRuntimeManagementConfig(REGION, "one", null)));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            ,
            manual,
            Manual,
            Manual, bad
            Auto,   bad
            """)
    void invalidRequestsLeaveTheStoredPinUnchanged(String mode, String pin) {
        LambdaService lambda = lambdaWithFunctions();
        lambda.putRuntimeManagementConfig(REGION, "one", null, "Manual", PIN);
        assertThrows(AwsException.class, () -> lambda.putRuntimeManagementConfig(REGION, "one", null, mode, pin));
        assertEquals("one::$LATEST Manual " + PIN, setting(lambda.getRuntimeManagementConfig(REGION, "one", null)));
    }

    @Test
    void runtimeArnBoundsAndOpaqueSuffixAreModeled() {
        LambdaService lambda = lambdaWithFunctions();
        String prefix = "arn:aws:lambda:us-east-1::runtime:";
        String longest = prefix + "x".repeat(2048 - prefix.length());
        lambda.putRuntimeManagementConfig(REGION, "one", null, "Manual", longest);
        assertThrows(AwsException.class,
                () -> lambda.putRuntimeManagementConfig(REGION, "one", null, "Manual", longest + "x"));
        assertEquals(longest, lambda.getRuntimeManagementConfig(REGION, "one", null).getRuntimeVersionArn());
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            one,       bad/qualifier, InvalidParameterValueException
            one,       bad.qualifier, InvalidParameterValueException
            one:1,     2,             InvalidParameterValueException
            arn:foo,   ,              ResourceNotFoundException
            missing,   ,              ResourceNotFoundException
            one:99,    ,              ResourceNotFoundException
            one:gone,  ,              ResourceNotFoundException
            one:$LATEST.PUBLISHED, ,  InvalidParameterValueException
            111111111111:function:one, , ResourceNotFoundException
            arn:aws:lambda:us-west-2:000000000000:function:one, , ResourceNotFoundException
            us-west-2:000000000000:one, , ResourceNotFoundException
            arn:aws-cn:lambda:us-east-1:000000000000:function:one, , ResourceNotFoundException
            """)
    void aReferenceToNothingOfTheCallersReachesNoSetting(String reference, String qualifier, String code) {
        LambdaService lambda = lambdaWithFunctions();
        lambda.putRuntimeManagementConfig(REGION, "one", null, "Manual", PIN);
        assertEquals(code, assertThrows(AwsException.class,
                () -> lambda.getRuntimeManagementConfig(REGION, reference, qualifier)).getErrorCode());
        assertEquals(code, assertThrows(AwsException.class,
                () -> lambda.putRuntimeManagementConfig(REGION, reference, qualifier, "Auto", null)).getErrorCode());
        assertEquals("one::$LATEST Manual " + PIN, setting(lambda.getRuntimeManagementConfig(REGION, "one", null)));
    }

    @Test
    void overlongReferencesAreRefused() {
        LambdaService lambda = lambdaWithFunctions();
        assertThrows(AwsException.class, () -> lambda.getRuntimeManagementConfig(REGION, "one", "x".repeat(129)));
        assertThrows(AwsException.class, () -> lambda.getRuntimeManagementConfig(REGION, "x".repeat(65), null));
        assertThrows(AwsException.class, () -> lambda.getRuntimeManagementConfig(REGION, "x".repeat(257), null));
    }

    @Test
    void aStaleWriterCannotBringADeletedFunctionBack() {
        LambdaFunctionStore functions = store(new InMemoryStorage<>());
        LambdaFunction old = function("same", "$LATEST", ACCOUNT, REGION);
        functions.create(REGION, old);
        old.setUpdateRuntimeOn("Manual");
        Object retainedLock = functions.lockForConcurrencyOp(old.getFunctionArn());
        functions.delete(REGION, "same");
        assertThrows(AwsException.class, () -> functions.save(REGION, old));
        assertThrows(AwsException.class, () -> functions.saveForAccount(ACCOUNT, REGION, old));
        LambdaFunction fresh = function("same", "$LATEST", ACCOUNT, REGION);
        functions.create(REGION, fresh);
        assertThrows(AwsException.class, () -> functions.save(REGION, old));
        assertThrows(AwsException.class, () -> functions.saveForAccount(ACCOUNT, REGION, old));
        assertSame(fresh, functions.get(REGION, "same").orElseThrow());
        assertSame(retainedLock, functions.lockForConcurrencyOp(fresh.getFunctionArn()));
        assertNull(fresh.getUpdateRuntimeOn());
    }

    @Test
    void aPublishedVersionKeepsTheSettingItWasPublishedWith() {
        LambdaFunctionStore functions = store(new InMemoryStorage<>());
        LambdaService lambda = lambda(functions);
        LambdaFunction latest = function("published", "$LATEST", ACCOUNT, REGION);
        latest.setRevisionId("first");
        functions.create(REGION, latest);
        lambda.putRuntimeManagementConfig(REGION, "published", null, "Manual", PIN);
        String version = lambda.publishVersion(REGION, "published", null).getVersion();
        assertEquals("published::1 Manual " + PIN,
                setting(lambda.getRuntimeManagementConfig(REGION, "published", version)));
        lambda.putRuntimeManagementConfig(REGION, "published", version, "FunctionUpdate", null);
        lambda.deleteVersion(REGION, "published", version);
        assertThrows(AwsException.class, () -> lambda.getRuntimeManagementConfig(REGION, "published", version));
        assertEquals("published::$LATEST Manual " + PIN,
                setting(lambda.getRuntimeManagementConfig(REGION, "published", null)));
    }

    @Test
    void settingsAndOrdinaryConfigurationWritersPreserveEachOthersFields() throws Exception {
        LambdaFunctionStore functions = store(new InMemoryStorage<>());
        LambdaFunction latest = function("concurrent", "$LATEST", ACCOUNT, REGION);
        latest.setDescription("before");
        latest.setRuntime("nodejs20.x");
        latest.setHandler("index.handler");
        functions.create(REGION, latest);
        LambdaService lambda = lambda(functions);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> settings = executor.submit(() -> {
                start.await();
                for (int i = 0; i < 25; i++) {
                    lambda.putRuntimeManagementConfig(REGION, "concurrent", null, "Manual", PIN);
                }
                return null;
            });
            Future<?> configuration = executor.submit(() -> {
                start.await();
                for (int i = 0; i < 25; i++) {
                    lambda.updateFunctionConfiguration(REGION, "concurrent", Map.of("Description", "changed-" + i));
                }
                return null;
            });
            start.countDown();
            settings.get(30, TimeUnit.SECONDS);
            configuration.get(30, TimeUnit.SECONDS);
        }
        assertSame(latest, functions.get(REGION, "concurrent").orElseThrow());
        assertEquals("changed-24", latest.getDescription());
        assertEquals(PIN, latest.getRuntimeVersionArn());
    }

    private LambdaService lambda(LambdaFunctionStore functions) {
        return new LambdaService(functions, mock(WarmPool.class), new CodeStore(directory.resolve("code")),
                new ZipExtractor(), new RegionResolver(REGION, ACCOUNT));
    }

    private LambdaService lambdaWithFunctions() {
        LambdaFunctionStore functions = store(new InMemoryStorage<>());
        functions.create(REGION, function("one", "$LATEST", ACCOUNT, REGION));
        functions.create(REGION, function("two", "$LATEST", ACCOUNT, REGION));
        functions.save(REGION, function("one", "1", ACCOUNT, REGION));
        return lambda(functions);
    }

    private static String setting(LambdaFunction function) {
        return function.getFunctionName() + "::" + function.getVersion() + " " + function.getUpdateRuntimeOn() + " "
                + function.getRuntimeVersionArn();
    }

    private AccountAwareStorageBackend<LambdaFunction> functionsFile() {
        PersistentStorage<String, LambdaFunction> file =
                new PersistentStorage<>(directory.resolve("functions.json"), FUNCTIONS);
        file.load();
        return new AccountAwareStorageBackend<>(file, null, ACCOUNT);
    }

    private AccountAwareStorageBackend<LambdaRuntimeManagementConfig> settingsFile() {
        PersistentStorage<String, LambdaRuntimeManagementConfig> file =
                new PersistentStorage<>(directory.resolve("settings.json"), SETTINGS);
        file.load();
        return new AccountAwareStorageBackend<>(file, null, ACCOUNT);
    }

    private static LambdaFunctionStore store(StorageBackend<String, LambdaFunction> functions) {
        return new LambdaFunctionStore(new AccountAwareStorageBackend<>(functions, null, ACCOUNT));
    }

    static LambdaFunction function(String name, String version, String account, String region) {
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName(name);
        function.setVersion(version);
        function.setAccountId(account);
        function.setFunctionArn(AwsArnUtils.Arn.of("lambda", region, account,
                "function:" + name + ("$LATEST".equals(version) ? "" : ":" + version)).toString());
        function.setRole(AwsArnUtils.Arn.global(AwsArnUtils.parse(function.getFunctionArn()).partition(),
                "iam", account, "role/runtime-test").toString());
        return function;
    }
}
