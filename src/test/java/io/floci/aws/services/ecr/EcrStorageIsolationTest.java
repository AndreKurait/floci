package io.floci.aws.services.ecr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ecr.model.ImageFailure;
import io.floci.aws.services.ecr.model.ImageIdentifier;
import io.floci.aws.services.ecr.model.ImageMetadata;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecr.registry.RegistryHttpClient;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Answers;
import org.mockito.Mockito;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A repository name that has the form of Floci's internal storage names stays a valid repository name, and it never
 * reaches the storage of another repository, of another account or Region or of another repository of its own
 * account and Region: not through the API, not through the catalog reconcile, not through a mapping an older version
 * stored, and not through the lifecycle sweep.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcrStorageIsolationTest {

    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final Scope DEFAULT = new Scope(DEFAULT_ACCOUNT, "us-east-1");
    private static final Scope DEFAULT_ELSEWHERE = new Scope(DEFAULT_ACCOUNT, "eu-west-1");
    private static final Scope OTHER = new Scope("111111111111", "us-east-1");
    private static final Scope OTHER_ELSEWHERE = new Scope("111111111111", "eu-west-1");
    private static final Scope THIRD = new Scope("222222222222", "us-east-1");
    private static final String APP = "app";
    private static final String FIRST_TAG = "v1";
    private static final String SECOND_TAG = "v2";
    private static final Instant PUSHED = Instant.parse("2026-11-01T00:00:00Z");
    private static final Instant SWEEP_AT = Instant.parse("2030-01-01T00:00:00Z");
    private static final String KEEP_ONE = "{\"rules\":[{\"rulePriority\":1,\"selection\":{\"tagStatus\":\"any\","
            + "\"countType\":\"imageCountMoreThan\",\"countNumber\":1},\"action\":{\"type\":\"expire\"}}]}";
    private static final byte[] OWNER_LAYER = "owner-layer".getBytes(StandardCharsets.UTF_8);

    private EcrLifecyclePreviewRegistry registry;
    private EcrRegistryManager registryManager;
    private AccountAwareStorageBackend<Repository> repositories;
    private InMemoryStorage<String, ImageMetadata> pushRecords;
    private EcrService service;
    private List<Object> ownerBefore;
    private String firstDigest;
    private String secondDigest;

    @BeforeEach
    void setUp() throws IOException {
        registry = new EcrLifecyclePreviewRegistry();
        registryManager = Mockito.mock(EcrRegistryManager.class);
        registry.runFor(registryManager);
        when(registryManager.isStarted()).thenReturn(true);
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().ecr().enabled()).thenReturn(true);
        repositories = AccountAwareStorageBackend.inMemory(DEFAULT_ACCOUNT);
        pushRecords = new InMemoryStorage<>();
        service = new EcrService(repositories, pushRecords, new InMemoryStorage<>(), registryManager, config,
                new RegionResolver(DEFAULT.region(), DEFAULT_ACCOUNT));
    }

    @AfterEach
    void tearDown() {
        registry.close();
    }

    // ------------------------------------------------------------
    // Creating such a repository keeps working, in the caller's own account and Region
    // ------------------------------------------------------------

    @ParameterizedTest
    @MethodSource("scenes")
    void aRepositoryNamedLikeAnotherScopesStorageIsStillCreatedInTheCallersOwnAccountAndRegion(Scene scene) {
        arrange(scene);
        Repository stored = stored(scene.ownerStorage(), scene.caller());
        assertEquals(scene.caller().account(), stored.getRegistryId());
        assertEquals(scene.ownerStorage(), stored.getRepositoryName());
        assertTrue(stored.getRepositoryArn().endsWith(":ecr:" + scene.caller().region() + ":"
                + scene.caller().account() + ":repository/" + scene.ownerStorage()), stored.getRepositoryArn());
        assertNull(stored.getRegistryRepositoryName());
        assertEquals(List.of(scene.ownerStorage()), repositoriesOf(scene.caller()));
        assertEquals(List.of(APP), repositoriesOf(scene.owner()));
        assertRefused("RepositoryNotFoundException", () -> service.describeRepositories(
                List.of(scene.ownerStorage()), scene.owner().registryId(), scene.owner().region()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void theOwnerStillReadsItsOwnImagesOnceSuchARepositoryExists(Scene scene) {
        arrange(scene);
        assertEquals(Set.of(FIRST_TAG, SECOND_TAG), tags(APP, scene.owner()));
        assertEquals(1, service.describeImages(APP, List.of(new ImageIdentifier(FIRST_TAG, null)),
                scene.owner().registryId(), scene.owner().region()).imageDetails().size());
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void aCallersOwnStorageIsStillReadWhenItExistsNextToTheOtherScopesStorage(Scene scene) {
        arrange(scene);
        push(scene.ownerStorage(), scene.caller(), scene.callerStorage(), "own");
        assertEquals(Set.of("own"), tags(scene.ownerStorage(), scene.caller()));
        assertOwnerUntouched(scene);
    }

    // ------------------------------------------------------------
    // A name in the form of the storage of a repository of the caller's own account and Region
    // ------------------------------------------------------------

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aRepositoryNamedLikeAnotherRepositorysStorageIsStillCreatedBesideIt(Scene scene) {
        arrange(scene);
        Repository stored = stored(scene.ownerStorage(), scene.caller());
        assertEquals(scene.ownerStorage(), stored.getRepositoryName());
        assertNull(stored.getRegistryRepositoryName());
        assertEquals(List.of(scene.ownerStorage(), APP), repositoriesOf(scene.caller()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aRepositoryIsNeverGivenTheStorageOfAnotherRepositoryOfItsOwnAccountAndRegion(Scene scene) {
        arrange(scene);
        assertTrue(isAnothersStorage(scene.ownerStorage(), scene.caller(), scene.ownerStorage()));
        assertFalse(isAnothersStorage(scene.ownerStorage(), scene.owner(), APP));
        assertFalse(isAnothersStorage(scene.callerStorage(), scene.caller(), scene.ownerStorage()));
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aBareNameFromBeforeNamespacingKeepsItsStorageWhenNoRepositoryOwnsTheName(Scene scene) {
        create(scene.ownerStorage(), scene.caller());
        push(scene.ownerStorage(), scene.caller(), scene.ownerStorage(), "older");
        assertEquals(Set.of("older"), tags(scene.ownerStorage(), scene.caller()));
        assertFalse(isAnothersStorage(scene.ownerStorage(), scene.caller(), scene.ownerStorage()));
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aRepositoryIsNotCreatedWhileAnOlderBareRepositoryStillStoresImagesUnderItsName(Scene scene) {
        create(scene.ownerStorage(), scene.caller());
        push(scene.ownerStorage(), scene.caller(), scene.ownerStorage(), "older");
        assertAppIsNotCreated(scene);
        assertEquals(Set.of("older"), tags(scene.ownerStorage(), scene.caller()));
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aRepositoryIsNotCreatedWhileAnOlderBareRepositoryHasItsNameStoredAsItsStorage(Scene scene) {
        create(scene.ownerStorage(), scene.caller());
        storeOlderMapping(scene);
        assertAppIsNotCreated(scene);
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aRepositoryIsNotCreatedWhileTheRegistryCannotSayWhereAnOlderBareRepositoryKeepsItsImages(Scene scene) {
        create(scene.ownerStorage(), scene.caller());
        when(registryManager.httpClient()).thenReturn(RegistryHttpClient.withoutCredential("http://127.0.0.1:1"));
        assertAppIsNotCreated(scene);
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aRepositoryIsCreatedWhenTheRepositoryNamedLikeItsStorageKeepsItsImagesElsewhere(Scene scene) {
        create(scene.ownerStorage(), scene.caller());
        registry.seed(scene.callerStorage(), "own", manifest("namespaced"));
        assertEquals(APP, create(APP, scene.caller()).getRepositoryName());
        assertEquals(List.of(scene.ownerStorage(), APP), repositoriesOf(scene.caller()));
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aRepositoryIsCreatedWhenNothingNamedLikeItsStorageHoldsImagesUnderThatName(Scene scene) {
        create(scene.ownerStorage(), scene.caller());
        assertEquals(APP, create(APP, scene.caller()).getRepositoryName());
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void putImageToSuchARepositoryWritesOnlyItsOwnStorage(Scene scene) throws IOException {
        arrange(scene);
        assertPutImageWritesTheCallersStorage(scene);
    }

    // ------------------------------------------------------------
    // The API never resolves such a name to another scope's storage
    // ------------------------------------------------------------

    @ParameterizedTest
    @MethodSource("allScenes")
    void listImagesOfSuchARepositoryNeverReadsAnotherScopesStorage(Scene scene) {
        arrange(scene);
        assertEquals(List.of(), images(scene.ownerStorage(), scene.caller()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void describeImagesOfSuchARepositoryFindsNothingInAnotherScopesStorage(Scene scene) {
        arrange(scene);
        assertRefused("ImageNotFoundException", () -> describe(scene, new ImageIdentifier(FIRST_TAG, null)));
        assertRefused("ImageNotFoundException", () -> describe(scene, new ImageIdentifier(null, firstDigest)));
        EcrService.DescribeImagesResult everything = service.describeImages(scene.ownerStorage(), null,
                scene.caller().registryId(), scene.caller().region());
        assertEquals(List.of(), everything.imageDetails());
        assertEquals(List.of(), everything.failures());
        assertEquals(Map.of(), pushRecordsOf(scene.ownerStorage(), scene.caller()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void batchGetImageOfSuchARepositoryFindsNothingInAnotherScopesStorage(Scene scene) {
        arrange(scene);
        EcrService.BatchGetImageResult result = batchGet(scene, new ImageIdentifier(FIRST_TAG, null),
                new ImageIdentifier(null, secondDigest));
        assertEquals(List.of(), result.images());
        assertEquals(List.of("ImageNotFound", "ImageNotFound"), failureCodes(result.failures()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void batchDeleteImageOfSuchARepositoryDeletesNothingInAnotherScopesStorage(Scene scene) {
        arrange(scene);
        EcrService.BatchDeleteImageResult result = batchDelete(scene, new ImageIdentifier(FIRST_TAG, null),
                new ImageIdentifier(null, secondDigest));
        assertEquals(List.of(), result.imageIds());
        assertEquals(List.of("ImageNotFound", "ImageNotFound"), failureCodes(result.failures()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void forceDeletingSuchARepositoryDeletesOnlyItsOwnStorage(Scene scene) {
        arrange(scene);
        assertEquals(scene.caller().account(), delete(scene, true).getRegistryId());
        verify(registryManager).deleteRepositoryStorageByInternalName(scene.callerStorage());
        assertDeletedWithoutTheOwners(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void deletingSuchARepositoryIsNotRefusedForTheImagesOfAnotherScope(Scene scene) {
        arrange(scene);
        delete(scene, false);
        assertDeletedWithoutTheOwners(scene);
    }

    @ParameterizedTest
    @MethodSource("allDefaultCallerScenes")
    void theLifecycleSweepOfSuchARepositoryExpiresNothingInAnotherScopesStorage(Scene scene) {
        arrange(scene);
        service.putLifecyclePolicy(scene.ownerStorage(), null, KEEP_ONE, scene.caller().region());
        service.applyLifecyclePolicies(SWEEP_AT);
        assertOwnerUntouched(scene);
    }

    // ------------------------------------------------------------
    // The catalog reconcile never hands the storage of another scope to such a repository
    // ------------------------------------------------------------

    @ParameterizedTest
    @MethodSource("allDefaultCallerScenes")
    void theCatalogReconcileKeepsSuchARepositoryOnItsOwnStorage(Scene scene) {
        arrange(scene);
        service.reconcileFromCatalog(registry.catalog());
        assertCallerHasItsOwnStorage(scene);
        assertEquals(scene.ownerStorage(), storageOf(APP, scene.owner()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("defaultCallerScenes")
    void theCatalogReconcileRecoversTheOwnerOfAStorageNameInsteadOfSuchARepository(Scene scene) {
        create(scene.ownerStorage(), scene.caller());
        registry.seed(scene.ownerStorage(), FIRST_TAG, manifest("owner-first"));
        service.reconcileFromCatalog(registry.catalog());
        Repository recovered = stored(APP, scene.owner());
        assertEquals(scene.owner().account(), recovered.getRegistryId());
        assertEquals(APP, recovered.getRepositoryName());
        assertNull(recovered.getRegistryRepositoryName());
        assertEquals(scene.ownerStorage(), storageOf(APP, scene.owner()));
        assertCallerHasItsOwnStorage(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void theCatalogReconcileClearsAMappingAnOlderVersionStoredToAnotherRepositorysStorage(Scene scene) {
        arrange(scene);
        storeOlderMapping(scene);
        service.reconcileFromCatalog(List.of());
        assertCallerHasItsOwnStorage(scene);
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allDefaultCallerScenes")
    void theCatalogReconcileClearsSuchAMappingWhateverTheCatalogHolds(Scene scene) {
        arrange(scene);
        storeOlderMapping(scene);
        service.reconcileFromCatalog(registry.catalog());
        assertCallerHasItsOwnStorage(scene);
        assertEquals(scene.ownerStorage(), storageOf(APP, scene.owner()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void theCatalogReconcileKeepsABareMappingWhileNoOtherRepositoryOwnsTheName(Scene scene) {
        create(scene.ownerStorage(), scene.caller());
        registry.create(scene.ownerStorage());
        storeOlderMapping(scene);
        service.reconcileFromCatalog(registry.catalog());
        assertEquals(scene.ownerStorage(), stored(scene.ownerStorage(), scene.caller()).getRegistryRepositoryName());
        assertEquals(scene.ownerStorage(), storageOf(scene.ownerStorage(), scene.caller()));
        assertEquals(List.of(scene.ownerStorage()), repositoriesOf(scene.caller()));
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void theCatalogReconcileLeavesTheStorageToTheOlderBareRepositoryThatKeepsItsImagesThere(Scene scene) {
        create(scene.ownerStorage(), scene.caller());
        registry.seed(scene.ownerStorage(), "older", manifest("bare"));
        service.reconcileFromCatalog(registry.catalog());
        assertEquals(scene.ownerStorage(), stored(scene.ownerStorage(), scene.caller()).getRegistryRepositoryName());
        assertEquals(List.of(scene.ownerStorage()), repositoriesOf(scene.caller()));
        assertEquals(Set.of("older"), tags(scene.ownerStorage(), scene.caller()));
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void anOlderBareRepositoryKeepsItsImagesWhenAnotherAccountHasARepositoryOfThatName(Scene scene) {
        create(scene.ownerStorage(), scene.caller());
        create(scene.ownerStorage(), THIRD);
        registry.seed(scene.ownerStorage(), "older", manifest("bare"));
        service.reconcileFromCatalog(registry.catalog());
        assertEquals(List.of(scene.ownerStorage()), repositoriesOf(scene.caller()));
        assertEquals(Set.of("older"), tags(scene.ownerStorage(), scene.caller()));
        assertEquals(Set.of(), tags(scene.ownerStorage(), THIRD));
    }

    @ParameterizedTest
    @MethodSource("otherAccountSameScopeScenes")
    void theCatalogReconcileRecoversTheNamedRepositoryWhenTheOlderBareOneKeepsItsImagesElsewhere(Scene scene) {
        create(scene.ownerStorage(), scene.caller());
        registry.create(scene.callerStorage());
        registry.create(scene.ownerStorage());
        service.reconcileFromCatalog(registry.catalog());
        assertNull(stored(scene.ownerStorage(), scene.caller()).getRegistryRepositoryName());
        assertEquals(List.of(scene.ownerStorage(), APP), repositoriesOf(scene.caller()));
    }

    @ParameterizedTest
    @MethodSource("allDefaultCallerScenes")
    void theLifecyclePreviewOfSuchARepositoryNamesItsOwnStorage(Scene scene) {
        arrange(scene);
        EcrService.PreviewRepository captured = service.previewRepository(scene.ownerStorage(), null,
                scene.caller().region());
        assertEquals(scene.callerStorage(), service.previewPhysical(captured, registry.catalog()));
    }

    // ------------------------------------------------------------
    // A mapping an older version stored is never followed
    // ------------------------------------------------------------

    @ParameterizedTest
    @MethodSource("allScenes")
    void aMappingAnOlderVersionStoredDoesNotLetTheReadsAndDeletesReachAnotherScope(Scene scene) {
        arrange(scene);
        storeOlderMapping(scene);
        assertEquals(List.of(), images(scene.ownerStorage(), scene.caller()));
        assertRefused("ImageNotFoundException", () -> describe(scene, new ImageIdentifier(FIRST_TAG, null)));
        assertEquals(List.of(), batchGet(scene, new ImageIdentifier(FIRST_TAG, null)).images());
        assertEquals(List.of(), batchDelete(scene, new ImageIdentifier(null, firstDigest)).imageIds());
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void aMappingAnOlderVersionStoredDoesNotLetDeletingTheRepositoryReachAnotherScope(Scene scene) {
        arrange(scene);
        storeOlderMapping(scene);
        delete(scene, true);
        assertDeletedWithoutTheOwners(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void aMappingAnOlderVersionStoredDoesNotLetPutImageWriteToAnotherScope(Scene scene) throws IOException {
        arrange(scene);
        storeOlderMapping(scene);
        assertPutImageWritesTheCallersStorage(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void aMappingAnOlderVersionStoredDoesNotLetTheLayerCallsReachAnotherScope(Scene scene) {
        arrange(scene);
        storeOlderMapping(scene);
        EcrService.BatchCheckLayerAvailabilityResult checked = service.batchCheckLayerAvailability(
                scene.ownerStorage(), List.of(EcrLifecyclePreviewRegistry.digest(OWNER_LAYER)),
                scene.caller().registryId(), scene.caller().region());
        service.initiateLayerUpload(scene.ownerStorage(), scene.caller().registryId(), scene.caller().region());
        assertEquals(List.of(), checked.layers());
        assertEquals(1, checked.failures().size());
        assertEquals("MissingLayerDigest", checked.failures().getFirst().failureCode());
        assertTrue(registry.traffic.contains("POST /v2/" + scene.callerStorage() + "/blobs/uploads/"),
                registry.traffic::toString);
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void aMappingAnOlderVersionStoredIsStillHandedToTheRegistryEndpointWhichRefusesIt(Scene scene) {
        arrange(scene);
        storeOlderMapping(scene);
        assertEquals(scene.ownerStorage(), storageOf(scene.ownerStorage(), scene.caller()));
    }

    @ParameterizedTest
    @MethodSource("allDefaultCallerScenes")
    void theLifecyclePreviewRefusesAMappingAnOlderVersionStored(Scene scene) {
        arrange(scene);
        storeOlderMapping(scene);
        EcrService.PreviewRepository captured = service.previewRepository(scene.ownerStorage(), null,
                scene.caller().region());
        assertRefused("ServerException", () -> service.previewPhysical(captured, registry.catalog()));
        assertOwnerUntouched(scene);
    }

    // ------------------------------------------------------------
    // Fixture
    // ------------------------------------------------------------

    static Stream<Scene> scenes() {
        return Stream.of(
                new Scene("the default account, a name of another account", DEFAULT, OTHER),
                new Scene("another account, a name of the default account", OTHER, DEFAULT),
                new Scene("the default account, a name of another Region", DEFAULT, DEFAULT_ELSEWHERE),
                new Scene("a third account, a name of another account", THIRD, OTHER),
                new Scene("another account, a name of another Region of the same account", OTHER, OTHER_ELSEWHERE));
    }

    static Stream<Scene> defaultCallerScenes() {
        return scenes().filter(Scene::defaultCaller);
    }

    /** A caller creating a repository named like the storage of another repository of its own account and Region. */
    static Stream<Scene> sameScopeScenes() {
        return Stream.of(new Scene("the default account, a name of its own repository", DEFAULT, DEFAULT),
                new Scene("another account, a name of its own repository", OTHER, OTHER));
    }

    static Stream<Scene> otherAccountSameScopeScenes() {
        return sameScopeScenes().filter(scene -> !scene.defaultCaller());
    }

    static Stream<Scene> allScenes() {
        return Stream.concat(scenes(), sameScopeScenes());
    }

    static Stream<Scene> allDefaultCallerScenes() {
        return allScenes().filter(Scene::defaultCaller);
    }

    private record Scope(String account, String region) {

        /** The registry ID a request names, none for the default account's. */
        String registryId() {
            return DEFAULT_ACCOUNT.equals(account) ? null : account;
        }

        String storageOf(String repository) {
            return account + "/" + region + "/" + repository;
        }

        String keyOf(String repository) {
            return region + "::" + account + "::" + repository;
        }
    }

    /** One caller creating a repository whose name is the storage name of an owner's repository. */
    record Scene(String name, Scope caller, Scope owner) {

        boolean defaultCaller() {
            return caller.registryId() == null;
        }

        /** The storage name of the owner's repository, which is also the name the caller gives its own. */
        String ownerStorage() {
            return owner.storageOf(APP);
        }

        /** The storage name of the caller's repository. */
        String callerStorage() {
            return caller.storageOf(ownerStorage());
        }

        @Override
        public String toString() {
            return name;
        }
    }

    /** The owner's repository with two images and a layer, then the caller's. */
    private void arrange(Scene scene) {
        create(APP, scene.owner());
        firstDigest = push(APP, scene.owner(), scene.ownerStorage(), FIRST_TAG);
        secondDigest = push(APP, scene.owner(), scene.ownerStorage(), SECOND_TAG);
        registry.seedBlob(scene.ownerStorage(), OWNER_LAYER);
        ownerBefore = ownersHoldings(scene);
        assertEquals(scene.caller().account(), create(scene.ownerStorage(), scene.caller()).getRegistryId());
        registry.traffic.clear();
    }

    private void storeOlderMapping(Scene scene) {
        Repository stored = new Repository(stored(scene.ownerStorage(), scene.caller()));
        stored.setRegistryRepositoryName(scene.ownerStorage());
        repositories.putForAccount(scene.caller().account(), scene.caller().keyOf(scene.ownerStorage()), stored);
    }

    /** Stores an image tagged {@code tag} in {@code storage} and records its push to the scope's repository. */
    private String push(String repository, Scope scope, String storage, String tag) {
        String digest = registry.seed(storage, tag, manifest(tag));
        service.recordImagePush(scope.account(), scope.region(), repository, digest, PUSHED);
        return digest;
    }

    private Repository create(String repository, Scope scope) {
        return service.createRepository(repository, scope.registryId(), null, null, null, null, null, scope.region());
    }

    private Repository stored(String repository, Scope scope) {
        return repositories.getForAccount(scope.account(), scope.keyOf(repository)).orElseThrow();
    }

    private String storageOf(String repository, Scope scope) {
        return service.registryRepositoryName(repository, scope.account(), scope.region());
    }

    private boolean isAnothersStorage(String storage, Scope scope, String repository) {
        return service.storageOfAnotherRepository(storage, scope.account(), scope.region(), repository);
    }

    private List<String> repositoriesOf(Scope scope) {
        return service.describeRepositories(null, scope.registryId(), scope.region()).stream()
                .map(Repository::getRepositoryName).sorted().toList();
    }

    private List<ImageIdentifier> images(String repository, Scope scope) {
        return service.listImages(repository, scope.registryId(), scope.region(), null, null).items();
    }

    private Set<String> tags(String repository, Scope scope) {
        return images(repository, scope).stream().map(ImageIdentifier::getImageTag).filter(Objects::nonNull)
                .collect(Collectors.toSet());
    }

    private EcrService.DescribeImagesResult describe(Scene scene, ImageIdentifier image) {
        return service.describeImages(scene.ownerStorage(), List.of(image), scene.caller().registryId(),
                scene.caller().region());
    }

    private EcrService.BatchGetImageResult batchGet(Scene scene, ImageIdentifier... images) {
        return service.batchGetImage(scene.ownerStorage(), List.of(images), null, scene.caller().registryId(),
                scene.caller().region());
    }

    private EcrService.BatchDeleteImageResult batchDelete(Scene scene, ImageIdentifier... images) {
        return service.batchDeleteImage(scene.ownerStorage(), List.of(images), scene.caller().registryId(),
                scene.caller().region());
    }

    private Repository delete(Scene scene, boolean force) {
        return service.deleteRepository(scene.ownerStorage(), scene.caller().registryId(), force,
                scene.caller().region());
    }

    private static void assertRefused(String code, Executable call) {
        assertEquals(code, assertThrows(AwsException.class, call).getErrorCode());
    }

    private void assertAppIsNotCreated(Scene scene) {
        assertRefused("InvalidParameterException", () -> create(APP, scene.caller()));
        assertEquals(List.of(scene.ownerStorage()), repositoriesOf(scene.caller()));
    }

    private void assertPutImageWritesTheCallersStorage(Scene scene) throws IOException {
        EcrLifecyclePreviewRegistry.Contents pushed = EcrLifecyclePreviewRegistry.contents("callers-push");
        registry.seedBlob(scene.callerStorage(), pushed.config());
        registry.seedBlob(scene.callerStorage(), pushed.layer());
        service.putImage(scene.ownerStorage(), pushed.manifest(), null, "v3", null, scene.caller().registryId(),
                scene.caller().region());
        assertEquals(List.of(pushed.manifest()),
                List.copyOf(registry.imageBodies(scene.callerStorage()).values()));
        assertOwnerUntouched(scene);
    }

    private void assertDeletedWithoutTheOwners(Scene scene) {
        assertTrue(repositories.getForAccount(scene.caller().account(),
                scene.caller().keyOf(scene.ownerStorage())).isEmpty());
        verify(registryManager, never()).deleteRepositoryStorageByInternalName(scene.ownerStorage());
        assertOwnerUntouched(scene);
    }

    private void assertCallerHasItsOwnStorage(Scene scene) {
        assertNull(stored(scene.ownerStorage(), scene.caller()).getRegistryRepositoryName());
        assertEquals(scene.callerStorage(), storageOf(scene.ownerStorage(), scene.caller()));
    }

    private void assertOwnerUntouched(Scene scene) {
        assertEquals(ownerBefore, ownersHoldings(scene));
        String path = " /v2/" + scene.ownerStorage() + "/";
        assertEquals(List.of(), registry.traffic.stream().filter(request -> request.contains(path)).toList());
    }

    /** Everything an owner's repository holds that another scope's calls must leave as it was. */
    private List<Object> ownersHoldings(Scene scene) {
        Repository stored = stored(APP, scene.owner());
        return Arrays.asList(stored.getRepositoryGeneration(), stored.getRepositoryArn(),
                stored.getRegistryRepositoryName(), stored.getLifecyclePolicyText(), stored.getImageTagMutability(),
                String.valueOf(stored.getTags()), pushRecordsOf(APP, scene.owner()),
                registry.imageBodies(scene.ownerStorage()), registry.imageTags(scene.ownerStorage()));
    }

    private Map<String, String> pushRecordsOf(String repository, Scope scope) {
        Map<String, String> records = new TreeMap<>();
        for (String key : pushRecords.keys()) {
            if (key.startsWith(scope.keyOf(repository) + "::")) {
                ImageMetadata pushed = pushRecords.get(key).orElseThrow();
                records.put(key, pushed.getDigest() + "@" + pushed.getPushedAt());
            }
        }
        return records;
    }

    private static List<String> failureCodes(List<ImageFailure> failures) {
        return failures.stream().map(ImageFailure::getFailureCode).toList();
    }

    private static String manifest(String name) {
        return "{\"schemaVersion\":2,\"mediaType\":\"" + EcrLifecyclePreviewRegistry.OCI + "\",\"config\":{},"
                + "\"layers\":[],\"annotations\":{\"name\":\"" + name + "\"}}";
    }
}
