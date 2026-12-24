package io.floci.aws.services.floci.duck;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.SidecarHealthHelper;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerTeardown;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Lazily starts and manages the floci-duck sidecar container.
 *
 * On the first call to {@link #ensureReady()}, Floci pulls the image and starts
 * a named container "floci-duck". Subsequent calls return the cached URL immediately.
 *
 * If {@code floci.services.duck.url} is configured, container management is
 * skipped entirely and that URL is used as-is, which suits Docker Compose setups where
 * the user runs floci-duck as a separate service.
 *
 * <p>The container Floci starts always requires a bearer token on {@code /query} and {@code /execute}: the one
 * {@code floci.services.duck.token} sets, or else one Floci mints for the process. floci-duck's API is meant for a
 * trusted service in front of it, and a request can make it run any SQL DuckDB allows before it locks the request
 * down, with S3 credentials of the request's choosing, so nothing but Floci may call it.
 */
@ApplicationScoped
public class FlociDuckManager implements ContainerTeardown {

    /** A token an {@code Authorization} header can carry: visible ASCII, at least one character. */
    private static final Pattern BEARER_TOKEN = Pattern.compile("[\\x21-\\x7E]+");
    /** The bytes of the token Floci mints, read as base64url: 256 bits. */
    private static final int MINTED_TOKEN_BYTES = 32;

    private static final Logger LOG = Logger.getLogger(FlociDuckManager.class);
    private static final String CONTAINER_NAME = "duck";
    private static final int DUCK_PORT = 3000;
    private static final String HEALTH_PATH = "/health";

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;

    /**
     * The token the container Floci starts requires when {@code floci.services.duck.token} sets none, minted once for
     * the process: every container this process starts gets it, and a later process starts its own container with a
     * new one, so a floci-duck an earlier process left answers this one's requests with 401 until it is removed.
     */
    private final String processToken;

    private volatile String resolvedUrl;
    private volatile String containerId;
    private volatile boolean warnedOpenUrl;

    @Inject
    public FlociDuckManager(ContainerBuilder containerBuilder,
                            ContainerLifecycleManager lifecycleManager,
                            ContainerDetector containerDetector,
                            EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.config = config;
        this.processToken = mintToken(new SecureRandom());
    }

    private static String mintToken(SecureRandom random) {
        byte[] bytes = new byte[MINTED_TOKEN_BYTES];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Returns true if floci-duck is reachable without starting anything.
     * If a URL is pre-configured and healthy, that URL is cached for future ensureReady() calls.
     */
    public synchronized boolean isAvailable() {
        if (resolvedUrl != null) {
            return true;
        }
        Optional<String> configured = config.services().duck().url();
        if (configured.isPresent() && !configured.get().isBlank()) {
            String url = configured.get();
            if (SidecarHealthHelper.probeHealth(url, HEALTH_PATH)) {
                resolvedUrl = url;
                LOG.infov("floci-duck is available at pre-configured URL: {0}", url);
                warnIfOpen();
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the floci-duck base URL, starting the container on first call if needed.
     * Thread-safe — concurrent callers wait while the first thread does the pull+start.
     */
    public synchronized String ensureReady() {
        if (resolvedUrl != null) {
            return resolvedUrl;
        }

        Optional<String> configured = config.services().duck().url();
        if (configured.isPresent() && !configured.get().isBlank()) {
            resolvedUrl = configured.get();
            LOG.infov("Using pre-configured floci-duck URL: {0}", resolvedUrl);
            warnIfOpen();
            return resolvedUrl;
        }

        startContainer();
        return resolvedUrl;
    }

    /**
     * The bearer token floci-duck requires on {@code /query} and {@code /execute}: the one
     * {@code floci.services.duck.token} sets, which the managed container gets as {@code FLOCI_DUCK_TOKEN} and a
     * pre-configured floci-duck has to be started with, or else, for the container Floci starts, the one it minted for
     * the process ({@link #processToken}). Empty only for a pre-configured floci-duck with no token set, whose API is
     * as open as its operator left it; an empty value counts as unset, since the configuration reads it as absent.
     *
     * <p>A value that is blank or holds a character an HTTP header cannot carry (whitespace, a control or a non-ASCII
     * character) is refused rather than dropped, which would leave the API open, and rather than sent, which would
     * fail in the HTTP client with an error that quotes it. The refusal names the setting, never the value.
     */
    public Optional<String> token() {
        Optional<String> token = config.services().duck().token();
        if (token.isPresent() && !BEARER_TOKEN.matcher(token.get()).matches()) {
            throw new IllegalStateException("floci.services.duck.token must be printable ASCII with no whitespace;"
                    + " the configured value is not, so floci-duck is not used");
        }
        if (token.isPresent() || configuredUrl()) {
            return token;
        }
        return Optional.of(processToken);
    }

    private boolean configuredUrl() {
        Optional<String> configured = config.services().duck().url();
        return configured.isPresent() && !configured.get().isBlank();
    }

    /** Says once that a pre-configured floci-duck is used with no token, which leaves its API open. */
    private void warnIfOpen() {
        if (!warnedOpenUrl && config.services().duck().token().isEmpty()) {
            warnedOpenUrl = true;
            LOG.warn("floci.services.duck.url is set without floci.services.duck.token: the floci-duck there accepts "
                    + "SQL from anyone who can reach it; start it with FLOCI_DUCK_TOKEN and set the same value in "
                    + "floci.services.duck.token");
        }
    }

    private void startContainer() {
        // Refused before anything is touched, so a bad token leaves no container half started.
        String token = token().orElseThrow();
        String image = config.services().duck().defaultImage();
        LOG.infov("Starting floci-duck container using image {0}", image);

        String containerName = ContainerStorageHelper.dockerName(config, CONTAINER_NAME);
        ContainerStorageHelper.removeStaleDatalessContainerStrict(config, lifecycleManager, containerName);

        ContainerBuilder.Builder builder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withLabels(ContainerStorageHelper.ownedIdentityLabels(config, "duck", CONTAINER_NAME, null, null))
                .withInit()
                // No S3 credential of its own: each request names the one its S3 calls sign with.
                .withEnv("FLOCI_DUCK_S3_REGION", config.defaultRegion());
        builder.withEnv("FLOCI_DUCK_TOKEN", token);
        ContainerSpec spec = builder
                .withLoopbackPortBinding(DUCK_PORT, 0)
                .withDockerNetwork(config.docker().network())
                .withEmbeddedDns()
                .withHostDockerInternalOnLinux()
                .withLogRotation()
                .build();

        ContainerInfo info = lifecycleManager.createAndStart(spec);
        EndpointInfo endpoint = info.getEndpoint(DUCK_PORT);
        containerId = info.containerId();

        String url = "http://" + endpoint;
        LOG.infov("floci-duck container started, waiting for health check at {0}", url);
        SidecarHealthHelper.waitForHealth(url, HEALTH_PATH);

        resolvedUrl = url;
        LOG.infov("floci-duck is ready at {0}", resolvedUrl);
    }

    /**
     * Stops the managed container at process shutdown and on {@code /state/reset}, and forgets it, so the next use
     * starts a fresh one. Its URL is dropped even when Docker could not confirm the removal, so no caller is sent
     * to a container that may be stopped; the id is kept for the next teardown to retry. A pre-configured URL is
     * not this process's to stop and is kept.
     */
    @Override
    public synchronized void stopManagedContainers() {
        if (containerId == null) {
            return;
        }
        LOG.info("Stopping floci-duck container");
        resolvedUrl = null;
        lifecycleManager.stopAndRemoveStrict(containerId, null);
        containerId = null;
    }
}
