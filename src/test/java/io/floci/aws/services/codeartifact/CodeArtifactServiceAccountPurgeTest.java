package io.floci.aws.services.codeartifact;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ClosedAccountLookup;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.codeartifact.CodeArtifactService.AuthorizationToken;
import io.floci.aws.services.codeartifact.model.CodeArtifactDomain;
import io.floci.aws.services.codeartifact.model.CodeArtifactPackageVersion;
import io.floci.aws.services.codeartifact.model.CodeArtifactRepository;
import io.floci.aws.services.codeartifact.model.PackageGroup;
import io.floci.aws.services.codeartifact.model.PackageOriginConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.TokenCreator;
import io.floci.aws.testing.ParallelLocks;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Closing an account must leave nothing of it in the service's own memory or files: its authorization tokens would
 * keep opening the repositories of a new account that reuses the id, and its repositories' sidecar storage would
 * keep their packages.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CodeArtifactServiceAccountPurgeTest {
    private static final String REGION = "us-east-1";
    private static final String CLOSED = "111111111111";
    private static final String OTHER = "222222222222";
    private static final byte[] CONTENT = "hello world".getBytes(StandardCharsets.UTF_8);

    private RegionResolver regionResolver;
    private RepositorySidecarManager npm;
    private RepositorySidecarManager maven;
    private RepositorySidecarManager pypi;
    private RepositorySidecarManager nuget;
    private RepositorySidecarManager cargo;
    private CodeArtifactService service;

    @BeforeEach
    void setUp() {
        regionResolver = mock(RegionResolver.class);
        when(regionResolver.buildArn(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                "arn:aws:" + invocation.getArgument(0, String.class) + ":" + invocation.getArgument(1, String.class)
                        + ":" + regionResolver.getAccountId() + ":" + invocation.getArgument(2, String.class));
        npm = sidecar("npm");
        maven = sidecar("maven");
        pypi = sidecar("pypi");
        nuget = sidecar("nuget");
        cargo = sidecar("cargo");
        service = newService(true, null);
    }

    @Test
    void purgeAccount_authorizationTokens_stopResolvingForTheClosedAccountOnly() {
        Seeded closed = seed(CLOSED);
        Seeded other = seed(OTHER);
        assertTrue(service.resolveAuthorizationToken(closed.token().token(), "dom").isPresent());

        service.purgeAccount(CLOSED);

        assertTrue(service.resolveAuthorizationToken(closed.token().token(), "dom").isEmpty());
        assertEquals(OTHER, service.resolveAuthorizationToken(other.token().token(), "dom").orElseThrow().owner());
    }

    @Test
    void closedAccount_authorizationToken_isRefusedFromTheMomentItCloses() {
        Seeded closed = seed(CLOSED);
        Seeded other = seed(OTHER);
        assertTrue(service.resolveAuthorizationToken(closed.token().token(), "dom").isPresent());

        close(CLOSED);

        assertTrue(service.resolveAuthorizationToken(closed.token().token(), "dom").isEmpty());
        assertEquals(OTHER, service.resolveAuthorizationToken(other.token().token(), "dom").orElseThrow().owner());
    }

    @Test
    void closedCallerAccount_tokenForAnotherAccountsDomain_isRefused() {
        Seeded domainOwner = seed(OTHER);
        as(CLOSED);
        AuthorizationToken token = service.getAuthorizationToken(REGION, "dom", OTHER, null, creatorIn(CLOSED), null);
        assertEquals(OTHER, service.resolveAuthorizationToken(token.token(), "dom").orElseThrow().owner());

        close(CLOSED);

        assertTrue(service.resolveAuthorizationToken(token.token(), "dom").isEmpty());
        assertEquals(OTHER, service.resolveAuthorizationToken(domainOwner.token().token(), "dom").orElseThrow()
                .owner());
    }

    @Test
    void purgeAccount_tokensIssuedToItsCallersForAnotherAccountsDomain_areDropped() {
        Seeded domainOwner = seed(OTHER);
        as(CLOSED);
        AuthorizationToken closedCallers = service.getAuthorizationToken(REGION, "dom", OTHER, null,
                creatorIn(CLOSED), null);
        AuthorizationToken ownersCallers = service.getAuthorizationToken(REGION, "dom", OTHER, null,
                creatorIn(OTHER), null);

        service.purgeAccount(CLOSED);

        assertTrue(service.resolveAuthorizationToken(closedCallers.token(), "dom").isEmpty());
        assertTrue(service.resolveAuthorizationToken(ownersCallers.token(), "dom").isPresent());
        assertTrue(service.resolveAuthorizationToken(domainOwner.token().token(), "dom").isPresent());
    }

    @Test
    void purgeAccount_containerBackedBookkeeping_isDroppedForTheClosedAccountOnly() {
        Seeded closed = seed(CLOSED);
        Seeded other = seed(OTHER);
        for (Seeded seeded : List.of(closed, other)) {
            as(seeded.account());
            recordBytes("maven", "com.example", "lib", 100L);
            service.forgetContainerBackedPackage(REGION, "dom", null, "repo", mavenId(seeded), "maven",
                    "com.example", "gone");
            stubPypiVersion(seeded);
            long fence = service.currentContainerBackedVersionFence(REGION, "dom", null, "repo", "pypi", null,
                    "demo", "1.0.0");
            service.recordPublishedPackageVersionReadme(REGION, "dom", null, "repo", "pypi", null, "demo", "1.0.0",
                    "a readme", fence);
            service.updatePackageVersionsStatus(REGION, "dom", null, "repo", "pypi", null, "demo",
                    List.of("1.0.0"), null, null, "Unlisted");
        }
        as(CLOSED);
        assertEquals(100L, service.describeDomain(REGION, "dom", null).assetSizeBytes());
        assertTrue(fence("gone") > 0L);
        assertEquals("a readme", readme());

        service.purgeAccount(CLOSED);

        as(CLOSED);
        assertEquals(0L, service.describeDomain(REGION, "dom", null).assetSizeBytes());
        assertEquals(0L, fence("gone"));
        assertThrows(AwsException.class, this::readme);
        assertEquals(Map.of(), overrides());
        as(OTHER);
        assertEquals(100L, service.describeDomain(REGION, "dom", null).assetSizeBytes());
        assertTrue(fence("gone") > 0L);
        assertEquals("a readme", readme());
        assertEquals(Map.of("demo", Map.of("1.0.0", "Unlisted")), overrides());
    }

    @Test
    void purgeAccount_inMemoryAssetContent_isDroppedForTheClosedAccountOnly() {
        seed(CLOSED);
        seed(OTHER);
        publishGeneric(CLOSED);
        publishGeneric(OTHER);

        service.purgeAccount(CLOSED);

        assertEquals(0, assetContent(CLOSED).length);
        assertEquals("hello world", new String(assetContent(OTHER), StandardCharsets.UTF_8));
    }

    @Test
    void purgeAccount_assetFiles_areDeletedForTheClosedAccountOnly(@TempDir Path dir) throws IOException {
        Path assets = dir.resolve("codeartifact-assets");
        service = newService(false, assets);
        seed(CLOSED);
        seed(OTHER);
        publishGeneric(CLOSED);
        publishGeneric(OTHER);
        assertTrue(Files.isDirectory(assets.resolve(CLOSED)));

        service.purgeAccount(CLOSED);

        assertFalse(Files.exists(assets.resolve(CLOSED)));
        assertEquals("hello world", new String(assetContent(OTHER), StandardCharsets.UTF_8));
    }

    @Test
    void purgeAccount_repositories_releaseTheirSidecarStorageForTheClosedAccountOnly() {
        Seeded closed = seed(CLOSED);
        Seeded other = seed(OTHER);

        service.purgeAccount(CLOSED);

        Map<String, RepositorySidecarManager> managers = Map.of("npm", npm, "maven", maven, "pypi", pypi,
                "nuget", nuget, "cargo", cargo);
        managers.forEach((format, manager) -> {
            String closedId = closed.repository().getSidecarContainerIds().get(format);
            String otherId = other.repository().getSidecarContainerIds().get(format);
            verify(manager).release(closedId);
            verify(manager, never()).release(otherId);
        });
    }

    @Test
    void purgeAccount_failingSidecarRelease_releasesTheRestThenFailsAndSucceedsOnRetry() {
        Seeded closed = seed(CLOSED);
        String failingId = mavenId(closed);
        doThrow(new IllegalStateException("sidecar down")).when(maven).release(failingId);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> service.purgeAccount(CLOSED));

        assertEquals(1, failure.getSuppressed().length);
        Map<String, RepositorySidecarManager> others = Map.of("npm", npm, "pypi", pypi, "nuget", nuget,
                "cargo", cargo);
        others.forEach((format, manager) -> {
            String closedId = closed.repository().getSidecarContainerIds().get(format);
            verify(manager).release(closedId);
        });
        assertTrue(service.resolveAuthorizationToken(closed.token().token(), "dom").isEmpty());

        doNothing().when(maven).release(failingId);
        service.purgeAccount(CLOSED);

        verify(maven, times(2)).release(failingId);
    }

    @Test
    void purgeAccount_unknownAccount_leavesTheOthersAlone() {
        Seeded other = seed(OTHER);

        service.purgeAccount("333333333333");

        assertEquals(OTHER, service.resolveAuthorizationToken(other.token().token(), "dom").orElseThrow().owner());
        verify(maven, never()).release(mavenId(other));
    }

    private record Seeded(String account, CodeArtifactRepository repository, AuthorizationToken token) {}

    private Seeded seed(String account) {
        as(account);
        service.createDomain(REGION, "dom", null, Map.of());
        CodeArtifactRepository repository = service.createRepository(REGION, "dom", null, "repo", null, null,
                Map.of());
        AuthorizationToken token = service.getAuthorizationToken(REGION, "dom", null, null);
        return new Seeded(account, repository, token);
    }

    private void as(String account) {
        when(regionResolver.getAccountId()).thenReturn(account);
    }

    private static TokenCreator creatorIn(String account) {
        String arn = "arn:aws:iam::" + account + ":user/dev";
        return new TokenCreator(new IamService.CallerArns(arn, arn, "User", "AIDADEV", "dev", false, Map.of()),
                account, null);
    }

    @SuppressWarnings("unchecked")
    private void close(String accountId) {
        Instance<ClosedAccountLookup> lookup = mock(Instance.class);
        when(lookup.isResolvable()).thenReturn(true);
        when(lookup.get()).thenReturn(accountId::equals);
        service.closedAccountLookup = lookup;
    }

    private static String mavenId(Seeded seeded) {
        return seeded.repository().getSidecarContainerIds().get("maven");
    }

    private void stubPypiVersion(Seeded seeded) {
        when(pypi.listPackageVersions(seeded.repository().getSidecarContainerIds().get("pypi"), "dom", "repo", null,
                "demo")).thenReturn(List.of(new RepositorySidecarManager.PackageVersionTimestamp("1.0.0", null)));
    }

    private void recordBytes(String format, String namespace, String packageName, long bytes) {
        long fence = service.currentContainerBackedPackageFence(REGION, "dom", null, "repo", format, namespace,
                packageName);
        service.recordContainerBackedAssetBytes(REGION, "dom", null, "repo", format, namespace, packageName, bytes,
                fence);
    }

    private long fence(String packageName) {
        return service.currentContainerBackedPackageFence(REGION, "dom", null, "repo", "maven", "com.example",
                packageName);
    }

    private String readme() {
        return service.getPackageVersionReadme(REGION, "dom", null, "repo", "pypi", null, "demo", "1.0.0").readme();
    }

    private Map<String, Map<String, String>> overrides() {
        return service.containerBackedOverriddenVersionStatusesByRepository(REGION, "dom", null, "repo", "pypi");
    }

    private void publishGeneric(String account) {
        as(account);
        service.publishPackageVersion(REGION, "dom", null, "repo", "generic", null, "my-pkg", "1.0.0", "a.txt",
                Digests.sha256Hex(CONTENT), "false", CONTENT);
    }

    private byte[] assetContent(String account) {
        as(account);
        return service.getPackageVersionAsset(REGION, "dom", null, "repo", "generic", null, "my-pkg", "1.0.0",
                "a.txt", null).asset().getContent();
    }

    private static RepositorySidecarManager sidecar(String format) {
        RepositorySidecarManager manager = mock(RepositorySidecarManager.class);
        when(manager.format()).thenReturn(format);
        return manager;
    }

    private CodeArtifactService newService(boolean inMemory, Path assetRoot) {
        AccountAwareStorageBackend<CodeArtifactDomain> domains = AccountAwareStorageBackend.inMemory(CLOSED);
        AccountAwareStorageBackend<CodeArtifactRepository> repositories = AccountAwareStorageBackend.inMemory(CLOSED);
        AccountAwareStorageBackend<CodeArtifactPackageVersion> packageVersions =
                AccountAwareStorageBackend.inMemory(CLOSED);
        AccountAwareStorageBackend<PackageOriginConfig> originConfigs = AccountAwareStorageBackend.inMemory(CLOSED);
        AccountAwareStorageBackend<PackageGroup> packageGroups = AccountAwareStorageBackend.inMemory(CLOSED);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.effectiveBaseUrl()).thenReturn("http://localhost:4566");
        return new CodeArtifactService(domains, repositories, packageVersions, originConfigs, packageGroups,
                regionResolver, config, inMemory, assetRoot,
                new CodeArtifactSidecarRegistry(List.of(npm, maven, pypi, nuget, cargo)));
    }
}
