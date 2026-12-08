package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.AuthConfig;

/**
 * Makes the images containers are created from present on the Docker daemon.
 */
public interface ImageProvider {

    /**
     * Makes the image present for the daemon's own platform, pulling it at most once per process.
     *
     * @return the id of the local image the reference names
     */
    String ensureImageExists(String imageUri);

    /**
     * Makes the image present for a platform, pulling it at most once per process and platform.
     *
     * @param platform the Docker platform, such as {@code linux/amd64}, or null for the daemon's own
     * @return the id of the local image the reference names
     */
    String ensureImageExists(String imageUri, String platform);

    /** A provider must explicitly support supplied credentials before it may reuse local layers. */
    default String ensureImageExists(String imageUri, String platform, AuthConfig credentials) {
        if (credentials != null) {
            throw new UnsupportedOperationException("This image provider does not support supplied registry credentials");
        }
        return ensureImageExists(imageUri, platform);
    }

    /**
     * Resolves the image a container launch runs, pulling it as the policy says.
     *
     * @param platform the Docker platform the launch runs, or null for the daemon's own
     */
    LaunchImage resolveForLaunch(String imageUri, ImagePullPolicy policy, String platform);

    /** A provider must explicitly support supplied credentials before resolving a credentialed launch. */
    default LaunchImage resolveForLaunch(String imageUri, ImagePullPolicy policy, String platform,
                                         AuthConfig credentials) {
        if (credentials != null) {
            throw new UnsupportedOperationException("This image provider does not support supplied registry credentials");
        }
        return resolveForLaunch(imageUri, policy, platform);
    }
}
