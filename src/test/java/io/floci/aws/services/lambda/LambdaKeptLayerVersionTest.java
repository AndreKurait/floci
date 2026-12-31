package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.testing.StorageFactories;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Answers;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static io.floci.aws.services.lambda.LambdaLayerFixtures.layer;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A layer version that another account shared with a function stays with that function when its owner deletes the
 * version or takes the permission back: "any Event Function that already references the deleted layer version
 * continues to run with that layer content" (Lambda Developer Guide, "Deleting a layer version") and "Event Functions
 * that already use the layer version can continue to use it" ("Providing access to layers"). The version is gone to
 * every request, and goes with the last function that has it, wherever that function is, or with the account of
 * either side when it is closed.
 */
class LambdaKeptLayerVersionTest {

    private static final String OWNER = "111111111111";
    private static final String HOLDER = "222222222222";
    private static final String OTHER = "333333333333";
    private static final String REGION = "us-east-1";
    private static final String NAME = "shared";
    private static final String ARN = "arn:aws:lambda:" + REGION + ":" + OWNER + ":layer:" + NAME + ":1";

    @TempDir
    Path baseDir;

    private final InMemoryStorage<String, LambdaLayerVersion> layerRecords = new InMemoryStorage<>();
    private final InMemoryStorage<String, Long> deletedNumbers = new InMemoryStorage<>();
    private LambdaFunctionStore functions;
    private LambdaLayerStore ownerStore;
    private LambdaLayerService ownerService;
    private LambdaLayerService holderService;
    private LambdaLayerPolicyService policies;
    private Path content;

    @BeforeEach
    void setUp() throws IOException {
        ownerStore = storeOf(layerRecords, deletedNumbers, OWNER);
        LambdaLayerStore holderStore = storeOf(layerRecords, deletedNumbers, HOLDER);
        functions = new LambdaFunctionStore(AccountAwareStorageBackend.inMemory(HOLDER));
        ownerService = serviceFor(ownerStore, OWNER, functions);
        holderService = serviceFor(holderStore, HOLDER, functions);
        policies = new LambdaLayerPolicyService(ownerService, ownerStore, new RegionResolver(REGION, OWNER),
                JacksonConfig.jsonMapper());
        content = publishedContent(OWNER, "1");
        LambdaLayerVersion version = layer(OWNER, REGION, NAME, 1);
        version.setCodeLocalPath(content.toString());
        ownerStore.save(REGION, version);
    }

    @Test
    void aVersionItsOwnerDeletesStaysWithTheFunctionOfTheAccountItWasSharedWith() {
        shareWith(HOLDER);
        hold(HOLDER, "fn");

        ownerService.deleteLayerVersion(REGION, NAME, 1);

        LambdaLayerVersion kept = holderService.resolveLayerByArnForAccount(ARN, HOLDER, REGION);
        assertNotNull(kept);
        assertEquals(content.toString(), kept.getCodeLocalPath());
        assertTrue(Files.exists(content), "the content the function runs with");
        assertEquals(List.of(HOLDER), kept.getKeptForAccounts());
    }

