package io.floci.aws.services.codeartifact;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.RunLabelledContainers;
import io.floci.aws.core.common.docker.SidecarHealthHelper;
import io.floci.core.docker.ContainerTeardown;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Lazily starts and manages the shared Reposilite container that backs CodeArtifact's Maven
 * format. Unlike the floci-io/floci-sidecars contract sidecars (Cedar, GraphQL), Reposilite is a
 * stock upstream image: there is no sidecar contract to speak, so readiness is just its own
 * {@code GET /api/status/health} and management calls authenticate with a token this manager
 * bootstraps the container with, generated fresh per process.
 *
 * <p>One repository-agnostic container backs every CodeArtifact domain/repository pair; a
 * CodeArtifact repository maps to a named Reposilite repository provisioned on first use (see
 * {@link ReposiliteSidecarClient#ensureRepository}), not to its own container.
 *
 * <p>Implements {@link ContainerTeardown} rather than observing {@code ShutdownEvent} directly:
 * {@code ContainerTeardowns} already drains every implementation both at process shutdown
 * and on {@code /state/reset}, so a reset now actually stops the managed
 * container instead of leaving it running with every {@code CodeArtifactRepository} record that
 * named it gone.
 */
@ApplicationScoped
public class ReposiliteSidecarManager implements ContainerTeardown {
    static final String IMAGE_ENV = "FLOCI_SERVICES_CODEARTIFACT_MAVEN_IMAGE";
    static final String URL_ENV = "FLOCI_SERVICES_CODEARTIFACT_MAVEN_URL";
    static final String MANAGED_TOKEN_NAME = "floci-manager";

    private static final Logger LOG = Logger.getLogger(ReposiliteSidecarManager.class);
    private static final String CONTAINER_NAME = "floci-reposilite";
    private static final int REPOSILITE_PORT = 8080;
    private static final String HEALTH_PATH = "/api/status/health";
    private static final int GENERATED_SECRET_BYTES = 24;

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final String managedSecret;
    private final RunLabelledContainers runContainers;
    private final BackendNetworks backendNetworks;

    private volatile String resolvedUrl;
    private volatile String containerId;
    private volatile String resolvedTokenName;
    private volatile String resolvedTokenSecret;

    @Inject
    public ReposiliteSidecarManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                                     EmulatorConfig config, @Named("codeartifact") RunLabelledContainers runContainers,
                                     BackendNetworks backendNetworks) {
        this(containerBuilder, lifecycleManager, config, generateSecret(), runContainers, backendNetworks);
    }

    ReposiliteSidecarManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                              EmulatorConfig config, String managedSecret, BackendNetworks backendNetworks) {
        this(containerBuilder, lifecycleManager, config, managedSecret,
                new CodeArtifactContainerRuns(lifecycleManager, config).containers(), backendNetworks);
    }

    ReposiliteSidecarManager(ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                              EmulatorConfig config, String managedSecret, RunLabelledContainers runContainers,
                              BackendNetworks backendNetworks) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
        this.managedSecret = managedSecret;
        this.runContainers = runContainers;
        this.backendNetworks = backendNetworks;
    }

    /**
     * Whether there could possibly be anything on the Reposilite side to release: either
     * {@link #ensureReady()} has already resolved an endpoint in this process, or
     * {@code FLOCI_SERVICES_CODEARTIFACT_MAVEN_URL} names an external instance this process has
     * simply not talked to yet. Never starts anything itself, unlike {@link #ensureReady()}.
     *
     * <p>The two cases are not the same guarantee. A managed container keeps no volume, so one
     * that was never started this process could not hold anything, full stop. An external,
     * pre-configured instance's lifecycle is independent of this process's {@code resolvedUrl}: it
     * may already hold real data from an earlier Floci run, so "this process has not resolved it
     * yet" must not be read as "nothing is there" the way it can for the managed case.
     */
    public boolean isStarted() {
        if (resolvedUrl != null) {
            return true;
        }
        Optional<String> configuredUrl = config.services().codeartifact().mavenUrl();
        return configuredUrl.isPresent() && !configuredUrl.get().isBlank();
    }

    /** Base URL of a ready Reposilite instance, starting the managed container if needed. */
    public synchronized String ensureReady() {
        if (resolvedUrl != null) {
            if (containerId == null || SidecarHealthHelper.probeHealth(resolvedUrl, HEALTH_PATH)) {
                return resolvedUrl;
            }
            discardStaleManagedEndpoint();
        }
        Optional<String> configuredUrl = config.services().codeartifact().mavenUrl();
        if (configuredUrl.isPresent() && !configuredUrl.get().isBlank()) {
            String url = trimTrailingSlash(configuredUrl.get());
            String token = config.services().codeartifact().mavenToken().orElse("");
            int separator = token.indexOf(':');
            if (separator <= 0) {
                throw new IllegalStateException(URL_ENV + " is set but " + "the matching token property "
                        + "(name:secret) is missing or malformed.");
            }
            resolvedTokenName = token.substring(0, separator);
            resolvedTokenSecret = token.substring(separator + 1);
            SidecarHealthHelper.probeHealth(url, HEALTH_PATH);
            resolvedUrl = url;
            LOG.infov("Using pre-configured Reposilite sidecar URL: {0}", resolvedUrl);
            return resolvedUrl;
        }
        startContainer();
        return resolvedUrl;
    }

    /** {@code Authorization} header value for the token {@link #ensureReady()} authenticated with. */
    public String basicAuthHeader() {
        String credentials = resolvedTokenName + ":" + resolvedTokenSecret;
        return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }

    private void discardStaleManagedEndpoint() {
        String staleUrl = resolvedUrl;
        String staleContainerId = containerId;
        resolvedUrl = null;
        containerId = null;
        LOG.warnv("Reposilite sidecar at {0} is no longer healthy; restarting the managed container", staleUrl);
        if (staleContainerId != null) {
            try {
                lifecycleManager.stopAndRemove(staleContainerId, null);
            } catch (Exception e) {
                LOG.debugv(e, "Failed to remove stale Reposilite sidecar container {0}", staleContainerId);
            }
        }
    }

    private void startContainer() {
        Optional<Integer> memoryMb = config.services().codeartifact().mavenContainerMemoryMb();
        Optional<Integer> cpuUnits = config.services().codeartifact().mavenContainerCpuUnits();
        requirePositiveLimit(memoryMb, "maven-container-memory-mb");
        requirePositiveLimit(cpuUnits, "maven-container-cpu-units");
        String image = config.services().codeartifact().mavenImage();
        LOG.infov("Starting Reposilite sidecar container using image {0}", image);
        String containerName = ContainerStorageHelper.dockerName(config, CONTAINER_NAME);
        // Only a container this deployment owns under the fixed name (and its legacy name) is removed: with a
        // resource namespace that is checked against the container's own namespace label, by its immutable ID.
        ContainerStorageHelper.removeStaleContainerStrict(config, lifecycleManager, containerName, false);

        // Loopback-only, as Verdaccio, pypiserver and BaGetter are: Reposilite trusts its bootstrap token alone,
        // so publishing it on every interface would expose its management API to anyone who can reach the host.
        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(image)
                .withName(containerName)
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("codeartifact", null, null, null))
                .withLabels(runContainers.labels())
                .withEnv("REPOSILITE_OPTS", "--token " + MANAGED_TOKEN_NAME + ":" + managedSecret)
                .withLabels(BackendNetworks.memberLabels("codeartifact"))
                .withNetworkMode(backendNetworks.network("codeartifact", config.services().codeartifact().dockerNetwork()))
                .withEmbeddedDns()
                .withLogRotation();
        // Floci running natively reaches it on the host's loopback; in a container, on CodeArtifact's backend network.
        if (backendNetworks.exposesOnlyToItsNetwork()) {
            specBuilder.withExposedPort(REPOSILITE_PORT);
        } else {
            specBuilder.withLoopbackPortBinding(REPOSILITE_PORT, 0);
        }
        memoryMb.ifPresent(specBuilder::withMemoryMb);
        cpuUnits.ifPresent(specBuilder::withCpuUnits);
        ContainerSpec spec = specBuilder.build();
        ContainerInfo info = lifecycleManager.createAndStart(spec);
        EndpointInfo endpoint = info.getEndpoint(REPOSILITE_PORT);
        containerId = info.containerId();
        resolvedTokenName = MANAGED_TOKEN_NAME;
        resolvedTokenSecret = managedSecret;
        String url = "http://" + endpoint;
        SidecarHealthHelper.waitForHealth(url, HEALTH_PATH);
        resolvedUrl = url;
        LOG.infov("Reposilite sidecar is ready at {0}", resolvedUrl);
    }

    @Override
    public synchronized void stopManagedContainers() {
        if (containerId == null) {
            return;
        }
        LOG.info("Stopping Reposilite sidecar container");
        lifecycleManager.stopAndRemoveStrict(containerId, null);
        containerId = null;
        resolvedUrl = null;
        resolvedTokenName = null;
        resolvedTokenSecret = null;
    }

    private static void requirePositiveLimit(Optional<Integer> limit, String property) {
        if (limit.isPresent() && limit.get() <= 0) {
            throw new IllegalArgumentException("floci.services.codeartifact." + property + " must be positive");
        }
    }

    private static String trimTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String generateSecret() {
        byte[] bytes = new byte[GENERATED_SECRET_BYTES];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
