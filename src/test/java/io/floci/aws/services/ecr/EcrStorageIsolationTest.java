package io.floci.aws.services.ecr;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.PaginatedResult;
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
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Answers;
import org.mockito.Mockito;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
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

    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "eu-west-1";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String THIRD_ACCOUNT = "222222222222";
    private static final String APP = "app";
    private static final String FIRST_TAG = "v1";
    private static final String SECOND_TAG = "v2";
    private static final Instant PUSHED = Instant.parse("2026-11-01T00:00:00Z");
    private static final Instant SWEEP_AT = Instant.parse("2030-01-01T00:00:00Z");
    private static final String KEEP_ONE = "{\"rules\":[{\"rulePriority\":1,\"selection\":{\"tagStatus\":\"any\","
            + "\"countType\":\"imageCountMoreThan\",\"countNumber\":1},\"action\":{\"type\":\"expire\"}}]}";
    private static final String OWNER_LAYER = "sha256:" + "a".repeat(64);

    private FakeRegistry registry;
    private EcrRegistryManager registryManager;
    private AccountAwareStorageBackend<Repository> repositories;
    private InMemoryStorage<String, ImageMetadata> pushRecords;
    private EcrService service;
    private Snapshot ownerBefore;
    private String firstDigest;
    private String secondDigest;

    @BeforeEach
    void setUp() throws IOException {
        registry = new FakeRegistry();
        registryManager = Mockito.mock(EcrRegistryManager.class);
        when(registryManager.getRepositoryUri(anyString(), anyString(), anyString())).thenReturn("uri");
        when(registryManager.internalRepoName(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(0) + "/" + inv.getArgument(1) + "/" + inv.getArgument(2));
        when(registryManager.isStarted()).thenReturn(true);
        when(registryManager.tryEnsureStarted()).thenReturn(true);
        when(registryManager.httpClient())
                .thenReturn(RegistryHttpClient.withoutCredential("http://127.0.0.1:" + registry.port()));
        when(registryManager.heldManifestDigests(anyString())).thenAnswer(inv -> registry.digests(inv.getArgument(0)));
        doAnswer(inv -> {
            registry.removeRepository(inv.getArgument(0));
            return null;
        }).when(registryManager).deleteRepositoryStorageByInternalName(anyString());
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().ecr().enabled()).thenReturn(true);
        repositories = AccountAwareStorageBackend.inMemory(DEFAULT_ACCOUNT);
        pushRecords = new InMemoryStorage<>();
        service = new EcrService(repositories, pushRecords, new InMemoryStorage<>(), registryManager, config,
                new RegionResolver(REGION, DEFAULT_ACCOUNT));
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

        Repository stored = repositories.getForAccount(scene.callerAccount(), callerKey(scene)).orElseThrow();
        assertEquals(scene.callerAccount(), stored.getRegistryId());
        assertEquals(scene.ownerStorage(), stored.getRepositoryName());
        assertTrue(stored.getRepositoryArn().contains(":ecr:" + scene.callerRegion() + ":"));
        assertTrue(stored.getRepositoryArn().endsWith(":" + scene.callerAccount() + ":repository/"
                + scene.ownerStorage()));
        assertNull(stored.getRegistryRepositoryName());
        assertEquals(List.of(scene.ownerStorage()),
                names(service.describeRepositories(null, scene.callerRegistryId(), scene.callerRegion())));
        assertEquals(List.of(APP),
                names(service.describeRepositories(null, scene.ownerRegistryId(), scene.ownerRegion())));
        assertThrows(AwsException.class, () -> service.describeRepositories(List.of(scene.ownerStorage()),
                scene.ownerRegistryId(), scene.ownerRegion()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void theOwnerStillReadsItsOwnImagesOnceSuchARepositoryExists(Scene scene) {
        arrange(scene);

        PaginatedResult<ImageIdentifier> listed = service.listImages(APP, scene.ownerRegistryId(),
                scene.ownerRegion(), null, null);

        assertEquals(Set.of(FIRST_TAG, SECOND_TAG), tagsOf(listed.items()));
        assertEquals(1, service.describeImages(APP, List.of(new ImageIdentifier(FIRST_TAG, null)),
                scene.ownerRegistryId(), scene.ownerRegion()).imageDetails().size());
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void aCallersOwnStorageIsStillReadWhenItExistsNextToTheOtherScopesStorage(Scene scene) {
        arrange(scene);
        registry.create(scene.callerStorage());
        String own = registry.put(scene.callerStorage(), "own", manifest("callers-own"));
        service.recordImagePush(scene.callerAccount(), scene.callerRegion(), scene.ownerStorage(), own, PUSHED);

        PaginatedResult<ImageIdentifier> listed = service.listImages(scene.ownerStorage(), scene.callerRegistryId(),
                scene.callerRegion(), null, null);

        assertEquals(Set.of("own"), tagsOf(listed.items()));
        assertOwnerUntouched(scene);
    }

    // ------------------------------------------------------------
    // A name in the form of the storage of a repository of the caller's own account and Region
    // ------------------------------------------------------------

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aRepositoryNamedLikeAnotherRepositorysStorageIsStillCreatedBesideIt(Scene scene) {
        arrange(scene);

        Repository stored = repositories.getForAccount(scene.callerAccount(), callerKey(scene)).orElseThrow();
        assertEquals(scene.ownerStorage(), stored.getRepositoryName());
        assertNull(stored.getRegistryRepositoryName());
        assertEquals(List.of(scene.ownerStorage(), APP),
                names(service.describeRepositories(null, scene.callerRegistryId(), scene.callerRegion())));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aRepositoryIsNeverGivenTheStorageOfAnotherRepositoryOfItsOwnAccountAndRegion(Scene scene) {
        arrange(scene);

        assertTrue(service.storageOfAnotherRepository(scene.ownerStorage(), scene.callerAccount(),
                scene.callerRegion(), scene.ownerStorage()));
        assertFalse(service.storageOfAnotherRepository(scene.ownerStorage(), scene.ownerAccount(),
                scene.ownerRegion(), APP));
        assertFalse(service.storageOfAnotherRepository(scene.callerStorage(), scene.callerAccount(),
                scene.callerRegion(), scene.ownerStorage()));
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aBareNameFromBeforeNamespacingKeepsItsStorageWhenNoRepositoryOwnsTheName(Scene scene) {
        service.createRepository(scene.ownerStorage(), scene.callerRegistryId(), null, null, null, null, null,
                scene.callerRegion());
        registry.create(scene.ownerStorage());
        String older = registry.put(scene.ownerStorage(), "older", manifest("bare"));
        service.recordImagePush(scene.callerAccount(), scene.callerRegion(), scene.ownerStorage(), older, PUSHED);

        PaginatedResult<ImageIdentifier> listed = service.listImages(scene.ownerStorage(), scene.callerRegistryId(),
                scene.callerRegion(), null, null);

        assertEquals(Set.of("older"), tagsOf(listed.items()));
        assertFalse(service.storageOfAnotherRepository(scene.ownerStorage(), scene.callerAccount(),
                scene.callerRegion(), scene.ownerStorage()));
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aRepositoryIsNotCreatedWhileAnOlderBareRepositoryStillStoresImagesUnderItsName(Scene scene) {
        service.createRepository(scene.ownerStorage(), scene.callerRegistryId(), null, null, null, null, null,
                scene.callerRegion());
        registry.create(scene.ownerStorage());
        String older = registry.put(scene.ownerStorage(), "older", manifest("bare"));
        service.recordImagePush(scene.callerAccount(), scene.callerRegion(), scene.ownerStorage(), older, PUSHED);

        AwsException refused = assertThrows(AwsException.class, () -> service.createRepository(APP,
                scene.callerRegistryId(), null, null, null, null, null, scene.callerRegion()));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(List.of(scene.ownerStorage()),
                names(service.describeRepositories(null, scene.callerRegistryId(), scene.callerRegion())));
        assertEquals(Set.of("older"), tagsOf(service.listImages(scene.ownerStorage(), scene.callerRegistryId(),
                scene.callerRegion(), null, null).items()));
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aRepositoryIsNotCreatedWhileAnOlderBareRepositoryHasItsNameStoredAsItsStorage(Scene scene) {
        service.createRepository(scene.ownerStorage(), scene.callerRegistryId(), null, null, null, null, null,
                scene.callerRegion());
        storeOlderMapping(scene);

        AwsException refused = assertThrows(AwsException.class, () -> service.createRepository(APP,
                scene.callerRegistryId(), null, null, null, null, null, scene.callerRegion()));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(List.of(scene.ownerStorage()),
                names(service.describeRepositories(null, scene.callerRegistryId(), scene.callerRegion())));
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aRepositoryIsNotCreatedWhileTheRegistryCannotSayWhereAnOlderBareRepositoryKeepsItsImages(Scene scene) {
        service.createRepository(scene.ownerStorage(), scene.callerRegistryId(), null, null, null, null, null,
                scene.callerRegion());
        when(registryManager.httpClient()).thenReturn(RegistryHttpClient.withoutCredential("http://127.0.0.1:1"));

        AwsException refused = assertThrows(AwsException.class, () -> service.createRepository(APP,
                scene.callerRegistryId(), null, null, null, null, null, scene.callerRegion()));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(List.of(scene.ownerStorage()),
                names(service.describeRepositories(null, scene.callerRegistryId(), scene.callerRegion())));
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aRepositoryIsCreatedWhenTheRepositoryNamedLikeItsStorageKeepsItsImagesElsewhere(Scene scene) {
        service.createRepository(scene.ownerStorage(), scene.callerRegistryId(), null, null, null, null, null,
                scene.callerRegion());
        registry.create(scene.callerStorage());
        registry.put(scene.callerStorage(), "own", manifest("namespaced"));

        Repository created = service.createRepository(APP, scene.callerRegistryId(), null, null, null, null, null,
                scene.callerRegion());

        assertEquals(APP, created.getRepositoryName());
        assertEquals(List.of(scene.ownerStorage(), APP),
                names(service.describeRepositories(null, scene.callerRegistryId(), scene.callerRegion())));
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void aRepositoryIsCreatedWhenNothingNamedLikeItsStorageHoldsImagesUnderThatName(Scene scene) {
        service.createRepository(scene.ownerStorage(), scene.callerRegistryId(), null, null, null, null, null,
                scene.callerRegion());

        Repository created = service.createRepository(APP, scene.callerRegistryId(), null, null, null, null, null,
                scene.callerRegion());

        assertEquals(APP, created.getRepositoryName());
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void putImageToSuchARepositoryWritesOnlyItsOwnStorage(Scene scene) {
        arrange(scene);
        String pushed = manifest("callers-push");

        service.putImage(scene.ownerStorage(), pushed, null, "v3", null, scene.callerRegistryId(),
                scene.callerRegion());

        assertEquals(Set.of(digest(pushed)), registry.digests(scene.callerStorage()));
        assertOwnerUntouched(scene);
    }

    // ------------------------------------------------------------
    // The API never resolves such a name to another scope's storage
    // ------------------------------------------------------------

    @ParameterizedTest
    @MethodSource("allScenes")
    void listImagesOfSuchARepositoryNeverReadsAnotherScopesStorage(Scene scene) {
        arrange(scene);

        PaginatedResult<ImageIdentifier> listed = service.listImages(scene.ownerStorage(), scene.callerRegistryId(),
                scene.callerRegion(), null, null);

        assertEquals(List.of(), listed.items());
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void describeImagesOfSuchARepositoryFindsNothingInAnotherScopesStorage(Scene scene) {
        arrange(scene);

        AwsException byTag = assertThrows(AwsException.class, () -> service.describeImages(scene.ownerStorage(),
                List.of(new ImageIdentifier(FIRST_TAG, null)), scene.callerRegistryId(), scene.callerRegion()));
        AwsException byDigest = assertThrows(AwsException.class, () -> service.describeImages(scene.ownerStorage(),
                List.of(new ImageIdentifier(null, firstDigest)), scene.callerRegistryId(), scene.callerRegion()));
        EcrService.DescribeImagesResult everything = service.describeImages(scene.ownerStorage(), null,
                scene.callerRegistryId(), scene.callerRegion());

        assertEquals("ImageNotFoundException", byTag.getErrorCode());
        assertEquals("ImageNotFoundException", byDigest.getErrorCode());
        assertEquals(List.of(), everything.imageDetails());
        assertEquals(List.of(), everything.failures());
        assertEquals(List.of(), callerPushRecords(scene));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void batchGetImageOfSuchARepositoryFindsNothingInAnotherScopesStorage(Scene scene) {
        arrange(scene);

        EcrService.BatchGetImageResult result = service.batchGetImage(scene.ownerStorage(),
                List.of(new ImageIdentifier(FIRST_TAG, null), new ImageIdentifier(null, secondDigest)), null,
                scene.callerRegistryId(), scene.callerRegion());

        assertEquals(List.of(), result.images());
        assertEquals(List.of("ImageNotFound", "ImageNotFound"), failureCodes(result.failures()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void batchDeleteImageOfSuchARepositoryDeletesNothingInAnotherScopesStorage(Scene scene) {
        arrange(scene);

        EcrService.BatchDeleteImageResult result = service.batchDeleteImage(scene.ownerStorage(),
                List.of(new ImageIdentifier(FIRST_TAG, null), new ImageIdentifier(null, secondDigest)),
                scene.callerRegistryId(), scene.callerRegion());

        assertEquals(List.of(), result.imageIds());
        assertEquals(List.of("ImageNotFound", "ImageNotFound"), failureCodes(result.failures()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void forceDeletingSuchARepositoryDeletesOnlyItsOwnStorage(Scene scene) {
        arrange(scene);

        Repository deleted = service.deleteRepository(scene.ownerStorage(), scene.callerRegistryId(), true,
                scene.callerRegion());

        assertEquals(scene.callerAccount(), deleted.getRegistryId());
        assertTrue(repositories.getForAccount(scene.callerAccount(), callerKey(scene)).isEmpty());
        verify(registryManager).deleteRepositoryStorageByInternalName(scene.callerStorage());
        verify(registryManager, never()).deleteRepositoryStorageByInternalName(scene.ownerStorage());
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void deletingSuchARepositoryIsNotRefusedForTheImagesOfAnotherScope(Scene scene) {
        arrange(scene);

        service.deleteRepository(scene.ownerStorage(), scene.callerRegistryId(), false, scene.callerRegion());

        assertTrue(repositories.getForAccount(scene.callerAccount(), callerKey(scene)).isEmpty());
        verify(registryManager, never()).deleteRepositoryStorageByInternalName(scene.ownerStorage());
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allDefaultCallerScenes")
    void theLifecycleSweepOfSuchARepositoryExpiresNothingInAnotherScopesStorage(Scene scene) {
        arrange(scene);
        service.putLifecyclePolicy(scene.ownerStorage(), null, KEEP_ONE, scene.callerRegion());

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

        Repository caller = repositories.getForAccount(DEFAULT_ACCOUNT, callerKey(scene)).orElseThrow();
        assertNull(caller.getRegistryRepositoryName());
        assertEquals(scene.callerStorage(),
                service.registryRepositoryName(scene.ownerStorage(), DEFAULT_ACCOUNT, scene.callerRegion()));
        assertEquals(scene.ownerStorage(), service.registryRepositoryName(APP, scene.ownerAccount(),
                scene.ownerRegion()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("defaultCallerScenes")
    void theCatalogReconcileRecoversTheOwnerOfAStorageNameInsteadOfSuchARepository(Scene scene) {
        service.createRepository(scene.ownerStorage(), null, null, null, null, null, null, scene.callerRegion());
        registry.create(scene.ownerStorage());
        registry.put(scene.ownerStorage(), FIRST_TAG, manifest("owner-first"));

        service.reconcileFromCatalog(registry.catalog());

        Repository caller = repositories.getForAccount(DEFAULT_ACCOUNT, callerKey(scene)).orElseThrow();
        assertNull(caller.getRegistryRepositoryName());
        Repository recovered = repositories.getForAccount(scene.ownerAccount(), ownerKey(scene)).orElseThrow();
        assertEquals(scene.ownerAccount(), recovered.getRegistryId());
        assertEquals(APP, recovered.getRepositoryName());
        assertNull(recovered.getRegistryRepositoryName());
        assertEquals(scene.ownerStorage(),
                service.registryRepositoryName(APP, scene.ownerAccount(), scene.ownerRegion()));
        assertEquals(scene.callerStorage(),
                service.registryRepositoryName(scene.ownerStorage(), DEFAULT_ACCOUNT, scene.callerRegion()));
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void theCatalogReconcileClearsAMappingAnOlderVersionStoredToAnotherRepositorysStorage(Scene scene) {
        arrange(scene);
        storeOlderMapping(scene);

        service.reconcileFromCatalog(List.of());

        Repository caller = repositories.getForAccount(scene.callerAccount(), callerKey(scene)).orElseThrow();
        assertNull(caller.getRegistryRepositoryName());
        assertEquals(scene.callerStorage(),
                service.registryRepositoryName(scene.ownerStorage(), scene.callerAccount(), scene.callerRegion()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allDefaultCallerScenes")
    void theCatalogReconcileClearsSuchAMappingWhateverTheCatalogHolds(Scene scene) {
        arrange(scene);
        storeOlderMapping(scene);

        service.reconcileFromCatalog(registry.catalog());

        Repository caller = repositories.getForAccount(DEFAULT_ACCOUNT, callerKey(scene)).orElseThrow();
        assertNull(caller.getRegistryRepositoryName());
        assertEquals(scene.callerStorage(),
                service.registryRepositoryName(scene.ownerStorage(), DEFAULT_ACCOUNT, scene.callerRegion()));
        assertEquals(scene.ownerStorage(),
                service.registryRepositoryName(APP, scene.ownerAccount(), scene.ownerRegion()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void theCatalogReconcileKeepsABareMappingWhileNoOtherRepositoryOwnsTheName(Scene scene) {
        service.createRepository(scene.ownerStorage(), scene.callerRegistryId(), null, null, null, null, null,
                scene.callerRegion());
        registry.create(scene.ownerStorage());
        storeOlderMapping(scene);

        service.reconcileFromCatalog(registry.catalog());

        Repository caller = repositories.getForAccount(scene.callerAccount(), callerKey(scene)).orElseThrow();
        assertEquals(scene.ownerStorage(), caller.getRegistryRepositoryName());
        assertEquals(scene.ownerStorage(),
                service.registryRepositoryName(scene.ownerStorage(), scene.callerAccount(), scene.callerRegion()));
        assertEquals(List.of(scene.ownerStorage()),
                names(service.describeRepositories(null, scene.callerRegistryId(), scene.callerRegion())));
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void theCatalogReconcileLeavesTheStorageToTheOlderBareRepositoryThatKeepsItsImagesThere(Scene scene) {
        service.createRepository(scene.ownerStorage(), scene.callerRegistryId(), null, null, null, null, null,
                scene.callerRegion());
        registry.create(scene.ownerStorage());
        registry.put(scene.ownerStorage(), "older", manifest("bare"));

        service.reconcileFromCatalog(registry.catalog());

        Repository older = repositories.getForAccount(scene.callerAccount(), callerKey(scene)).orElseThrow();
        assertEquals(scene.ownerStorage(), older.getRegistryRepositoryName());
        assertEquals(List.of(scene.ownerStorage()),
                names(service.describeRepositories(null, scene.callerRegistryId(), scene.callerRegion())));
        assertEquals(Set.of("older"), tagsOf(service.listImages(scene.ownerStorage(), scene.callerRegistryId(),
                scene.callerRegion(), null, null).items()));
    }

    @ParameterizedTest
    @MethodSource("sameScopeScenes")
    void anOlderBareRepositoryKeepsItsImagesWhenAnotherAccountHasARepositoryOfThatName(Scene scene) {
        service.createRepository(scene.ownerStorage(), scene.callerRegistryId(), null, null, null, null, null,
                scene.callerRegion());
        service.createRepository(scene.ownerStorage(), THIRD_ACCOUNT, null, null, null, null, null,
                scene.callerRegion());
        registry.create(scene.ownerStorage());
        registry.put(scene.ownerStorage(), "older", manifest("bare"));

        service.reconcileFromCatalog(registry.catalog());

        assertEquals(List.of(scene.ownerStorage()),
                names(service.describeRepositories(null, scene.callerRegistryId(), scene.callerRegion())));
        assertEquals(Set.of("older"), tagsOf(service.listImages(scene.ownerStorage(), scene.callerRegistryId(),
                scene.callerRegion(), null, null).items()));
        assertEquals(Set.of(), tagsOf(service.listImages(scene.ownerStorage(), THIRD_ACCOUNT, scene.callerRegion(),
                null, null).items()));
    }

    @ParameterizedTest
    @MethodSource("otherAccountSameScopeScenes")
    void theCatalogReconcileRecoversTheNamedRepositoryWhenTheOlderBareOneKeepsItsImagesElsewhere(Scene scene) {
        service.createRepository(scene.ownerStorage(), scene.callerRegistryId(), null, null, null, null, null,
                scene.callerRegion());
        registry.create(scene.callerStorage());
        registry.create(scene.ownerStorage());

        service.reconcileFromCatalog(registry.catalog());

        Repository older = repositories.getForAccount(scene.callerAccount(), callerKey(scene)).orElseThrow();
        assertNull(older.getRegistryRepositoryName());
        assertEquals(List.of(scene.ownerStorage(), APP),
                names(service.describeRepositories(null, scene.callerRegistryId(), scene.callerRegion())));
    }

    @ParameterizedTest
    @MethodSource("allDefaultCallerScenes")
    void theLifecyclePreviewOfSuchARepositoryNamesItsOwnStorage(Scene scene) {
        arrange(scene);

        EcrService.PreviewRepository captured = service.previewRepository(scene.ownerStorage(), null,
                scene.callerRegion());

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

        PaginatedResult<ImageIdentifier> listed = service.listImages(scene.ownerStorage(), scene.callerRegistryId(),
                scene.callerRegion(), null, null);
        AwsException described = assertThrows(AwsException.class, () -> service.describeImages(scene.ownerStorage(),
                List.of(new ImageIdentifier(FIRST_TAG, null)), scene.callerRegistryId(), scene.callerRegion()));
        EcrService.BatchGetImageResult fetched = service.batchGetImage(scene.ownerStorage(),
                List.of(new ImageIdentifier(FIRST_TAG, null)), null, scene.callerRegistryId(), scene.callerRegion());
        EcrService.BatchDeleteImageResult removed = service.batchDeleteImage(scene.ownerStorage(),
                List.of(new ImageIdentifier(null, firstDigest)), scene.callerRegistryId(), scene.callerRegion());

        assertEquals(List.of(), listed.items());
        assertEquals("ImageNotFoundException", described.getErrorCode());
        assertEquals(List.of(), fetched.images());
        assertEquals(List.of(), removed.imageIds());
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void aMappingAnOlderVersionStoredDoesNotLetDeletingTheRepositoryReachAnotherScope(Scene scene) {
        arrange(scene);
        storeOlderMapping(scene);

        service.deleteRepository(scene.ownerStorage(), scene.callerRegistryId(), true, scene.callerRegion());

        assertTrue(repositories.getForAccount(scene.callerAccount(), callerKey(scene)).isEmpty());
        verify(registryManager, never()).deleteRepositoryStorageByInternalName(scene.ownerStorage());
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void aMappingAnOlderVersionStoredDoesNotLetPutImageWriteToAnotherScope(Scene scene) {
        arrange(scene);
        storeOlderMapping(scene);
        String pushed = manifest("callers-push");

        service.putImage(scene.ownerStorage(), pushed, null, "v3", null, scene.callerRegistryId(),
                scene.callerRegion());

        assertEquals(Set.of(digest(pushed)), registry.digests(scene.callerStorage()));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void aMappingAnOlderVersionStoredDoesNotLetTheLayerCallsReachAnotherScope(Scene scene) {
        arrange(scene);
        storeOlderMapping(scene);

        EcrService.BatchCheckLayerAvailabilityResult checked = service.batchCheckLayerAvailability(
                scene.ownerStorage(), List.of(OWNER_LAYER), scene.callerRegistryId(), scene.callerRegion());
        service.initiateLayerUpload(scene.ownerStorage(), scene.callerRegistryId(), scene.callerRegion());

        assertEquals(List.of(), checked.layers());
        assertEquals(1, checked.failures().size());
        assertEquals("MissingLayerDigest", checked.failures().getFirst().failureCode());
        assertTrue(registry.requestsTo(scene.callerStorage()).stream()
                .anyMatch(request -> request.startsWith("POST ") && request.endsWith("/blobs/uploads/")));
        assertOwnerUntouched(scene);
    }

    @ParameterizedTest
    @MethodSource("allScenes")
    void aMappingAnOlderVersionStoredIsStillHandedToTheRegistryEndpointWhichRefusesIt(Scene scene) {
        arrange(scene);
        storeOlderMapping(scene);

        assertEquals(scene.ownerStorage(),
                service.registryRepositoryName(scene.ownerStorage(), scene.callerAccount(), scene.callerRegion()));
    }

    @ParameterizedTest
    @MethodSource("allDefaultCallerScenes")
    void theLifecyclePreviewRefusesAMappingAnOlderVersionStored(Scene scene) {
        arrange(scene);
        storeOlderMapping(scene);
        EcrService.PreviewRepository captured = service.previewRepository(scene.ownerStorage(), null,
                scene.callerRegion());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.previewPhysical(captured, registry.catalog()));

        assertEquals("ServerException", refused.getErrorCode());
        assertOwnerUntouched(scene);
    }

    // ------------------------------------------------------------
    // Fixture
    // ------------------------------------------------------------

    static Stream<Scene> scenes() {
        return Stream.of(
                new Scene("the default account, a name of another account", DEFAULT_ACCOUNT, REGION,
                        OTHER_ACCOUNT, REGION),
                new Scene("another account, a name of the default account", OTHER_ACCOUNT, REGION,
                        DEFAULT_ACCOUNT, REGION),
                new Scene("the default account, a name of another Region", DEFAULT_ACCOUNT, REGION,
                        DEFAULT_ACCOUNT, OTHER_REGION),
                new Scene("a third account, a name of another account", THIRD_ACCOUNT, REGION,
                        OTHER_ACCOUNT, REGION),
                new Scene("another account, a name of another Region of the same account", OTHER_ACCOUNT, REGION,
                        OTHER_ACCOUNT, OTHER_REGION));
    }

    static Stream<Scene> defaultCallerScenes() {
        return scenes().filter(scene -> DEFAULT_ACCOUNT.equals(scene.callerAccount()));
    }

    /** A caller creating a repository named like the storage of another repository of its own account and Region. */
    static Stream<Scene> sameScopeScenes() {
        return Stream.of(
                new Scene("the default account, a name of its own repository", DEFAULT_ACCOUNT, REGION,
                        DEFAULT_ACCOUNT, REGION),
                new Scene("another account, a name of its own repository", OTHER_ACCOUNT, REGION,
                        OTHER_ACCOUNT, REGION));
    }

    static Stream<Scene> otherAccountSameScopeScenes() {
        return sameScopeScenes().filter(scene -> !DEFAULT_ACCOUNT.equals(scene.callerAccount()));
    }

    static Stream<Scene> allScenes() {
        return Stream.concat(scenes(), sameScopeScenes());
    }

    static Stream<Scene> allDefaultCallerScenes() {
        return allScenes().filter(scene -> DEFAULT_ACCOUNT.equals(scene.callerAccount()));
    }

    /** One caller creating a repository whose name is the storage name of an owner's repository. */
    record Scene(String name, String callerAccount, String callerRegion, String ownerAccount, String ownerRegion) {

        String callerRegistryId() {
            return DEFAULT_ACCOUNT.equals(callerAccount) ? null : callerAccount;
        }

        String ownerRegistryId() {
            return DEFAULT_ACCOUNT.equals(ownerAccount) ? null : ownerAccount;
        }

        /** The storage name of the owner's repository, which is also the name the caller gives its own. */
        String ownerStorage() {
            return ownerAccount + "/" + ownerRegion + "/" + APP;
        }

        /** The storage name of the caller's repository. */
        String callerStorage() {
            return callerAccount + "/" + callerRegion + "/" + ownerStorage();
        }

        @Override
        public String toString() {
            return name;
        }
    }

    /** Everything an owner's repository holds that another scope's calls must leave as it was. */
    private record Snapshot(String repository, Map<String, String> pushRecords, Set<String> digests,
                            Map<String, String> tags) {}

    private void arrange(Scene scene) {
        service.createRepository(APP, scene.ownerRegistryId(), null, null, null, null, null, scene.ownerRegion());
        registry.create(scene.ownerStorage());
        firstDigest = registry.put(scene.ownerStorage(), FIRST_TAG, manifest("owner-first"));
        secondDigest = registry.put(scene.ownerStorage(), SECOND_TAG, manifest("owner-second"));
        registry.putBlob(scene.ownerStorage(), OWNER_LAYER);
        service.recordImagePush(scene.ownerAccount(), scene.ownerRegion(), APP, firstDigest, PUSHED);
        service.recordImagePush(scene.ownerAccount(), scene.ownerRegion(), APP, secondDigest, PUSHED.plusSeconds(60));
        ownerBefore = snapshotOwner(scene);

        Repository created = service.createRepository(scene.ownerStorage(), scene.callerRegistryId(), null, null,
                null, null, null, scene.callerRegion());
        assertEquals(scene.callerAccount(), created.getRegistryId());
        registry.clearRequests();
    }

    private void storeOlderMapping(Scene scene) {
        Repository stored = new Repository(repositories.getForAccount(scene.callerAccount(), callerKey(scene))
                .orElseThrow());
        stored.setRegistryRepositoryName(scene.ownerStorage());
        repositories.putForAccount(scene.callerAccount(), callerKey(scene), stored);
    }

    private void assertOwnerUntouched(Scene scene) {
        assertEquals(ownerBefore, snapshotOwner(scene));
        assertEquals(List.of(), registry.requestsTo(scene.ownerStorage()));
    }

    private Snapshot snapshotOwner(Scene scene) {
        Repository stored = repositories.getForAccount(scene.ownerAccount(), ownerKey(scene)).orElseThrow();
        String described = String.join("|", stored.getRepositoryGeneration(), stored.getRepositoryArn(),
                String.valueOf(stored.getRegistryRepositoryName()), String.valueOf(stored.getLifecyclePolicyText()),
                String.valueOf(stored.getImageTagMutability()), String.valueOf(stored.getTags()));
        String prefix = scene.ownerRegion() + "::" + scene.ownerAccount() + "::" + APP + "::";
        Map<String, String> records = new TreeMap<>();
        for (String key : pushRecords.keys()) {
            if (key.startsWith(prefix)) {
                ImageMetadata record = pushRecords.get(key).orElseThrow();
                records.put(key, record.getDigest() + "@" + record.getPushedAt());
            }
        }
        return new Snapshot(described, records, registry.digests(scene.ownerStorage()),
                registry.tags(scene.ownerStorage()));
    }

    private List<String> callerPushRecords(Scene scene) {
        String prefix = scene.callerRegion() + "::" + scene.callerAccount() + "::" + scene.ownerStorage() + "::";
        List<String> keys = new ArrayList<>();
        for (String key : pushRecords.keys()) {
            if (key.startsWith(prefix)) {
                keys.add(key);
            }
        }
        return keys;
    }

    private static String callerKey(Scene scene) {
        return scene.callerRegion() + "::" + scene.callerAccount() + "::" + scene.ownerStorage();
    }

    private static String ownerKey(Scene scene) {
        return scene.ownerRegion() + "::" + scene.ownerAccount() + "::" + APP;
    }

    private static List<String> names(List<Repository> listed) {
        return listed.stream().map(Repository::getRepositoryName).sorted().toList();
    }

    private static Set<String> tagsOf(List<ImageIdentifier> identifiers) {
        Set<String> tags = new HashSet<>();
        for (ImageIdentifier identifier : identifiers) {
            if (identifier.getImageTag() != null) {
                tags.add(identifier.getImageTag());
            }
        }
        return tags;
    }

    private static List<String> failureCodes(List<ImageFailure> failures) {
        return failures.stream().map(ImageFailure::getFailureCode).toList();
    }

    private static String manifest(String name) {
        return "{\"schemaVersion\":2,\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\",\"config\":{},"
                + "\"layers\":[],\"annotations\":{\"name\":\"" + name + "\"}}";
    }

    private static String digest(String manifest) {
        return "sha256:" + Digests.sha256Hex(manifest.getBytes(StandardCharsets.UTF_8));
    }

    /** The distribution API calls the service makes, over in-memory repositories, recording every request. */
    private static final class FakeRegistry implements AutoCloseable {
        private final HttpServer server;
        private final Map<String, Map<String, String>> manifests = new ConcurrentHashMap<>();
        private final Map<String, Map<String, String>> tags = new ConcurrentHashMap<>();
        private final Map<String, Set<String>> blobs = new ConcurrentHashMap<>();
        private final List<String> requests = new ArrayList<>();

        private FakeRegistry() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v2/", this::handle);
            server.start();
        }

        private int port() {
            return server.getAddress().getPort();
        }

        private synchronized void create(String repo) {
            manifests.put(repo, new TreeMap<>());
            tags.put(repo, new TreeMap<>());
        }

        private synchronized String put(String repo, String tag, String manifest) {
            String digest = digest(manifest);
            manifests.get(repo).put(digest, manifest);
            if (tag != null) {
                tags.get(repo).put(tag, digest);
            }
            return digest;
        }

        private synchronized void putBlob(String repo, String digest) {
            blobs.computeIfAbsent(repo, ignored -> new HashSet<>()).add(digest);
        }

        private synchronized void removeRepository(String repo) {
            manifests.remove(repo);
            tags.remove(repo);
            blobs.remove(repo);
        }

        private synchronized Set<String> digests(String repo) {
            return Set.copyOf(manifests.getOrDefault(repo, Map.of()).keySet());
        }

        private synchronized Map<String, String> tags(String repo) {
            return new TreeMap<>(tags.getOrDefault(repo, Map.of()));
        }

        private synchronized List<String> catalog() {
            return List.copyOf(manifests.keySet());
        }

        private synchronized void clearRequests() {
            requests.clear();
        }

        /** Every request that addressed the repository, as {@code METHOD path}. */
        private synchronized List<String> requestsTo(String repo) {
            return requests.stream().filter(request -> request.substring(request.indexOf(' ') + 1)
                    .startsWith(repo + "/")).toList();
        }

        private synchronized void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath().substring("/v2/".length());
            String method = exchange.getRequestMethod();
            requests.add(method + " " + path);
            if (path.equals("_catalog")) {
                send(exchange, 200, "{\"repositories\":[\"" + String.join("\",\"", manifests.keySet()) + "\"]}",
                        "application/json");
                return;
            }
            if (path.endsWith("/tags/list")) {
                tagList(exchange, path.substring(0, path.length() - "/tags/list".length()));
                return;
            }
            if (path.contains("/manifests/")) {
                int split = path.lastIndexOf("/manifests/");
                manifest(exchange, method, path.substring(0, split), path.substring(split + "/manifests/".length()));
                return;
            }
            if (path.endsWith("/blobs/uploads/") && method.equals("POST")) {
                String repo = path.substring(0, path.length() - "/blobs/uploads/".length());
                exchange.getResponseHeaders().add("Location", "/v2/" + repo + "/blobs/uploads/session");
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            if (path.contains("/blobs/") && method.equals("HEAD")) {
                int split = path.lastIndexOf("/blobs/");
                boolean held = blobs.getOrDefault(path.substring(0, split), Set.of())
                        .contains(path.substring(split + "/blobs/".length()));
                exchange.sendResponseHeaders(held ? 200 : 404, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        }

        private void tagList(HttpExchange exchange, String repo) throws IOException {
            Map<String, String> named = tags.get(repo);
            if (named == null) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            send(exchange, 200, "{\"name\":\"" + repo + "\",\"tags\":[" + (named.isEmpty() ? ""
                    : "\"" + String.join("\",\"", named.keySet()) + "\"") + "]}", "application/json");
        }

        private void manifest(HttpExchange exchange, String method, String repo, String reference)
                throws IOException {
            if (method.equals("PUT")) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String digest = digest(body);
                manifests.computeIfAbsent(repo, ignored -> new TreeMap<>()).put(digest, body);
                Map<String, String> named = tags.computeIfAbsent(repo, ignored -> new TreeMap<>());
                if (!reference.startsWith("sha256:")) {
                    named.put(reference, digest);
                }
                exchange.getResponseHeaders().add("Docker-Content-Digest", digest);
                exchange.sendResponseHeaders(201, -1);
                exchange.close();
                return;
            }
            Map<String, String> held = manifests.get(repo);
            String digest = held == null ? null : reference.startsWith("sha256:") ? reference
                    : tags.get(repo).get(reference);
            String body = digest == null ? null : held.get(digest);
            if (body == null) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            switch (method) {
                case "DELETE" -> {
                    held.remove(digest);
                    tags.get(repo).values().removeIf(digest::equals);
                    exchange.sendResponseHeaders(202, -1);
                    exchange.close();
                }
                case "HEAD" -> {
                    exchange.getResponseHeaders().add("Docker-Content-Digest", digest);
                    exchange.sendResponseHeaders(200, -1);
                    exchange.close();
                }
                default -> {
                    exchange.getResponseHeaders().add("Docker-Content-Digest", digest);
                    send(exchange, 200, body, "application/vnd.oci.image.manifest.v1+json");
                }
            }
        }

        private static void send(HttpExchange exchange, int status, String body, String contentType)
                throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", contentType);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
