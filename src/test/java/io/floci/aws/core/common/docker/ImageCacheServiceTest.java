package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InfoCmd;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.ListImagesCmd;
import com.github.dockerjava.api.command.PullImageCmd;
import com.github.dockerjava.api.command.PullImageResultCallback;
import com.github.dockerjava.api.exception.DockerClientException;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.exception.UnauthorizedException;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.Image;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.PullResponseItem;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.LogRecord;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ImageCacheServiceTest {

    private static final String IMAGE = "public.ecr.aws/docker/library/alpine:latest";
    private static final String REGISTRY_REPO = "registry.example:5000/app";
    private static final String REGISTRY_IMAGE = REGISTRY_REPO + ":latest";
    private static final String LOCAL_IMAGE = "app-local:latest";
    private static final String PINNED_DIGEST = "sha256:" + "a3".repeat(32);
    private static final String PINNED_IMAGE = "registry:2@" + PINNED_DIGEST;

    @Test
    void suppliedCredentialReachesRegistryEvenWhenImageWasAlreadyResolved() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store(REGISTRY_IMAGE, image("sha256:cached"));
        daemon.registry.put(REGISTRY_IMAGE, image("sha256:authorized"));
        ImageCacheService service = newService(daemon.client);
        assertEquals("sha256:cached", service.ensureImageExists(REGISTRY_IMAGE));
        AuthConfig credential = new AuthConfig().withRegistryAddress("registry.example:5000")
                .withUsername("AWS").withPassword("per-pull");

        assertEquals("sha256:authorized", service.ensureImageExists(REGISTRY_IMAGE, null, credential));
        assertEquals(1, daemon.pulls.get());
        assertEquals(1, daemon.pullCredentials.size());
        AuthConfig forwarded = daemon.pullCredentials.getFirst();
        assertEquals(credential.getUsername(), forwarded.getUsername());
        assertEquals(credential.getPassword(), forwarded.getPassword());
        assertEquals(credential.getRegistryAddress(), forwarded.getRegistryAddress());
    }

    @Test
    void suppliedCredentialCannotFallBackToLocalImageAfterRegistryDenial() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store(REGISTRY_IMAGE, image("sha256:cached"));
        ImageCacheService service = newService(daemon.client);
        AuthConfig credential = new AuthConfig().withRegistryAddress("registry.example:5000")
                .withUsername("AWS").withPassword("per-pull");
        when(daemon.client.pullImageCmd(REGISTRY_IMAGE)).thenThrow(new UnauthorizedException("denied"));

        for (ImagePullPolicy behavior : ImagePullPolicy.values()) {
            assertThrows(UnauthorizedException.class,
                    () -> service.resolveForLaunch(REGISTRY_IMAGE, behavior, null, credential));
        }
        assertThrows(UnauthorizedException.class,
                () -> service.ensureImageExists(REGISTRY_IMAGE, null, credential));
    }

    @Test
    void credentialsAreRequestedOnlyAfterTheImageLockIsAcquired() throws Exception {
        DockerClient docker = mock(DockerClient.class);
        PullImageCmd pull = mock(PullImageCmd.class, RETURNS_SELF);
        PullImageResultCallback callback = mock(PullImageResultCallback.class);
        InspectImageCmd inspect = mock(InspectImageCmd.class);
        when(docker.pullImageCmd(REGISTRY_IMAGE)).thenReturn(pull);
        when(pull.exec(any(PullImageResultCallback.class))).thenReturn(callback);
        when(docker.inspectImageCmd(REGISTRY_IMAGE)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(image("sha256:authorized"));
        CountDownLatch firstPullStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstPull = new CountDownLatch(1);
        AtomicInteger pulls = new AtomicInteger();
        when(callback.awaitCompletion(anyLong(), any())).thenAnswer(invocation -> {
            if (pulls.incrementAndGet() == 1) {
                firstPullStarted.countDown();
                assertTrue(releaseFirstPull.await(5, TimeUnit.SECONDS));
            }
            return true;
        });
        AtomicInteger generation = new AtomicInteger();
        AtomicInteger secondCredentialGeneration = new AtomicInteger(-1);
        Supplier<AuthConfig> firstCredentials = () -> credentials("first");
        Supplier<AuthConfig> secondCredentials = () -> {
            secondCredentialGeneration.set(generation.get());
            return credentials("second");
        };
        ImageCacheService service = newService(docker);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread first = new Thread(() -> {
            try {
                service.resolveForLaunchWithCredentials(REGISTRY_IMAGE, ImagePullPolicy.ALWAYS,
                        "linux/amd64", firstCredentials);
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        Thread second = new Thread(() -> {
            try {
                service.resolveForLaunchWithCredentials(REGISTRY_IMAGE, ImagePullPolicy.ALWAYS,
                        "linux/amd64", secondCredentials);
            } catch (Throwable error) {
                failure.compareAndSet(null, error);
            }
        });
        try {
            first.start();
            assertTrue(firstPullStarted.await(5, TimeUnit.SECONDS));
            second.start();
            await().atMost(5, TimeUnit.SECONDS).until(() -> second.getState() == Thread.State.BLOCKED);
            assertEquals(-1, secondCredentialGeneration.get());
            generation.incrementAndGet();
            releaseFirstPull.countDown();
            first.join(5000);
            second.join(5000);
            assertEquals(1, secondCredentialGeneration.get());
            assertEquals(2, pulls.get());
            assertFalse(first.isAlive());
            assertFalse(second.isAlive());
            assertNull(failure.get());
        } finally {
            releaseFirstPull.countDown();
            first.interrupt();
            second.interrupt();
            first.join(5000);
            second.join(5000);
        }
    }

    @Test
    void transientRetryRequestsFreshCredentialsForTheNextAttempt() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.registry.put(REGISTRY_IMAGE, image("sha256:authorized"));
        PullImageCmd successfulPull = daemon.client.pullImageCmd(REGISTRY_IMAGE);
        doThrow(new InternalServerErrorException("temporary registry failure")).doReturn(successfulPull)
                .when(daemon.client).pullImageCmd(REGISTRY_IMAGE);
        AtomicInteger attempts = new AtomicInteger();
        ImageCacheService service = newService(daemon.client);
        assertEquals("sha256:authorized", service.ensureImageExistsWithCredentials(REGISTRY_IMAGE, "linux/amd64",
                () -> credentials("attempt-" + attempts.incrementAndGet())));
        assertEquals(2, attempts.get());
        assertEquals("attempt-2", daemon.pullCredentials.getFirst().getPassword());
    }

    private static AuthConfig credentials(String password) {
        return new AuthConfig().withRegistryAddress("registry.example:5000").withUsername("AWS").withPassword(password);
    }

    @Test
    void pullsImageWhenInspectionReportsNotFound() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectImage = mock(InspectImageCmd.class);
        PullImageCmd pullImage = mock(PullImageCmd.class);
        PullImageResultCallback callback = completedPull();
        when(dockerClient.inspectImageCmd(IMAGE)).thenReturn(inspectImage);
        when(inspectImage.exec()).thenThrow(new NotFoundException("image not found"))
                .thenReturn(new InspectImageResponse()
                        .withId("sha256:native")
                        .withOs("linux")
                        .withArch("amd64"));
        when(dockerClient.pullImageCmd(IMAGE)).thenReturn(pullImage);
        when(pullImage.withAuthConfig(any())).thenReturn(pullImage);
        when(pullImage.exec(any(PullImageResultCallback.class))).thenReturn(callback);

        newService(dockerClient).ensureImageExists(IMAGE);

        verify(pullImage).exec(any(PullImageResultCallback.class));
        verify(pullImage, never()).withPlatform(nullable(String.class));
        verify(callback).awaitCompletion(300, TimeUnit.SECONDS);
    }

    @Test
    void eachPullAttemptWaitsAsLongAsTheConfiguredImagePullTimeout() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectImage = mock(InspectImageCmd.class);
        PullImageCmd pullImage = mock(PullImageCmd.class);
        PullImageResultCallback callback = completedPull();
        when(dockerClient.inspectImageCmd(IMAGE)).thenReturn(inspectImage);
        when(inspectImage.exec()).thenThrow(new NotFoundException("image not found"))
                .thenReturn(new InspectImageResponse()
                        .withId("sha256:native")
                        .withOs("linux")
                        .withArch("amd64"));
        when(dockerClient.pullImageCmd(IMAGE)).thenReturn(pullImage);
        when(pullImage.withAuthConfig(any())).thenReturn(pullImage);
        when(pullImage.exec(any(PullImageResultCallback.class))).thenReturn(callback);

        newService(dockerClient, 1800).ensureImageExists(IMAGE);

        verify(callback).awaitCompletion(1800, TimeUnit.SECONDS);
    }

    @Test
    void propagatesImageInspectionFailureWithoutPulling() {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectImage = mock(InspectImageCmd.class);
        DockerClientException failure = new DockerClientException("daemon unavailable");
        when(dockerClient.inspectImageCmd(IMAGE)).thenReturn(inspectImage);
        when(inspectImage.exec()).thenThrow(failure);

        DockerClientException thrown = assertThrows(DockerClientException.class,
                () -> newService(dockerClient).ensureImageExists(IMAGE));

        assertSame(failure, thrown);
        verify(dockerClient, never()).pullImageCmd(IMAGE);
    }

    @Test
    void pullsRequestedPlatformWhenLocalImageArchitectureDoesNotMatch() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectImage = mock(InspectImageCmd.class);
        PullImageCmd pullImage = mock(PullImageCmd.class);
        PullImageResultCallback callback = completedPull();
        when(dockerClient.inspectImageCmd(IMAGE)).thenReturn(inspectImage);
        when(inspectImage.exec()).thenReturn(
                new InspectImageResponse().withOs("linux").withArch("amd64"),
                new InspectImageResponse().withId("sha256:arm64").withOs("linux").withArch("arm64"));
        when(dockerClient.pullImageCmd(IMAGE)).thenReturn(pullImage);
        when(pullImage.withAuthConfig(any())).thenReturn(pullImage);
        when(pullImage.withPlatform("linux/arm64")).thenReturn(pullImage);
        when(pullImage.exec(any(PullImageResultCallback.class))).thenReturn(callback);

        String resolvedImage = newService(dockerClient)
                .ensureImageExists(IMAGE, "linux/arm64");

        assertEquals("sha256:arm64", resolvedImage);
        verify(pullImage).withPlatform("linux/arm64");
        verify(callback).awaitCompletion(300, TimeUnit.SECONDS);
    }

    @Test
    void needsAPullOnlyWithoutALocalImageOfTheDaemonsPlatform() {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectImage = mock(InspectImageCmd.class);
        when(dockerClient.inspectImageCmd(IMAGE)).thenReturn(inspectImage);
        when(inspectImage.exec())
                .thenReturn(new InspectImageResponse().withId("sha256:amd64").withOs("linux").withArch("amd64"))
                .thenReturn(new InspectImageResponse().withId("sha256:arm64").withOs("linux").withArch("arm64"))
                .thenThrow(new NotFoundException("No such image"));
        ImageCacheService service = newService(dockerClient, "arm64");

        assertTrue(service.needsPull(IMAGE), "an image of another platform");
        assertFalse(service.needsPull(IMAGE));
        assertTrue(service.needsPull(IMAGE), "no image");
        verify(dockerClient, never()).pullImageCmd(IMAGE);
    }

    @Test
    void acceptsThePulledImageWhenInspectionReportsTheHostVariant() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectImage = mock(InspectImageCmd.class);
        PullImageCmd pullImage = mock(PullImageCmd.class);
        PullImageResultCallback callback = completedPull();
        when(dockerClient.inspectImageCmd(IMAGE)).thenReturn(inspectImage);
        // Docker 29's containerd image store answers for the index, so with the host's variant
        // already local it keeps reporting that architecture after the foreign pull.
        when(inspectImage.exec()).thenReturn(
                new InspectImageResponse().withOs("linux").withArch("arm64"),
                new InspectImageResponse().withId("sha256:index").withOs("linux").withArch("arm64"));
        when(dockerClient.pullImageCmd(IMAGE)).thenReturn(pullImage);
        when(pullImage.withAuthConfig(any())).thenReturn(pullImage);
        when(pullImage.withPlatform("linux/amd64")).thenReturn(pullImage);
        when(pullImage.exec(any(PullImageResultCallback.class))).thenReturn(callback);

        String resolvedImage = newService(dockerClient)
                .ensureImageExists(IMAGE, "linux/amd64");

        assertEquals("sha256:index", resolvedImage);
        verify(pullImage).withPlatform("linux/amd64");
    }

    @Test
    void acceptsThePulledImageWhenInspectionReportsNoPlatform() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectImage = mock(InspectImageCmd.class);
        PullImageCmd pullImage = mock(PullImageCmd.class);
        PullImageResultCallback callback = completedPull();
        when(dockerClient.inspectImageCmd(IMAGE)).thenReturn(inspectImage);
        // The same store with no other variant local: the index it pulled describes no platform
        // at all.
        when(inspectImage.exec()).thenThrow(new NotFoundException("image not found"))
                .thenReturn(new InspectImageResponse().withId("sha256:index").withOs("").withArch(""));
        when(dockerClient.pullImageCmd(IMAGE)).thenReturn(pullImage);
        when(pullImage.withAuthConfig(any())).thenReturn(pullImage);
        when(pullImage.withPlatform("linux/amd64")).thenReturn(pullImage);
        when(pullImage.exec(any(PullImageResultCallback.class))).thenReturn(callback);

        String resolvedImage = newService(dockerClient)
                .ensureImageExists(IMAGE, "linux/amd64");

        assertEquals("sha256:index", resolvedImage);
        verify(pullImage).withPlatform("linux/amd64");
    }

    @Test
    void skipsPullWhenLocalImageMatchesRequestedPlatform() {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectImage = mock(InspectImageCmd.class);
        when(dockerClient.inspectImageCmd(IMAGE)).thenReturn(inspectImage);
        when(inspectImage.exec()).thenReturn(new InspectImageResponse()
                .withId("sha256:arm64")
                .withOs("linux")
                .withArch("arm64"));

        String resolvedImage = newService(dockerClient)
                .ensureImageExists(IMAGE, "linux/arm64");

        assertEquals("sha256:arm64", resolvedImage);
        verify(dockerClient, never()).pullImageCmd(IMAGE);
    }

    @Test
    void keepsDifferentPlatformsAsSeparateCacheRequests() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectImage = mock(InspectImageCmd.class);
        PullImageCmd pullImage = mock(PullImageCmd.class);
        PullImageResultCallback callback = completedPull();
        when(dockerClient.inspectImageCmd(IMAGE)).thenReturn(inspectImage);
        when(inspectImage.exec()).thenReturn(
                new InspectImageResponse().withOs("linux").withArch("amd64"),
                new InspectImageResponse().withId("sha256:arm64").withOs("linux").withArch("arm64"),
                new InspectImageResponse().withOs("linux").withArch("arm64"),
                new InspectImageResponse().withId("sha256:amd64").withOs("linux").withArch("amd64"));
        when(dockerClient.pullImageCmd(IMAGE)).thenReturn(pullImage);
        when(pullImage.withAuthConfig(any())).thenReturn(pullImage);
        when(pullImage.withPlatform("linux/arm64")).thenReturn(pullImage);
        when(pullImage.withPlatform("linux/amd64")).thenReturn(pullImage);
        when(pullImage.exec(any(PullImageResultCallback.class))).thenReturn(callback);

        ImageCacheService service = newService(dockerClient);
        String armImage = service.ensureImageExists(IMAGE, "linux/arm64");
        String amdImage = service.ensureImageExists(IMAGE, "linux/amd64");

        assertEquals("sha256:arm64", armImage);
        assertEquals("sha256:amd64", amdImage);
        verify(pullImage).withPlatform("linux/arm64");
        verify(pullImage).withPlatform("linux/amd64");
    }

    @Test
    void restoresDaemonDefaultImageAfterPlatformSpecificPull() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectImage = mock(InspectImageCmd.class);
        PullImageCmd pullImage = mock(PullImageCmd.class);
        PullImageResultCallback callback = completedPull();
        when(dockerClient.inspectImageCmd(IMAGE)).thenReturn(inspectImage);
        when(inspectImage.exec()).thenThrow(new NotFoundException("image not found"))
                .thenReturn(new InspectImageResponse()
                        .withId("sha256:arm64")
                        .withOs("linux")
                        .withArch("arm64"),
                        new InspectImageResponse()
                                .withId("sha256:arm64")
                                .withOs("linux")
                                .withArch("arm64"),
                        new InspectImageResponse()
                                .withId("sha256:amd64")
                                .withOs("linux")
                                .withArch("amd64"));
        when(dockerClient.pullImageCmd(IMAGE)).thenReturn(pullImage);
        when(pullImage.withAuthConfig(any())).thenReturn(pullImage);
        when(pullImage.withPlatform("linux/arm64")).thenReturn(pullImage);
        when(pullImage.exec(any(PullImageResultCallback.class))).thenReturn(callback);

        ImageCacheService service = newService(dockerClient);
        service.ensureImageExists(IMAGE, "linux/arm64");
        service.ensureImageExists(IMAGE);

        verify(pullImage, times(2)).exec(any(PullImageResultCallback.class));
        verify(pullImage).withPlatform("linux/arm64");
    }

    @Test
    void repullsPlatformImageWhenCachedImageWasRemoved() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectImage = mock(InspectImageCmd.class);
        InspectImageCmd inspectCachedImage = mock(InspectImageCmd.class);
        PullImageCmd pullImage = mock(PullImageCmd.class);
        PullImageResultCallback callback = completedPull();
        when(dockerClient.inspectImageCmd(IMAGE)).thenReturn(inspectImage);
        when(dockerClient.inspectImageCmd("sha256:arm64-old")).thenReturn(inspectCachedImage);
        when(inspectImage.exec()).thenReturn(
                new InspectImageResponse()
                        .withId("sha256:arm64-old")
                        .withOs("linux")
                        .withArch("arm64"),
                new InspectImageResponse().withOs("linux").withArch("amd64"),
                new InspectImageResponse()
                        .withId("sha256:arm64-new")
                        .withOs("linux")
                        .withArch("arm64"));
        when(inspectCachedImage.exec()).thenThrow(new NotFoundException("image was removed"));
        when(dockerClient.pullImageCmd(IMAGE)).thenReturn(pullImage);
        when(pullImage.withAuthConfig(any())).thenReturn(pullImage);
        when(pullImage.withPlatform("linux/arm64")).thenReturn(pullImage);
        when(pullImage.exec(any(PullImageResultCallback.class))).thenReturn(callback);

        ImageCacheService service = newService(dockerClient);
        assertEquals("sha256:arm64-old", service.ensureImageExists(IMAGE, "linux/arm64"));

        assertEquals("sha256:arm64-new", service.ensureImageExists(IMAGE, "linux/arm64"));
        verify(pullImage).exec(any(PullImageResultCallback.class));
    }

    @Test
    void repullsDefaultImageWhenCachedImageWasRemoved() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        InspectImageCmd inspectImage = mock(InspectImageCmd.class);
        InspectImageCmd inspectCachedImage = mock(InspectImageCmd.class);
        PullImageCmd pullImage = mock(PullImageCmd.class);
        PullImageResultCallback callback = completedPull();
        when(dockerClient.inspectImageCmd(IMAGE)).thenReturn(inspectImage);
        when(dockerClient.inspectImageCmd("sha256:default-old")).thenReturn(inspectCachedImage);
        when(inspectImage.exec())
                .thenReturn(new InspectImageResponse()
                        .withId("sha256:default-old")
                        .withOs("linux")
                        .withArch("amd64"))
                .thenThrow(new NotFoundException("image not found locally"))
                .thenReturn(new InspectImageResponse()
                        .withId("sha256:default-new")
                        .withOs("linux")
                        .withArch("amd64"));
        when(inspectCachedImage.exec()).thenThrow(new NotFoundException("image was removed"));
        when(dockerClient.pullImageCmd(IMAGE)).thenReturn(pullImage);
        when(pullImage.withAuthConfig(any())).thenReturn(pullImage);
        when(pullImage.exec(any(PullImageResultCallback.class))).thenReturn(callback);

        ImageCacheService service = newService(dockerClient);
        assertEquals("sha256:default-old", service.ensureImageExists(IMAGE));

        assertEquals("sha256:default-new", service.ensureImageExists(IMAGE));
        verify(pullImage).exec(any(PullImageResultCallback.class));
    }

    @Test
    void succeedsOnFirstAttempt() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ImageCacheService.runWithRetry(IMAGE, 3, 1L, calls::incrementAndGet);
        assertEquals(1, calls.get());
    }

    @Test
    void retriesOnTransient500AndSucceeds() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
            int attempt = calls.incrementAndGet();
            if (attempt < 3) {
                throw new InternalServerErrorException(
                        "Status 500: {\"message\":\"toomanyrequests: Rate exceeded\"}");
            }
        });
        assertEquals(3, calls.get());
    }

    @Test
    void exhaustsAttemptsAndRethrowsLast500() {
        AtomicInteger calls = new AtomicInteger();
        InternalServerErrorException ex = assertThrows(InternalServerErrorException.class,
                () -> ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
                    calls.incrementAndGet();
                    throw new InternalServerErrorException("backend unavailable");
                }));
        assertEquals(3, calls.get());
        assertTrue(ex.getMessage().contains("backend unavailable"));
    }

    @Test
    void doesNotRetryOnNotFound() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(NotFoundException.class,
                () -> ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
                    calls.incrementAndGet();
                    throw new NotFoundException("manifest unknown");
                }));
        assertEquals(1, calls.get());
    }

    @Test
    void doesNotRetryOnUnauthorized() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(UnauthorizedException.class,
                () -> ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
                    calls.incrementAndGet();
                    throw new UnauthorizedException("denied");
                }));
        assertEquals(1, calls.get());
    }

    @Test
    void doesNotRetryOnGenericDockerException() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(DockerException.class,
                () -> ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
                    calls.incrementAndGet();
                    throw new DockerException("connection refused", -1);
                }));
        assertEquals(1, calls.get());
    }

    @Test
    void retriesOnPullWrapperDockerClientExceptionAndSucceeds() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
            if (calls.incrementAndGet() < 2) {
                throw new DockerClientException(
                        "Could not pull image: toomanyrequests: Rate exceeded");
            }
        });
        assertEquals(2, calls.get());
    }

    @Test
    void doesNotRetryOnNonPullDockerClientException() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(DockerClientException.class,
                () -> ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
                    calls.incrementAndGet();
                    throw new DockerClientException("container start failed: exit 137");
                }));
        assertEquals(1, calls.get());
    }

    @Test
    void propagatesInterrupted() {
        AtomicInteger calls = new AtomicInteger();
        assertThrows(InterruptedException.class,
                () -> ImageCacheService.runWithRetry(IMAGE, 3, 1L, () -> {
                    calls.incrementAndGet();
                    throw new InterruptedException("interrupted mid-pull");
                }));
        assertEquals(1, calls.get());
    }

    @Test
    void defaultPullBehaviourRunsTheImageAMovedTagNamesNow() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.registry.put(REGISTRY_IMAGE, image("sha256:old", REGISTRY_REPO + "@sha256:old-manifest"));
        ImageCacheService service = newService(daemon.client);
        assertEquals("sha256:old", service.ensureImageExists(REGISTRY_IMAGE));

        daemon.registry.put(REGISTRY_IMAGE, image("sha256:new", REGISTRY_REPO + "@sha256:new-manifest"));

        assertEquals(new LaunchImage("sha256:new", "sha256:new-manifest"),
                service.resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.DEFAULT, null));
        assertEquals("sha256:new", service.ensureImageExists(REGISTRY_IMAGE));
        assertEquals(2, daemon.pulls.get());
    }

    @Test
    void defaultPullBehaviourRunsTheCachedImageWhenThePullFails() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store(LOCAL_IMAGE, image("sha256:built"));
        ImageCacheService service = newService(daemon.client);

        assertEquals(new LaunchImage("sha256:built", null),
                service.resolveForLaunch(LOCAL_IMAGE, ImagePullPolicy.DEFAULT, null));
        assertEquals("sha256:built", service.ensureImageExists(LOCAL_IMAGE));
        assertEquals(1, daemon.pulls.get());
    }

    @Test
    void defaultPullBehaviourFailsWhenThePullFailsAndNothingIsCached() {
        FakeDaemon daemon = new FakeDaemon();

        assertThrows(NotFoundException.class,
                () -> newService(daemon.client).resolveForLaunch(LOCAL_IMAGE, ImagePullPolicy.DEFAULT, null));
    }

    @Test
    void alwaysPullBehaviourFailsWhenThePullTimesOutEvenWithACachedImage() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store(REGISTRY_IMAGE, image("sha256:old", REGISTRY_REPO + "@sha256:old-manifest"));
        daemon.registry.put(REGISTRY_IMAGE, image("sha256:new", REGISTRY_REPO + "@sha256:new-manifest"));
        daemon.hangingPulls.add(REGISTRY_IMAGE);

        DockerClientException error = assertThrows(DockerClientException.class,
                () -> newService(daemon.client).resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.ALWAYS, null));
        assertTrue(error.getMessage().contains("Timed out pulling image " + REGISTRY_IMAGE), error.getMessage());
    }

    @Test
    void alwaysPullBehaviourFailsWhenThePullFailsEvenWithACachedImage() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store(LOCAL_IMAGE, image("sha256:built"));

        assertThrows(NotFoundException.class,
                () -> newService(daemon.client).resolveForLaunch(LOCAL_IMAGE, ImagePullPolicy.ALWAYS, null));
    }

    @Test
    void preferCachedPullBehaviourFollowsTheLocalTagWithoutPulling() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store(REGISTRY_IMAGE, image("sha256:old", REGISTRY_REPO + "@sha256:old-manifest"));
        ImageCacheService service = newService(daemon.client);
        assertEquals("sha256:old", service.ensureImageExists(REGISTRY_IMAGE));

        daemon.store(REGISTRY_IMAGE, image("sha256:new", REGISTRY_REPO + "@sha256:new-manifest"));

        assertEquals(new LaunchImage("sha256:new", "sha256:new-manifest"),
                service.resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.PREFER_CACHED, null));
        assertEquals("sha256:new", service.ensureImageExists(REGISTRY_IMAGE));
        assertEquals(0, daemon.pulls.get());
    }

    @Test
    void preferCachedPullBehaviourPullsWhenNothingIsCached() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.registry.put(REGISTRY_IMAGE, image("sha256:new", REGISTRY_REPO + "@sha256:new-manifest"));

        assertEquals(new LaunchImage("sha256:new", "sha256:new-manifest"),
                newService(daemon.client).resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.PREFER_CACHED, null));
        assertEquals(1, daemon.pulls.get());
    }

    @Test
    void oncePullBehaviourPullsOnlyTheFirstLaunch() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store(REGISTRY_IMAGE, image("sha256:stale"));
        daemon.registry.put(REGISTRY_IMAGE, image("sha256:old", REGISTRY_REPO + "@sha256:old-manifest"));
        ImageCacheService service = newService(daemon.client);

        service.resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.ONCE, null);
        daemon.registry.put(REGISTRY_IMAGE, image("sha256:new", REGISTRY_REPO + "@sha256:new-manifest"));

        assertEquals(new LaunchImage("sha256:old", "sha256:old-manifest"),
                service.resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.ONCE, null));
        assertEquals("sha256:old", service.ensureImageExists(REGISTRY_IMAGE));
        assertEquals(1, daemon.pulls.get());
    }

    @Test
    void aLaunchKeepsTheImageItResolvedWhenAnOverlappingLaunchMovesTheTag() {
        String oldId = "sha256:" + "a".repeat(64);
        String newId = "sha256:" + "b".repeat(64);
        FakeDaemon daemon = new FakeDaemon();
        daemon.registry.put(REGISTRY_IMAGE, image(oldId, REGISTRY_REPO + "@sha256:old-manifest"));
        ImageCacheService service = newService(daemon.client);

        LaunchImage first = service.resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.DEFAULT, null);
        daemon.registry.put(REGISTRY_IMAGE, image(newId, REGISTRY_REPO + "@sha256:new-manifest"));
        LaunchImage second = service.resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.DEFAULT, null);

        assertEquals(new LaunchImage(oldId, "sha256:old-manifest"), first);
        assertEquals(new LaunchImage(newId, "sha256:new-manifest"), second);
        assertEquals(oldId, service.ensureImageExists(first.imageId()),
                "the first launch's container is created from the image its own pull resolved to");
        assertEquals(newId, service.ensureImageExists(second.imageId()));
        assertEquals(2, daemon.pulls.get());
    }

    @Test
    void anImageIdThatIsGoneFailsWithoutAPull() {
        FakeDaemon daemon = new FakeDaemon();

        assertThrows(DockerClientException.class,
                () -> newService(daemon.client).ensureImageExists("sha256:" + "c".repeat(64)));
        assertEquals(0, daemon.pulls.get());
    }

    @Test
    void anImageIdLaunchesWithoutAPullUnderEveryBehaviour() {
        String imageId = "sha256:" + "d".repeat(64);
        FakeDaemon daemon = new FakeDaemon();
        daemon.store(LOCAL_IMAGE, image(imageId));
        ImageCacheService service = newService(daemon.client);

        for (ImagePullPolicy behavior : ImagePullPolicy.values()) {
            assertEquals(new LaunchImage(imageId, null), service.resolveForLaunch(imageId, behavior, null));
        }
        assertEquals(0, daemon.pulls.get());
    }

    @Test
    void aLaunchForAnotherPlatformRunsTheLocalImageBuiltForIt() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store(LOCAL_IMAGE, image("sha256:amd64-build"));
        ImageCacheService service = newService(daemon.client, "aarch64");

        for (ImagePullPolicy behavior : List.of(ImagePullPolicy.DEFAULT, ImagePullPolicy.PREFER_CACHED)) {
            assertEquals(new LaunchImage("sha256:amd64-build", null),
                    service.resolveForLaunch(LOCAL_IMAGE, behavior, "linux/amd64"));
        }
    }

    @Test
    void aLaunchOnTheDaemonsPlatformDoesNotReuseALocalImageOfAnother() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store(LOCAL_IMAGE, image("sha256:amd64-build"));

        assertThrows(NotFoundException.class, () -> newService(daemon.client, "aarch64")
                .resolveForLaunch(LOCAL_IMAGE, ImagePullPolicy.PREFER_CACHED, null));
        assertEquals(1, daemon.pulls.get());
    }

    @Test
    void aLaunchForAnotherPlatformPullsThatPlatform() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.registry.put(REGISTRY_IMAGE, image("sha256:amd64", REGISTRY_REPO + "@sha256:amd64-manifest"));

        newService(daemon.client, "aarch64").resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.ALWAYS, "linux/amd64");

        assertEquals(List.of("linux/amd64"), daemon.pullPlatforms);
    }

    @Test
    void aLaunchOnTheDaemonsPlatformPullsWithoutNamingOne() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.registry.put(REGISTRY_IMAGE, image("sha256:amd64", REGISTRY_REPO + "@sha256:amd64-manifest"));

        newService(daemon.client).resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.ALWAYS, null);

        assertEquals(1, daemon.pulls.get());
        assertEquals(List.of(), daemon.pullPlatforms);
    }

    @Test
    void anImageIdThatIsGoneFailsALaunchWithoutAPull() {
        FakeDaemon daemon = new FakeDaemon();

        assertThrows(DockerClientException.class, () -> newService(daemon.client)
                .resolveForLaunch("sha256:" + "e".repeat(64), ImagePullPolicy.ALWAYS, null));
        assertEquals(0, daemon.pulls.get());
    }

    @Test
    void aLaunchReportsTheDigestItsPullResolvedTheTagTo() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.registry.put(REGISTRY_IMAGE, image("sha256:config",
                REGISTRY_REPO + "@sha256:platform-manifest", REGISTRY_REPO + "@sha256:index"));
        daemon.registryDigests.put(REGISTRY_IMAGE, "sha256:index");

        assertEquals(new LaunchImage("sha256:config", "sha256:index"),
                newService(daemon.client).resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.DEFAULT, null));
    }

    @Test
    void aCachedLaunchReportsNoDigestWhenAnOutsidePullMovedTheTagToAnotherManifestOfTheSameImage() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.registry.put(REGISTRY_IMAGE, image("sha256:config", REGISTRY_REPO + "@sha256:first-manifest"));
        daemon.registryDigests.put(REGISTRY_IMAGE, "sha256:first-manifest");
        ImageCacheService service = newService(daemon.client);
        service.resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.DEFAULT, null);

        // A docker pull outside Floci moves the tag to a second manifest of the same image config,
        // which the classic image store keeps under the same image id.
        daemon.store(REGISTRY_IMAGE, image("sha256:config",
                REGISTRY_REPO + "@sha256:first-manifest", REGISTRY_REPO + "@sha256:second-manifest"));

        assertEquals(new LaunchImage("sha256:config", null),
                service.resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.PREFER_CACHED, null));
    }

    @Test
    void aCachedLaunchReportsTheDigestTheContainerdStoreNamesTheImageBy() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store(REGISTRY_IMAGE, image("sha256:index",
                REGISTRY_REPO + "@sha256:platform-manifest", REGISTRY_REPO + "@sha256:index"));

        assertEquals(new LaunchImage("sha256:index", "sha256:index"),
                newService(daemon.client).resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.PREFER_CACHED, null));
    }

    @Test
    void aCachedLaunchDoesNotReportTheDigestOfAnImageTheTagNoLongerNames() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.registry.put(REGISTRY_IMAGE, image("sha256:old", REGISTRY_REPO + "@sha256:old-manifest"));
        daemon.registryDigests.put(REGISTRY_IMAGE, "sha256:old-manifest");
        ImageCacheService service = newService(daemon.client);
        service.resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.DEFAULT, null);

        daemon.store(REGISTRY_IMAGE, image("sha256:rebuilt"));

        assertEquals(new LaunchImage("sha256:rebuilt", null),
                service.resolveForLaunch(REGISTRY_IMAGE, ImagePullPolicy.PREFER_CACHED, null));
    }

    @Test
    void manifestDigestIsEmptyWhenTheRepositoryHasSeveralDigests() {
        InspectImageResponse image = image("sha256:id",
                REGISTRY_REPO + "@sha256:platform-manifest", REGISTRY_REPO + "@sha256:index");

        assertEquals(Optional.empty(), ImageCacheService.manifestDigest(REGISTRY_IMAGE, image));
    }

    @Test
    void manifestDigestIsTheRepoDigestOfTheRepositoryTheReferenceNames() {
        InspectImageResponse pulled = image("sha256:id",
                "mirror.example:5000/app@sha256:mirror-manifest", REGISTRY_REPO + "@sha256:manifest");

        assertEquals(Optional.of("sha256:manifest"), ImageCacheService.manifestDigest(REGISTRY_IMAGE, pulled));
    }

    @Test
    void manifestDigestMatchesDockerHubRepositoriesWrittenInFull() {
        InspectImageResponse pulled = image("sha256:id", "alpine@sha256:manifest");

        assertEquals(Optional.of("sha256:manifest"),
                ImageCacheService.manifestDigest("docker.io/library/alpine:3.20", pulled));
    }

    @Test
    void manifestDigestOfADigestReferenceIsThatDigest() {
        assertEquals(Optional.of("sha256:pinned"),
                ImageCacheService.manifestDigest(REGISTRY_REPO + "@sha256:pinned", image("sha256:id")));
    }

    @Test
    void manifestDigestIsEmptyForALocallyBuiltImage() {
        assertEquals(Optional.empty(), ImageCacheService.manifestDigest(LOCAL_IMAGE, image("sha256:built")));
    }

    private static InspectImageResponse image(String id, String... repoDigests) {
        return new InspectImageResponse()
                .withId(id)
                .withOs("linux")
                .withArch("amd64")
                .withRepoDigests(List.of(repoDigests));
    }

    /**
     * A daemon whose local images and registry are plain maps, so a test can move a tag in either
     * place and watch which image the next launch resolves to.
     */
    private static final class FakeDaemon {
        final DockerClient client = mock(DockerClient.class);
        final Map<String, InspectImageResponse> local = new HashMap<>();
        final Map<String, InspectImageResponse> registry = new HashMap<>();
        final Map<String, String> registryDigests = new HashMap<>();
        final Set<String> hangingPulls = new HashSet<>();
        final AtomicInteger pulls = new AtomicInteger();
        final List<String> pullPlatforms = new ArrayList<>();
        final List<AuthConfig> pullCredentials = new ArrayList<>();
        boolean offline;
        boolean limited;
        String digestTaken = "cannot overwrite digest";

        FakeDaemon() {
            when(client.inspectImageCmd(anyString())).thenAnswer(invocation -> {
                String reference = invocation.getArgument(0);
                InspectImageCmd inspect = mock(InspectImageCmd.class);
                when(inspect.exec()).thenAnswer(ignored -> {
                    InspectImageResponse image = local.get(reference);
                    if (image == null) {
                        throw new NotFoundException("No such image: " + reference);
                    }
                    return image;
                });
                return inspect;
            });
            when(client.listImagesCmd()).thenAnswer(invocation -> {
                List<Image> images = local.values().stream().distinct().map(FakeDaemon::listed).toList();
                ListImagesCmd list = mock(ListImagesCmd.class);
                when(list.exec()).thenReturn(images);
                return list;
            });
            when(client.pullImageCmd(anyString())).thenAnswer(invocation -> {
                String reference = invocation.getArgument(0);
                PullImageCmd pull = mock(PullImageCmd.class);
                when(pull.withAuthConfig(any())).thenAnswer(auth -> {
                    pullCredentials.add(auth.getArgument(0));
                    return pull;
                });
                when(pull.withPlatform(anyString())).thenAnswer(platform -> {
                    pullPlatforms.add(platform.getArgument(0));
                    return pull;
                });
                when(pull.exec(any(PullImageResultCallback.class))).thenAnswer(execution -> {
                    pulls.incrementAndGet();
                    if (hangingPulls.contains(reference)) {
                        return mock(PullImageResultCallback.class);
                    }
                    if (offline) {
                        throw new InternalServerErrorException("Status 500: {\"message\":\"Get \\\"https://registry-1"
                                + ".docker.io/v2/\\\": dial tcp 192.0.2.1:443: connect: network is unreachable\"}");
                    }
                    if (limited) {
                        throw new InternalServerErrorException("Status 500: {\"message\":\"toomanyrequests: Rate exceeded\"}");
                    }
                    InspectImageResponse image = registry.get(reference);
                    if (image == null) {
                        throw new NotFoundException("manifest unknown: " + reference);
                    }
                    if (reference.contains("@") && local.containsKey(reference)) {
                        // The registry has another platform's image for it by now.
                        throw new DockerClientException("Could not pull image: " + digestTaken + " "
                                + reference.substring(reference.indexOf('@') + 1));
                    }
                    store(reference, image);
                    String digest = registryDigests.get(reference);
                    if (digest != null) {
                        PullResponseItem status = mock(PullResponseItem.class);
                        when(status.getStatus()).thenReturn("Digest: " + digest);
                        execution.<PullImageResultCallback>getArgument(0).onNext(status);
                    }
                    return completedPull();
                });
                return pull;
            });
        }

        private static Image listed(InspectImageResponse image) {
            Image listed = mock(Image.class);
            when(listed.getId()).thenReturn(image.getId());
            when(listed.getRepoDigests()).thenReturn(image.getRepoDigests() == null ? null
                    : image.getRepoDigests().toArray(String[]::new));
            return listed;
        }

        void store(String tag, InspectImageResponse image) {
            local.put(tag, image);
            local.put(image.getId(), image);
        }
    }

    @Test
    void anImageNamedByItsDigestIsTheLocalOneWhateverRepositoryItWasPulledFrom() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store("busybox:1", image("sha256:other"));
        daemon.store("registry:2", image("sha256:mirrored", "public.ecr.aws/docker/library/registry@" + PINNED_DIGEST));
        ImageCacheService service = newService(daemon.client);

        assertFalse(service.needsPull(PINNED_IMAGE));
        assertEquals("sha256:mirrored", service.ensureImageExists(PINNED_IMAGE));
        assertEquals("sha256:mirrored",
                service.resolveForLaunch(PINNED_IMAGE, ImagePullPolicy.PREFER_CACHED, null).imageId());
        assertEquals(0, daemon.pulls.get());
    }

    @Test
    void anImageMissingFromAnEcrRepositoryIsNotTakenFromAnother() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store(REGISTRY_IMAGE, image("sha256:pushed", REGISTRY_REPO + "@" + PINNED_DIGEST));
        ImageCacheService service = newService(daemon.client);

        for (String repository : List.of("registry.example:5000/missing", "111122223333.dkr.ecr.us-east-1.amazonaws.com/missing")) {
            String missing = repository + "@" + PINNED_DIGEST;
            assertThrows(NotFoundException.class, () -> service.ensureImageExists(missing));
            assertThrows(NotFoundException.class,
                    () -> service.resolveForLaunch(missing, ImagePullPolicy.PREFER_CACHED, null));
        }
    }

    @Test
    void anImageWithTheDigestButAnotherPlatformIsPulled() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store("registry:2", image("sha256:arm64", "mirror.example/registry@" + PINNED_DIGEST).withArch("arm64"));
        daemon.registry.put(PINNED_IMAGE, image("sha256:amd64"));

        assertEquals("sha256:amd64", newService(daemon.client).ensureImageExists(PINNED_IMAGE));
    }

    /** {@code docker load} keeps an image's tag and drops its digest, so this is what an offline host has. */
    @Test
    void withoutARegistryAnImageNamedByTagAndDigestIsTheLocalOneOfItsTag() throws Exception {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store("registry:2", image("sha256:loaded"));
        daemon.offline = true;
        ImageCacheService service = newService(daemon.client);

        List<LogRecord> records = LogCapture.captureFromThisThread(ImageCacheService.class, () -> {
            assertEquals("sha256:loaded", service.ensureImageExists(PINNED_IMAGE));
            assertEquals("sha256:loaded", service.ensureImageExists(PINNED_IMAGE));
        });

        assertEquals(1, daemon.pulls.get(), "one pull tells that there is no connection, and the second start pulls nothing");
        List<String> warnings = records.stream().map(record -> new MessageFormat(record.getMessage())
                .format(record.getParameters())).filter(message -> message.contains("another version")).toList();
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains(PINNED_IMAGE) && warnings.getFirst().contains("registry:2 (sha256:loaded)")
                && warnings.getFirst().contains("network is unreachable"), warnings.getFirst());
        InternalServerErrorException failure = assertThrows(InternalServerErrorException.class,
                () -> service.ensureImageExists("registry@" + PINNED_DIGEST), "nothing local is named by a digest alone");
        assertTrue(failure.getMessage().contains("network is unreachable"), failure.getMessage());
    }

    // Docker can need a quarter of a minute for each pull that gets no connection.
    @Test
    void withoutAConnectionTheRegistrysOtherPinnedImagesAreTakenWithoutAnotherPull() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store("registry:2", image("sha256:loaded"));
        daemon.store("busybox:1", image("sha256:busybox"));
        daemon.store("public.ecr.aws/lambda/java:17", image("sha256:java"));
        daemon.offline = true;
        ImageCacheService service = newService(daemon.client);

        assertEquals("sha256:loaded", service.ensureImageExists(PINNED_IMAGE));
        assertEquals("sha256:busybox", service.ensureImageExists("busybox:1@" + PINNED_DIGEST));
        assertEquals(1, daemon.pulls.get());
        assertEquals("sha256:java", service.ensureImageExists("public.ecr.aws/lambda/java:17@" + PINNED_DIGEST));
        assertEquals(2, daemon.pulls.get(), "another registry is asked");
    }

    /** Of an image loaded for two platforms the daemon keeps the digest on one and the tag on the other. */
    @Test
    void withoutAConnectionTheTagsImageOfTheRequestedPlatformIsTakenWhereAnotherPlatformsHasTheDigest() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store("sha256:amd64", image("sha256:amd64", "registry@" + PINNED_DIGEST));
        daemon.store("registry:2", image("sha256:arm64").withArch("arm64"));
        daemon.offline = true;
        ImageCacheService service = newService(daemon.client);

        assertEquals("sha256:arm64", service.ensureImageExists(PINNED_IMAGE, "linux/arm64"));
        assertEquals("sha256:amd64", service.ensureImageExists(PINNED_IMAGE, "linux/amd64"));
        assertEquals(1, daemon.pulls.get());
    }

    /** The second spelling is that of Docker 23. */
    @ParameterizedTest
    @ValueSource(strings = {"cannot overwrite digest", "Cannot overwrite digest"})
    void theSecondPlatformOfAPinnedImageComesByItsTag(String digestTaken) throws Exception {
        FakeDaemon daemon = new FakeDaemon();
        daemon.digestTaken = digestTaken;
        daemon.registry.put(PINNED_IMAGE, image("sha256:amd64", "registry@" + PINNED_DIGEST));
        daemon.registry.put("registry:2", image("sha256:arm64").withArch("arm64"));
        daemon.registryDigests.put("registry:2", PINNED_DIGEST);
        ImageCacheService service = newService(daemon.client);
        assertEquals("sha256:amd64", service.ensureImageExists(PINNED_IMAGE, "linux/amd64"));

        List<LogRecord> records = LogCapture.captureFromThisThread(ImageCacheService.class,
                () -> assertEquals("sha256:arm64", service.ensureImageExists(PINNED_IMAGE, "linux/arm64")));

        assertEquals(3, daemon.pulls.get(), "by the digest for each platform, then by the tag");
        assertEquals(List.of("linux/amd64", "linux/arm64", "linux/arm64"), daemon.pullPlatforms);
        assertTrue(records.stream().noneMatch(record -> record.getMessage().contains("another version")));
        assertEquals("sha256:arm64", newService(daemon.client).ensureImageExists(PINNED_IMAGE, "linux/arm64"),
                "also after a restart, when Docker has both");
        assertEquals("sha256:amd64", service.ensureImageExists(PINNED_IMAGE, "linux/amd64"));
    }

    @Test
    void aTagThatHasMovedOnIsNamedWhenItGivesTheSecondPlatform() throws Exception {
        FakeDaemon daemon = new FakeDaemon();
        daemon.registry.put(PINNED_IMAGE, image("sha256:amd64", "registry@" + PINNED_DIGEST));
        daemon.registry.put("registry:2", image("sha256:arm64").withArch("arm64"));
        daemon.registryDigests.put("registry:2", "sha256:" + "b".repeat(64));
        ImageCacheService service = newService(daemon.client);
        service.ensureImageExists(PINNED_IMAGE, "linux/amd64");

        List<LogRecord> records = LogCapture.captureFromThisThread(ImageCacheService.class,
                () -> assertEquals("sha256:arm64", service.ensureImageExists(PINNED_IMAGE, "linux/arm64")));

        assertEquals(1, records.stream().filter(record -> record.getMessage().contains("another version")).count());
    }

    @ParameterizedTest
    @ValueSource(strings = {"cannot overwrite digest", "Cannot overwrite digest"})
    void theSecondPlatformOfAnImageWithoutATagIsNotToBeHad(String digestTaken) {
        FakeDaemon daemon = new FakeDaemon();
        daemon.digestTaken = digestTaken;
        String untagged = "registry@" + PINNED_DIGEST;
        daemon.registry.put(untagged, image("sha256:amd64", untagged));
        ImageCacheService service = newService(daemon.client);
        service.ensureImageExists(untagged, "linux/amd64");

        DockerClientException failure = assertThrows(DockerClientException.class,
                () -> service.ensureImageExists(untagged, "linux/arm64"));

        assertTrue(failure.getMessage().contains(digestTaken), failure.getMessage());
        assertEquals(2, daemon.pulls.get(), "a repetition would fail the same way");
        AuthConfig credentials = new AuthConfig().withRegistryAddress("docker.io");
        failure = assertThrows(DockerClientException.class,
                () -> service.ensureImageExistsWithCredentials(untagged, "linux/arm64", () -> credentials));
        assertTrue(ImageCacheService.digestTaken(failure), failure.getMessage());
        assertEquals(3, daemon.pulls.get(), "nor does it change with credentials");
    }

    @Test
    void aRegistryThatLimitsItsPullsIsAskedAgainBeforeTheLocalTagStandsIn() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store("registry:2", image("sha256:loaded"));
        daemon.store("busybox:1", image("sha256:busybox"));
        daemon.limited = true;
        ImageCacheService service = newService(daemon.client);

        assertEquals("sha256:loaded", service.ensureImageExists(PINNED_IMAGE));
        assertEquals(ImageCacheService.MAX_PULL_ATTEMPTS, daemon.pulls.get());
        assertEquals("sha256:busybox", service.ensureImageExists("busybox:1@" + PINNED_DIGEST));
        assertEquals(2 * ImageCacheService.MAX_PULL_ATTEMPTS, daemon.pulls.get(), "the registry is there, so it is asked");
    }

    @Test
    void anImageTheRegistryDoesNotHaveIsNotReplacedByTheLocalTag() {
        FakeDaemon daemon = new FakeDaemon();
        daemon.store("registry:2", image("sha256:loaded"));

        assertThrows(NotFoundException.class, () -> newService(daemon.client).ensureImageExists(PINNED_IMAGE));
    }

    @Test
    void extractRegistryHostFollowsDockerReferenceRules() {
        assertEquals("docker.io", ImageCacheService.extractRegistryHost("postgres:18.6-alpine"));
        assertEquals("docker.io", ImageCacheService.extractRegistryHost("floci/floci-ui:0.9.0"));
        assertEquals("docker.io", ImageCacheService.extractRegistryHost("docker.io/library/postgres:18"));
        assertEquals("docker.io", ImageCacheService.extractRegistryHost("index.docker.io/library/postgres:18"));
        assertEquals("registry.example:5000", ImageCacheService.extractRegistryHost(REGISTRY_IMAGE));
        assertEquals("localhost", ImageCacheService.extractRegistryHost("localhost/app:1"));
        assertEquals("myregistry", ImageCacheService.extractRegistryHost("MyRegistry/app:1"));
        assertEquals("public.ecr.aws", ImageCacheService.extractRegistryHost(IMAGE));
    }

    @Test
    void pullUsesExplicitCredentialsForDockerHubImages() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        PullImageCmd pullImage = mock(PullImageCmd.class);
        when(dockerClient.pullImageCmd("postgres:18.6-alpine")).thenReturn(pullImage);
        when(pullImage.withAuthConfig(any())).thenReturn(pullImage);
        PullImageResultCallback completed = completedPull();
        when(pullImage.exec(any(PullImageResultCallback.class))).thenReturn(completed);
        stubInspectAfterPull(dockerClient, "postgres:18.6-alpine");
        ImageCacheService service = newService(dockerClient, List.of(credential("docker.io", "user", "pat")));

        service.ensureImageExists("postgres:18.6-alpine");

        ArgumentCaptor<AuthConfig> auth = ArgumentCaptor.forClass(AuthConfig.class);
        verify(pullImage).withAuthConfig(auth.capture());
        assertEquals("user", auth.getValue().getUsername());
        assertEquals("pat", auth.getValue().getPassword());
    }

    @Test
    void pullLeavesAuthToDockerJavaWhenNoCredentialMatches() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        PullImageCmd pullImage = mock(PullImageCmd.class);
        when(dockerClient.pullImageCmd("postgres:18.6-alpine")).thenReturn(pullImage);
        PullImageResultCallback completed = completedPull();
        when(pullImage.exec(any(PullImageResultCallback.class))).thenReturn(completed);
        stubInspectAfterPull(dockerClient, "postgres:18.6-alpine");
        ImageCacheService service = newService(dockerClient, List.of(credential("registry.example:5000", "u", "p")));

        service.ensureImageExists("postgres:18.6-alpine");

        verify(pullImage, never()).withAuthConfig(any());
    }

    @Test
    void pullIgnoresCredentialsWithABlankServer() throws Exception {
        DockerClient dockerClient = mock(DockerClient.class);
        PullImageCmd pullImage = mock(PullImageCmd.class);
        when(dockerClient.pullImageCmd("postgres:18.6-alpine")).thenReturn(pullImage);
        PullImageResultCallback completed = completedPull();
        when(pullImage.exec(any(PullImageResultCallback.class))).thenReturn(completed);
        stubInspectAfterPull(dockerClient, "postgres:18.6-alpine");
        ImageCacheService service = newService(dockerClient,
                List.of(credential("  ", "blank", "x"), credential("", "empty", "x")));

        service.ensureImageExists("postgres:18.6-alpine");

        verify(pullImage, never()).withAuthConfig(any());
    }

    private static EmulatorConfig.DockerConfig.RegistryCredential credential(String server, String user, String pw) {
        EmulatorConfig.DockerConfig.RegistryCredential c = mock(EmulatorConfig.DockerConfig.RegistryCredential.class);
        when(c.server()).thenReturn(server);
        when(c.username()).thenReturn(user);
        when(c.password()).thenReturn(pw);
        return c;
    }

    private static void stubInspectAfterPull(DockerClient dockerClient, String image) {
        InspectImageCmd inspect = mock(InspectImageCmd.class);
        InspectImageResponse response = mock(InspectImageResponse.class);
        when(response.getId()).thenReturn("sha256:" + "a".repeat(64));
        when(dockerClient.inspectImageCmd(image)).thenReturn(inspect);
        when(inspect.exec()).thenThrow(new NotFoundException("none")).thenReturn(response);
    }

    private static PullImageResultCallback completedPull() throws InterruptedException {
        PullImageResultCallback callback = mock(PullImageResultCallback.class);
        when(callback.awaitCompletion(anyLong(), any(TimeUnit.class))).thenReturn(true);
        return callback;
    }

    private static ImageCacheService newService(DockerClient dockerClient) {
        return newService(dockerClient, 300);
    }

    private static ImageCacheService newService(DockerClient dockerClient, String daemonArchitecture) {
        return newService(dockerClient, 300, daemonArchitecture);
    }

    private static ImageCacheService newService(DockerClient dockerClient, int imagePullTimeoutSeconds) {
        return newService(dockerClient, imagePullTimeoutSeconds, "amd64");
    }

    private static ImageCacheService newService(DockerClient dockerClient, int imagePullTimeoutSeconds,
                                                String daemonArchitecture) {
        return newService(dockerClient, imagePullTimeoutSeconds, daemonArchitecture, List.of());
    }

    private static ImageCacheService newService(DockerClient dockerClient,
                                                List<EmulatorConfig.DockerConfig.RegistryCredential> credentials) {
        return newService(dockerClient, 300, "amd64", credentials);
    }

    private static ImageCacheService newService(DockerClient dockerClient, int imagePullTimeoutSeconds,
                                                String daemonArchitecture,
                                                List<EmulatorConfig.DockerConfig.RegistryCredential> credentials) {
        InfoCmd infoCmd = mock(InfoCmd.class);
        when(dockerClient.infoCmd()).thenReturn(infoCmd);
        when(infoCmd.exec()).thenReturn(new Info().withOsType("linux").withArchitecture(daemonArchitecture));
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.DockerConfig dockerConfig = mock(EmulatorConfig.DockerConfig.class);
        when(config.docker()).thenReturn(dockerConfig);
        when(dockerConfig.registryCredentials()).thenReturn(credentials);
        when(dockerConfig.imagePullTimeoutSeconds()).thenReturn(imagePullTimeoutSeconds);
        return new ImageCacheService(dockerClient, config);
    }
}
