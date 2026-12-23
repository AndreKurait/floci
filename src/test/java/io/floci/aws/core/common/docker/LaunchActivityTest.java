package io.floci.aws.core.common.docker;

import com.github.dockerjava.transport.DockerHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LaunchActivityTest {

    private final AtomicLong now = new AtomicLong(1_000);
    private final LaunchActivity activity = new LaunchActivity(now::get);
    private final DockerHttpClient docker = mock(DockerHttpClient.class);
    private final DockerHttpClient tracked = new LaunchTrackingDockerHttpClient(docker, activity);

    @ParameterizedTest
    @CsvSource({"POST,/containers/create,true", "POST,/v1.47/containers/create?name=floci-aws-fn,true",
            "POST,/v1.47/containers/abc123/start,true", "POST,/v1.47/networks/create,true",
            "POST,/v1.47/networks/bridge/connect,true", "POST,/v1.47/networks/bridge/disconnect,false",
            "POST,/v1.47/containers/abc123/stop,false", "POST,/v1.47/exec/abc123/start,false",
            "POST,/v1.47/images/create?fromImage=busybox,false", "GET,/v1.47/containers/abc123/json,false",
            "DELETE,/v1.47/containers/abc123?force=true,false"})
    void aLaunchShowsInTheContainersAndNetworksItAsksFor(String method, String path, boolean launch) {
        DockerHttpClient.Request request = request(method, path);
        when(docker.execute(request)).thenAnswer(call -> {
            assertEquals(!launch, activity.quietFor(0));
            return null;
        });

        tracked.execute(request);

        assertEquals(!launch, activity.quietFor(1));
        assertTrue(activity.quietFor(0));
    }

    @Test
    void itIsQuietOnceTheLastLaunchIsLongEnoughAgo() {
        assertTrue(activity.quietFor(Long.MAX_VALUE), "nothing was launched yet");
        activity.track(() -> activity.track(() -> null));
        assertFalse(activity.quietFor(5));
        now.addAndGet(4);
        assertFalse(activity.quietFor(5));
        now.addAndGet(1);
        assertTrue(activity.quietFor(5));
    }

    @Test
    void aFailedLaunchEnds() {
        DockerHttpClient.Request request = request("POST", "/containers/create");
        doThrow(new IllegalStateException("no such image")).when(docker).execute(request);

        assertThrows(IllegalStateException.class, () -> tracked.execute(request));

        assertTrue(activity.quietFor(0));
    }

    @Test
    void whatALaunchInTheBackgroundAsksForHoldsUpNoOther() {
        activity.setInBackground(true);
        activity.track(() -> {
            assertTrue(activity.quietFor(Long.MAX_VALUE));
            return null;
        });
        assertTrue(activity.quietFor(Long.MAX_VALUE));

        activity.setInBackground(false);
        activity.track(() -> null);
        assertFalse(activity.quietFor(1));
    }

    private static DockerHttpClient.Request request(String method, String path) {
        return DockerHttpClient.Request.builder().method(DockerHttpClient.Request.Method.valueOf(method)).path(path).build();
    }
}
