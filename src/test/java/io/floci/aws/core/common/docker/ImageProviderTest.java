package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.AuthConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ImageProviderTest {

    @Test
    void absentCredentialsPreserveTheProvidersNormalResolution() {
        ImageProvider provider = mock(ImageProvider.class, CALLS_REAL_METHODS);
        LaunchImage image = new LaunchImage("sha256:resolved", "sha256:digest");
        when(provider.ensureImageExists("image", "linux/arm64")).thenReturn(image.imageId());
        when(provider.resolveForLaunch("image", ImagePullPolicy.PREFER_CACHED, "linux/arm64")).thenReturn(image);

        assertEquals(image.imageId(), provider.ensureImageExists("image", "linux/arm64", null));
        assertSame(image, provider.resolveForLaunch("image", ImagePullPolicy.PREFER_CACHED, "linux/arm64", null));
    }

    @Test
    void suppliedCredentialsCannotBeSilentlyIgnoredByAProvider() {
        ImageProvider provider = mock(ImageProvider.class, CALLS_REAL_METHODS);
        AuthConfig credentials = new AuthConfig().withRegistryAddress("registry.example");

        assertThrows(UnsupportedOperationException.class,
                () -> provider.ensureImageExists("image", "linux/arm64", credentials));
        assertThrows(UnsupportedOperationException.class,
                () -> provider.resolveForLaunch("image", ImagePullPolicy.PREFER_CACHED, "linux/arm64", credentials));
        verify(provider, never()).ensureImageExists(anyString(), anyString());
        verify(provider, never()).resolveForLaunch(anyString(), any(), anyString());
    }
}