    @Test
    void aDeletedVersionIsGoneToEveryRequestAlsoOfTheAccountItWasSharedWith() {
        shareWith(HOLDER);
        hold(HOLDER, "fn");
        assertNotNull(holderService.getLayerVersionByArn(ARN), "shared with the account before the deletion");

        ownerService.deleteLayerVersion(REGION, NAME, 1);

        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> holderService.getLayerVersionByArn(ARN)).getErrorCode());
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> ownerService.getLayerVersion(REGION, NAME, 1)).getErrorCode());
        assertTrue(ownerStore.get(REGION, NAME, 1).isEmpty());
        assertTrue(ownerStore.listVersions(REGION, NAME).isEmpty());
        assertTrue(ownerStore.listAllVersions(REGION).isEmpty());
    }

    @Test
    void aVersionStaysWithTheFunctionsThatHaveItWhenItsOwnerTakesThePermissionBack() {
        shareWith(HOLDER);
        hold(HOLDER, "fn");
        hold(OTHER, "other");

        policies.removeLayerVersionPermission(REGION, NAME, 1, "share", null);

        LambdaLayerVersion kept = holderService.resolveLayerByArnForAccount(ARN, HOLDER, REGION);
        assertNotNull(kept);
        assertFalse(kept.isDeleted());
        assertNull(holderService.resolveLayerByArnForAccount(ARN, OTHER, REGION), "the layer was not shared with it");
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> holderService.getLayerVersionByArn(ARN)).getErrorCode());
    }

    @Test
    void aFunctionThatOnlyHasTheArnIsNotGivenAVersionThatWasNeverSharedWithItsAccount() {
        hold(HOLDER, "fn");

        ownerService.deleteLayerVersion(REGION, NAME, 1);

        assertNull(holderService.resolveLayerByArnForAccount(ARN, HOLDER, REGION));
        LambdaLayerVersion stored = ownerStore.getForFunction(OWNER, REGION, NAME, 1).orElseThrow();
        assertNull(stored.getKeptForAccounts());
        assertTrue(Files.exists(content), "a function of another account has the version, so it is not removed yet");
    }

    @Test
    void aFunctionOfAnAccountTheVersionWasNotSharedWithIsNotKeptWhenAnotherAccountsPermissionGoes() {
        shareWith(OTHER);
        hold(HOLDER, "fn");

        policies.removeLayerVersionPermission(REGION, NAME, 1, "share", null);

        assertNull(holderService.resolveLayerByArnForAccount(ARN, HOLDER, REGION));
        assertNull(holderService.resolveLayerByArnForAccount(ARN, OTHER, REGION), "it has no function that has it");
        assertNull(ownerStore.get(REGION, NAME, 1).orElseThrow().getKeptForAccounts());
    }

    @Test
    void aNewFunctionCannotAttachAVersionItsOwnerTookBackEvenWhenForeignArnsAreAccepted() {
        shareWith(HOLDER);
        hold(HOLDER, "fn");
        LambdaService holderFunctions = acceptingForeignArns(holderService, HOLDER);
        assertDoesNotThrow(() -> holderFunctions.validateLayersResolvable(List.of(ARN)), "still shared");

        policies.removeLayerVersionPermission(REGION, NAME, 1, "share", null);

        assertNotNull(holderService.resolveLayerByArnForAccount(ARN, HOLDER, REGION), "the function keeps it");
        assertEquals("AccessDeniedException", assertThrows(AwsException.class,
                () -> holderFunctions.validateLayersResolvable(List.of(ARN))).getErrorCode());
        LambdaLayerService otherService = serviceFor(storeOf(layerRecords, deletedNumbers, OTHER), OTHER, functions);
        assertDoesNotThrow(() -> acceptingForeignArns(otherService, OTHER).validateLayersResolvable(List.of(ARN)),
                "an account without a function that has it is given what the setting says for any foreign ARN");
    }

    @Test
    void aNewFunctionCannotAttachAVersionItsOwnerDeletedEvenWhenForeignArnsAreAccepted() {
        shareWith(HOLDER);
        hold(HOLDER, "fn");
        LambdaService holderFunctions = acceptingForeignArns(holderService, HOLDER);

        ownerService.deleteLayerVersion(REGION, NAME, 1);

        assertNotNull(holderService.resolveLayerByArnForAccount(ARN, HOLDER, REGION), "the function keeps it");
        assertEquals("AccessDeniedException", assertThrows(AwsException.class,
                () -> holderFunctions.validateLayersResolvable(List.of(ARN))).getErrorCode());
    }

    @Test
    void aDeletedVersionGoesWithTheLastFunctionOfAnotherAccountThatHasItAndItsNumberIsNotReused() {
        shareWith(HOLDER);
        hold(HOLDER, "fn");
        ownerService.deleteLayerVersion(REGION, NAME, 1);

        holderService.release(List.of(ARN), HOLDER, REGION);
        assertTrue(Files.exists(content), "the function still has it");
        assertTrue(ownerStore.getForFunction(OWNER, REGION, NAME, 1).isPresent());

        functions.delete(REGION, "fn");
        holderService.release(List.of(ARN), HOLDER, REGION);

        assertFalse(Files.exists(content));
        assertTrue(ownerStore.getForFunction(OWNER, REGION, NAME, 1).isEmpty());
        assertNull(holderService.resolveLayerByArnForAccount(ARN, HOLDER, REGION));
        assertEquals(2, ownerStore.nextVersion(REGION, NAME));
    }

    @Test
    void aDeletedVersionWaitsForTheFunctionsOfEveryAccountThatHaveIt() {
        shareWith(HOLDER);
        hold(HOLDER, "fn");
        hold(OTHER, "other");
        ownerService.deleteLayerVersion(REGION, NAME, 1);

        functions.delete(REGION, "fn");
        holderService.release(List.of(ARN), HOLDER, REGION);

        assertTrue(Files.exists(content), "a function of a third account has it");
        assertTrue(ownerStore.getForFunction(OWNER, REGION, NAME, 1).isPresent());
        assertNull(holderService.resolveLayerByArnForAccount(ARN, HOLDER, REGION), "its account has no function left");
    }

    @Test
    void anAccountIsKeptForAVersionUntilItsLastFunctionLetsGoOfIt() {
        shareWith(HOLDER);
        hold(HOLDER, "first");
        hold(HOLDER, "second");
        policies.removeLayerVersionPermission(REGION, NAME, 1, "share", null);

        functions.delete(REGION, "first");
        holderService.release(List.of(ARN), HOLDER, REGION);
        assertNotNull(holderService.resolveLayerByArnForAccount(ARN, HOLDER, REGION), "the second function has it");

        functions.delete(REGION, "second");
        holderService.release(List.of(ARN), HOLDER, REGION);

        assertNull(holderService.resolveLayerByArnForAccount(ARN, HOLDER, REGION));
        assertEquals(List.of(), ownerStore.get(REGION, NAME, 1).orElseThrow().getKeptForAccounts());
        assertTrue(Files.exists(content), "the version is not deleted");
    }

    @Test
    void closingTheAccountOfTheFunctionsReleasesADeletedVersionOfAnotherAccountThatOnlyTheyHad() throws IOException {
        StorageFactory factory = StorageFactories.open(baseDir.resolve("storage"), "memory", HOLDER);
        LambdaLayerStore store = new LambdaLayerStore(factory);
        LambdaFunctionStore closing = new LambdaFunctionStore(factory);
        LambdaLayerService service = serviceFor(store, HOLDER, closing);
        Path onlyClosing = sharedDeletedLayer(store, "only-closing", List.of(HOLDER));
        Path alsoOther = sharedDeletedLayer(store, "also-other", List.of(HOLDER, OTHER));
        Path notDeleted = sharedLayer(store, "not-deleted", List.of(HOLDER, OTHER));
        closing.saveForAccount(HOLDER, REGION, function(HOLDER, "fn", arn("only-closing"), arn("also-other"),
                arn("not-deleted")));
        closing.saveForAccount(OTHER, REGION, function(OTHER, "other", arn("also-other"), arn("not-deleted")));

        service.purgeAccount(HOLDER);
        factory.purgeAccount(HOLDER);

        assertFalse(Files.exists(onlyClosing), "no function has it any more");
        assertTrue(store.getForFunction(OWNER, REGION, "only-closing", 1).isEmpty());
        assertTrue(Files.exists(alsoOther), "a function of another account has it");
        assertEquals(List.of(OTHER), store.getForFunction(OWNER, REGION, "also-other", 1).orElseThrow()
                .getKeptForAccounts());
        assertTrue(Files.exists(notDeleted));
        assertEquals(List.of(OTHER), store.getForFunction(OWNER, REGION, "not-deleted", 1).orElseThrow()
                .getKeptForAccounts());
        assertEquals(List.of("other"), closing.listAll().stream().map(LambdaFunction::getFunctionName).toList());
    }

    @Test
    void aPurgeThatRunsAfterTheFunctionsOfTheAccountWereRemovedStillReleasesWhatOnlyTheyHad() throws IOException {
        StorageFactory factory = StorageFactories.open(baseDir.resolve("storage"), "memory", HOLDER);
        LambdaLayerStore store = new LambdaLayerStore(factory);
        LambdaFunctionStore closing = new LambdaFunctionStore(factory);
        LambdaLayerService service = serviceFor(store, HOLDER, closing);
        Path onlyClosing = sharedDeletedLayer(store, "only-closing", List.of(HOLDER));
        Path alsoOther = sharedDeletedLayer(store, "also-other", List.of(HOLDER, OTHER));
        Path notDeleted = sharedLayer(store, "not-deleted", List.of(HOLDER, OTHER));
        closing.saveForAccount(HOLDER, REGION, function(HOLDER, "fn", arn("only-closing"), arn("also-other"),
                arn("not-deleted")));
        closing.saveForAccount(OTHER, REGION, function(OTHER, "other", arn("also-other"), arn("not-deleted")));
        factory.purgeAccount(HOLDER);
        assertEquals(List.of("other"), closing.listAll().stream().map(LambdaFunction::getFunctionName).toList());

        service.purgeAccount(HOLDER);

        assertFalse(Files.exists(onlyClosing), "no function has it any more");
        assertTrue(store.getForFunction(OWNER, REGION, "only-closing", 1).isEmpty());
        assertTrue(Files.exists(alsoOther), "a function of another account has it");
        assertEquals(List.of(OTHER), store.getForFunction(OWNER, REGION, "also-other", 1).orElseThrow()
                .getKeptForAccounts());
        assertTrue(Files.exists(notDeleted));
        assertEquals(List.of(OTHER), store.getForFunction(OWNER, REGION, "not-deleted", 1).orElseThrow()
                .getKeptForAccounts());
    }

    @Test
    void aStartDropsTheAccountsThatHaveNoFunctionWithTheVersionAndKeepsTheOnesThatDo() {
        policies.addLayerVersionPermission(REGION, NAME, 1, Map.of("StatementId", "everyone",
                "Action", "lambda:GetLayerVersion", "Principal", "*"), null);
        hold(HOLDER, "fn");
        hold(OTHER, "other");
        policies.removeLayerVersionPermission(REGION, NAME, 1, "everyone", null);
        assertEquals(Set.of(HOLDER, OTHER),
                Set.copyOf(ownerStore.get(REGION, NAME, 1).orElseThrow().getKeptForAccounts()));
        functions.delete(REGION, "fn");

        ownerService.releaseUnheldVersions(null);

        assertEquals(List.of(OTHER), ownerStore.get(REGION, NAME, 1).orElseThrow().getKeptForAccounts());
        assertNull(holderService.resolveLayerByArnForAccount(ARN, HOLDER, REGION));
        assertNotNull(holderService.resolveLayerByArnForAccount(ARN, OTHER, REGION), "its function has the version");
        assertTrue(Files.exists(content), "the version is not deleted");
    }

    @Test
    void aStartRemovesADeletedVersionThatNoFunctionHasAnyMoreAndItsNumberIsNotReused() {
        shareWith(HOLDER);
        hold(HOLDER, "fn");
        ownerService.deleteLayerVersion(REGION, NAME, 1);
        ownerService.releaseUnheldVersions(null);
        assertTrue(Files.exists(content), "the function still has it");
        assertTrue(ownerStore.getForFunction(OWNER, REGION, NAME, 1).isPresent());
        functions.delete(REGION, "fn");

        ownerService.releaseUnheldVersions(null);

        assertFalse(Files.exists(content));
        assertTrue(ownerStore.getForFunction(OWNER, REGION, NAME, 1).isEmpty());
        assertEquals(2, ownerStore.nextVersion(REGION, NAME));
    }

    @Test
    void aStartLeavesAVersionThatIsNotDeletedAndKeptForNobodyAlone() {
        hold(OTHER, "other");

        ownerService.releaseUnheldVersions(null);

        assertTrue(ownerStore.get(REGION, NAME, 1).isPresent());
        assertTrue(Files.exists(content));
    }

    @Test
    void closingTheOwnerAccountRemovesItsLayerFilesRecordsAndNumbersOfDeletedVersionsAndOthersKeepTheirs()
            throws IOException {
        StorageFactory factory = StorageFactories.open(baseDir.resolve("storage"), "memory", OWNER);
        AccountAwareStorageBackend<LambdaLayerVersion> records = factory.create("lambda", "lambda-layers.json",
                new TypeReference<Map<String, LambdaLayerVersion>>() { });
        AccountAwareStorageBackend<Long> deletedNumbers = factory.create("lambda",
                "lambda-deleted-layer-versions.json", new TypeReference<Map<String, Long>>() { });
        LambdaLayerStore store = new LambdaLayerStore(records, deletedNumbers);
        LambdaLayerService service = serviceFor(store, OWNER, new LambdaFunctionStore(factory));
        Path own = sharedLayer(store, "own", List.of());
        store.delete(REGION, "gone", 3);
        LambdaLayerVersion others = layer(HOLDER, REGION, "own", 1);
        Path othersContent = publishedContent(HOLDER, "1");
        others.setCodeLocalPath(othersContent.toString());
        store.saveForAccount(HOLDER, REGION, others);
        store.deleteForAccount(HOLDER, REGION, "gone", 5);
        assertEquals(4, store.nextVersion(REGION, "gone"));

        service.purgeAccount(OWNER);
        factory.purgeAccount(OWNER);

        assertFalse(Files.exists(own));
        assertFalse(Files.exists(baseDir.resolve("layers").resolve(OWNER)));
        assertTrue(store.getForFunction(OWNER, REGION, "own", 1).isEmpty());
        assertEquals(1, store.nextVersion(REGION, "gone"), "the numbers of the closed account's deleted versions");
        assertEquals(Set.of(), deletedNumbers.keysForAccount(OWNER));
        assertTrue(Files.exists(othersContent));
        assertTrue(store.getForFunction(HOLDER, REGION, "own", 1).isPresent());
        assertEquals(Optional.of(5L), deletedNumbers.getForAccount(HOLDER, "layer::" + REGION + "::gone::"));
    }

    private static String arn(String layerName) {
        return "arn:aws:lambda:" + REGION + ":" + OWNER + ":layer:" + layerName + ":1";
    }

    private static <V> AccountAwareStorageBackend<V> scoped(InMemoryStorage<String, V> records, String account) {
        return new AccountAwareStorageBackend<>(records, null, account);
    }

    private static LambdaLayerStore storeOf(InMemoryStorage<String, LambdaLayerVersion> layerRecords,
                                            InMemoryStorage<String, Long> deletedNumbers, String account) {
        return new LambdaLayerStore(scoped(layerRecords, account), scoped(deletedNumbers, account));
    }

    @SuppressWarnings("unchecked")
    private LambdaLayerService serviceFor(LambdaLayerStore store, String account, LambdaFunctionStore functionStore) {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().lambda().codePath()).thenReturn(baseDir.toString());
        IamService iamService = mock(IamService.class);
        ObjectMapper objectMapper = JacksonConfig.jsonMapper();
        RegionResolver regions = new RegionResolver(REGION, account);
        LambdaSharedLayers shared = new LambdaSharedLayers(store, new IamPolicyEvaluator(objectMapper),
                new RequestCallerResolver(iamService, regions, mock(Instance.class)), iamService, regions,
                objectMapper);
        return new LambdaLayerService(store, functionStore, null, config, regions, null, null, shared, false);
    }

    /** The Lambda service of {@code account} with {@code accept-external-layer-arns} on. */
    private LambdaService acceptingForeignArns(LambdaLayerService layers, String account) {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().lambda().acceptExternalLayerArns()).thenReturn(true);
        return new LambdaService(functions, null, new LambdaConcurrencyLimiter(), null,
                new CodeStore(baseDir.resolve("code")), null, config, new RegionResolver(REGION, account), null, null,
                null, null, null, null, null, null, null, layers, null, null, null, JacksonConfig.jsonMapper());
    }

    private Path publishedContent(String account, String version) throws IOException {
        Path directory = Files.createDirectories(baseDir.resolve("layers").resolve(account).resolve(REGION)
                .resolve(NAME).resolve(version));
        Files.writeString(directory.resolve("index.js"), "layer");
        return directory;
    }

    private void shareWith(String account) {
        policies.addLayerVersionPermission(REGION, NAME, 1, Map.of("StatementId", "share",
                "Action", "lambda:GetLayerVersion", "Principal", account), null);
    }

    /** A function of {@code account} that has the layer, or none of them to let go of it. */
    private void hold(String account, String name) {
        functions.saveForAccount(account, REGION, function(account, name, ARN));
    }

    private static LambdaFunction function(String account, String name, String... layers) {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName(name);
        fn.setAccountId(account);
        fn.setFunctionArn("arn:aws:lambda:" + REGION + ":" + account + ":function:" + name);
        fn.setLayers(List.of(layers));
        return fn;
    }

    /** Version 1 of a layer of {@code OWNER} that it shares with the accounts, with content on disk. */
    private Path sharedLayer(LambdaLayerStore store, String layerName, List<String> kept) throws IOException {
        Path directory = Files.createDirectories(baseDir.resolve("layers").resolve(OWNER).resolve(REGION)
                .resolve(layerName).resolve("1"));
        Files.writeString(directory.resolve("index.js"), layerName);
        LambdaLayerVersion version = layer(OWNER, REGION, layerName, 1);
        version.setCodeLocalPath(directory.toString());
        version.setKeptForAccounts(kept.isEmpty() ? null : kept);
        store.saveForAccount(OWNER, REGION, version);
        return directory;
    }

    private Path sharedDeletedLayer(LambdaLayerStore store, String layerName, List<String> kept) throws IOException {
        Path directory = sharedLayer(store, layerName, kept);
        LambdaLayerVersion version = store.getForFunction(OWNER, REGION, layerName, 1).orElseThrow();
        version.setDeleted(true);
        store.saveForAccount(OWNER, REGION, version);
        return directory;
    }

}
