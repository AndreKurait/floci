package io.floci.aws.services.dsql;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.PullImageCmd;
import com.github.dockerjava.api.command.PullImageResultCallback;
import com.github.dockerjava.api.exception.NotFoundException;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The external PostgreSQL fixture pulls its image only when the daemon does not already have it. */
class ExternalPostgresServerImageTest {

    private final DockerClient docker = mock(DockerClient.class);
    private final InspectImageCmd inspect = mock(InspectImageCmd.class);

    @Test
    void aCachedImageIsUsedWithoutAPull() throws InterruptedException {
        when(docker.inspectImageCmd(ExternalPostgresServer.IMAGE)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(mock(InspectImageResponse.class));

        ExternalPostgresServer.ensureImageCached(docker, ExternalPostgresServer.IMAGE);

        verify(docker, never()).pullImageCmd(anyString());
    }

    @Test
    void anAbsentImageIsPulled() throws InterruptedException {
        when(docker.inspectImageCmd(ExternalPostgresServer.IMAGE)).thenReturn(inspect);
        when(inspect.exec()).thenThrow(new NotFoundException("no such image"));
        PullImageCmd pull = mock(PullImageCmd.class);
        PullImageResultCallback callback = mock(PullImageResultCallback.class);
        when(docker.pullImageCmd(ExternalPostgresServer.IMAGE)).thenReturn(pull);
        when(pull.start()).thenReturn(callback);
        when(callback.awaitCompletion(120, TimeUnit.SECONDS)).thenReturn(true);

        ExternalPostgresServer.ensureImageCached(docker, ExternalPostgresServer.IMAGE);

        verify(callback).awaitCompletion(120, TimeUnit.SECONDS);
    }
}
