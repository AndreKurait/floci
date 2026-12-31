package io.floci.aws.core.common.docker;

import com.github.dockerjava.transport.DockerHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LaunchActivityTest {

    private final LaunchActivity activity = new LaunchActivity();
    private final DockerHttpClient docker = mock(DockerHttpClient.class);
    private final DockerHttpClient tracked = new LaunchTrackingDockerHttpClient(docker, activity);
    private final CountDownLatch over = new CountDownLatch(1);

    @AfterEach
    void endEveryRequest() {
        over.countDown();
    }

    @ParameterizedTest
    @CsvSource({"POST,/containers/create,true", "POST,/v1.47/containers/create?name=floci-aws-fn,true",
            "POST,/v1.47/containers/abc123/start,true", "POST,/v1.47/containers/abc123/restart?t=5,true",
            "POST,/v1.47/networks/create,true",
            "POST,/v1.47/networks/bridge/connect,true", "POST,/v1.47/networks/bridge/disconnect,false",
            "POST,/v1.47/containers/abc123/stop,false", "POST,/v1.47/exec/abc123/start,false",
            "POST,/v1.47/images/create?fromImage=busybox,false", "GET,/v1.47/containers/abc123/json,false",
            "DELETE,/v1.47/containers/abc123?force=true,false"})
    void aLaunchShowsInTheContainersAndNetworksItAsksFor(String method, String path, boolean launch) {
        DockerHttpClient.Request request = request(method, path);
        when(docker.execute(request)).thenAnswer(call -> {
            assertEquals(launch, activity.isUnderWay());
            return null;
        });

        tracked.execute(request);

        assertFalse(activity.isUnderWay());
    }

    @Test
    void aFailedLaunchEnds() {
        DockerHttpClient.Request request = request("POST", "/containers/create");
        doThrow(new IllegalStateException("no such image")).when(docker).execute(request);

        assertThrows(IllegalStateException.class, () -> tracked.execute(request));

        assertFalse(activity.isUnderWay());
    }

    @Test
    void inTheBackgroundARequestLetsTheOthersGoFirst() throws Exception {
        CountDownLatch othersEnd = new CountDownLatch(1);
        begin(false, othersEnd);
        CompletableFuture<Void> background = CompletableFuture.runAsync(() -> activity.runInBackground(() ->
                activity.track(() -> {
                    assertEquals(0, othersEnd.getCount());
                    return null;
                })), Thread::startVirtualThread);

        Thread.sleep(50);
        assertFalse(background.isDone());
        othersEnd.countDown();

        background.get(5, TimeUnit.SECONDS);
    }

    /** The launch can hold a lock by then, so that the others never end while it waits. */
    @Test
    void inTheBackgroundARequestDoesNotWaitForeverForOthers() throws Exception {
        begin(false, over);
        long began = System.nanoTime();

        activity.runInBackground(() -> activity.track(() -> null));

        assertTrue(System.nanoTime() - began >= LaunchActivity.BACKGROUND_WAIT_NANOS);
        assertTrue(activity.isUnderWay(), "the other one still goes on");
    }

    @Test
    void requestsInTheBackgroundHoldUpNoOther() throws Exception {
        begin(true, over);
        begin(true, over);
        assertFalse(activity.isUnderWay());
        long began = System.nanoTime();

        activity.track(() -> null);

        assertTrue(System.nanoTime() - began < LaunchActivity.BACKGROUND_WAIT_NANOS);
        activity.runInBackground(() -> activity.track(() -> null));
        assertTrue(System.nanoTime() - began >= LaunchActivity.BACKGROUND_WAIT_NANOS, "two are under way already");
    }

    /** A launch has pauses between its requests. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void itIsQuietOnceNoLaunchHasAskedForSomethingForAWhile(boolean background) throws Exception {
        AtomicLong now = new AtomicLong();
        LaunchActivity timed = new LaunchActivity(now::get);
        assertTrue(timed.isQuietFor(10), "nothing has been launched yet");
        Runnable request = () -> timed.track(() -> {
            now.addAndGet(100);
            assertFalse(timed.isQuietFor(10));
            return null;
        });

        if (background) {
            timed.runInBackground(request);
        } else {
            request.run();
        }

        now.addAndGet(9);
        assertFalse(timed.isQuietFor(10));
        now.addAndGet(1);
        assertTrue(timed.isQuietFor(10));
    }

    @Test
    void afterwardsTheThreadLaunchesForOthersAgain() {
        assertThrows(IllegalStateException.class, () -> activity.runInBackground(() -> {
            throw new IllegalStateException("broken");
        }));

        activity.track(() -> {
            assertTrue(activity.isUnderWay());
            return null;
        });
    }

    /** Begins a request that goes on until {@code end}. */
    private void begin(boolean background, CountDownLatch end) throws InterruptedException {
        CountDownLatch begun = new CountDownLatch(1);
        Runnable request = () -> activity.track(() -> {
            begun.countDown();
            return assertDoesNotThrow(() -> end.await(30, TimeUnit.SECONDS));
        });
        Thread.startVirtualThread(background ? () -> activity.runInBackground(request) : request);
        assertTrue(begun.await(5, TimeUnit.SECONDS));
    }

    private static DockerHttpClient.Request request(String method, String path) {
        return DockerHttpClient.Request.builder().method(DockerHttpClient.Request.Method.valueOf(method)).path(path).build();
    }
}
