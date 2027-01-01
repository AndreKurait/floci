package io.floci.aws.services.ecr.registry;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerMount;
import com.github.dockerjava.api.model.ContainerPort;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerPresence;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerNetworks;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.SidecarHealthHelper;
import io.floci.aws.lifecycle.ShutdownHook;
import io.floci.aws.lifecycle.ShutdownOrder;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.bouncycastle.crypto.generators.OpenBSDBCrypt;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manages the lifecycle of the shared {@code registry:2} container that backs
 * Floci's emulated ECR. There is one container per Floci instance, started
 * lazily on first use and reused across restarts.
 *
 * <p>Methods that compute URIs ({@link #getRepositoryUri}, {@link #getProxyEndpoint})
 * never start the registry. They read the account and region from {@link EmulatorConfig}
 * and the port from {@link #advertisedPort()}, which inspects Floci's own container only
 * when Floci runs in one and falls back to the configured port. Only
 * {@link #ensureStarted()} manages the registry container.
 *
 * <p>Only Floci dials the registry: every client, the Docker daemon's pulls for Lambda, ECS and EMR Serverless and an
 * EKS node's containerd mirror included, reaches Floci's own port, where {@link EcrRegistryDataPlane} checks the
 * request before it forwards it. So the registry joins ECR's own backend network ({@link BackendNetworks}), which
 * only it and Floci are on, never the network workloads share, where a container could otherwise push to it past
 * every check. With Floci in a container it publishes no port; natively Floci reaches it through a loopback publish.
 * {@code floci.services.ecr.docker-network} puts it on another network instead.
 *
 * <p>The registry also takes only Floci's requests: it runs its own htpasswd authentication, with a password this
 * process mints when it starts and holds only in memory. Only its bcrypt hash leaves the process, copied into the
 * registry container before the registry reads it; a registry an earlier process left running is given the new hash
 * and restarted before it is adopted. A registry that cannot be given it is not used.
 */
@ApplicationScoped
public class EcrRegistryManager implements ShutdownHook {

    private static final Logger LOG = Logger.getLogger(EcrRegistryManager.class);
    private static final int CONTAINER_INTERNAL_PORT = 5000;
    private static final int REPOSITORY_DELETION_TIMEOUT_SECONDS = 10;
    private static final int REPOSITORY_DELETION_KILL_GRACE_SECONDS = 1;
    private static final Duration REGISTRY_STARTUP_TIMEOUT = Duration.ofSeconds(10);
    private static final String NAMED_VOLUME = "ecr-registry-data";
    /** The service whose backend network the registry joins. */
    static final String SERVICE = "ecr";
    /** The registry user Floci authenticates as. */
    static final String REGISTRY_USER = "floci";
    /**
     * Where the registry reads its htpasswd file: a directory of its own, outside the storage it serves and whatever
     * the image's own layout, which the copy makes.
     */
    static final String HTPASSWD_DIRECTORY = "/auth";
    static final String HTPASSWD_FILE = "htpasswd";
    /**
     * bcrypt's lowest cost, since the registry checks every request: the password is 256 random bits, which no cost
     * would make any harder to guess.
     */
    private static final int HTPASSWD_BCRYPT_COST = 4;
    private static final long NANO_CPUS_PER_CPU = 1_000_000_000L;
    /** Where the registry has its data. */
    private static final String DATA_DIRECTORY = "/var/lib/registry";
    private static final String REPOSITORIES_PATH = DATA_DIRECTORY + "/docker/registry/v2/repositories/";
    private static final Pattern SHA256_DIGEST = Pattern.compile("sha256:[a-f0-9]{64}");
    /**
     * Names content that the registry has as a manifest of a repository, and as what a tag means if there is one. The
     * tag comes last, so nobody finds it before the rest. Arguments: the folder of the repository's manifests, the
     * digest, and the tag or nothing.
     */
    private static final String LINK_MANIFEST = """
            set -eu
            manifests=$1 digest=$2 tag=$3
            link() {
              mkdir -p "$1"
              printf %s "$digest" > "$1/link.new"
              mv "$1/link.new" "$1/link"
            }
            link "$manifests/revisions/sha256/${digest#sha256:}"
            [ -n "$tag" ] || exit 0
            link "$manifests/tags/$tag/index/sha256/${digest#sha256:}"
            link "$manifests/tags/$tag/current"
            """;
    private static final Pattern REVISION_LINK = Pattern.compile(".*/_manifests/revisions/sha256/([a-f0-9]{64})/link");
    private static final int GC_KILL_GRACE_SECONDS = 2;
    static final long RECONCILE_RETRY_MILLIS = 30_000;

    /**
     * Matches an AWS-shaped ECR image URI in any partition:
     * {@code <account>.dkr.ecr.<region>.<dnsSuffix>/<repo>[:tag]}.
     */
    private static final Pattern AWS_ECR_URI = Pattern.compile(
            "^([0-9]{12})\\.dkr\\.ecr\\.([a-z0-9-]+)\\." + AwsPartitions.dnsSuffixRegex() + "(?::443)?/(.+)$");

    /**
     * The suffix of an account's registry host Floci's ECR serves, {@code <account>.dkr.ecr.<region>.localhost[.floci.io]}
     * with or without a port, as {@code EcrRegistryDataPlane}'s {@code ECR_HOST} accepts it.
     */
    private static final String FLOCI_REGISTRY_HOST = "localhost(?:\\.floci\\.io)?(?::[0-9]+)?";
    /** A loopback registry host and port: {@code localhost[.floci.io]}, 127.0.0.0/8 or {@code [::1]}. */
    private static final String LOOPBACK_REGISTRY_HOST =
            "(?:localhost(?:\\.floci\\.io)?|127(?:\\.[0-9]{1,3}){3}|\\[::1\\]):[0-9]+";
    /** A path-style reference on any host, {@code <host>/<account>/<region>/<repo>}; see {@link #servedRegistryHosts}. */
    private static final Pattern PATH_STYLE_IMAGE = Pattern.compile("^([^/]+)/([0-9]{12})/([a-z0-9-]+)/(.+)$");

    /**
     * The Region of an image in an ECR repository: in {@code <account>.dkr.ecr.<region>.<dnsSuffix>/<repo>}, AWS's
     * form in any partition, or in {@code <account>.dkr.ecr.<region>.localhost:<port>/<repo>}, Floci's
     * {@code repositoryUri} in the default URI style, or in {@code localhost:<port>/<account>/<region>/<repo>},
     * Floci's in the path style.
     */
    private static final Pattern ECR_IMAGE_REGION = Pattern.compile("^(?:[0-9]{12}\\.dkr\\.ecr\\.([a-z0-9-]+)\\.(?:"
            + AwsPartitions.dnsSuffixRegex() + "(?::443)?|" + FLOCI_REGISTRY_HOST + ")"
            + "|" + LOOPBACK_REGISTRY_HOST + "/[0-9]{12}/([a-z0-9-]+))/.+$");

    /** The account, Region and path of an image in an ECR repository, in {@link #ECR_IMAGE_REGION}'s forms. */
    private static final Pattern ECR_IMAGE_PARTS = Pattern.compile("^(?:([0-9]{12})\\.dkr\\.ecr\\.([a-z0-9-]+)\\.(?:"
            + AwsPartitions.dnsSuffixRegex() + "(?::443)?|" + FLOCI_REGISTRY_HOST + ")"
            + "|" + LOOPBACK_REGISTRY_HOST + "/([0-9]{12})/([a-z0-9-]+))/(.+)$");

    /**
     * The container name actually in use. Differs from {@link #registryContainerName()} only when
     * a legacy-named container surviving a pre-migration version was adopted.
     */
    private volatile String activeContainerName;

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerLogStreamer logStreamer;
    private final ContainerDetector containerDetector;
    private final CurrentContainerNetworkResolver currentContainerNetworkResolver;
    private final PortAllocator portAllocator;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final BackendNetworks backendNetworks;
    /** Whether the warning that the configured network is shared has been logged, once a process. */
    private boolean warnedSharedNetwork;
    /** The registry's credential, as the {@code Authorization} value of a request: minted once, held only here. */
    private final String registryAuthorization;
    /** The registry's htpasswd entry for that credential: its bcrypt hash, never the password. */
    private final byte[] htpasswd;
    private volatile Clock clock;
    private volatile Sleeper sleeper;

    private volatile boolean started;
    private volatile boolean ready;
    private volatile boolean reconciled;
    /** When a reconcile retry last failed, by {@link #clock}; 0 while none has. */
    private volatile long reconcileRetryFailedAt;
    // Bug #6150: Track active garbage collection window
    private volatile boolean garbageCollecting;
    private final Object writeAdmissionLock = new Object();
    private int admittedWrites;
    private volatile String activeGcExecId;
    /** host:port Docker reports for the running registry; null until one is started or adopted. */
    private volatile String registryAddress;
    private final Object clientLock = new Object();
    /**
     * The client {@link #httpClient()} hands out, and the endpoint and registry container it is bound to; guarded by
     * clientLock.
     */
    private RegistryHttpClient client;
    private String clientBaseUrl;
    private String clientContainerId;
    private volatile boolean unavailableLogged;
    private volatile String unavailableReason;
    private volatile int hostPort;
    private volatile String containerId;
    private volatile Closeable logStream;
    private volatile Consumer<List<String>> reconcileHook;
    /** The registry's volume, if the running registry's start made it: nobody had images in it. Guarded by this. */
    private String volumeMade;
    /** Whether the Docker daemon is Docker Desktop; null until the daemon has answered. */
    private volatile Boolean dockerDesktop;

    @Inject
    public EcrRegistryManager(ContainerBuilder containerBuilder,
                              ContainerLifecycleManager lifecycleManager,
                              ContainerLogStreamer logStreamer,
                              ContainerDetector containerDetector,
                              CurrentContainerNetworkResolver currentContainerNetworkResolver,
                              PortAllocator portAllocator,
                              EmulatorConfig config,
                              RegionResolver regionResolver,
                              BackendNetworks backendNetworks) {
        this(containerBuilder, lifecycleManager, logStreamer, containerDetector,
                currentContainerNetworkResolver, portAllocator, config, regionResolver, backendNetworks,
                Clock.systemUTC(), Thread::sleep);
    }

    EcrRegistryManager(ContainerBuilder containerBuilder,
                       ContainerLifecycleManager lifecycleManager,
                       ContainerLogStreamer logStreamer,
                       ContainerDetector containerDetector,
                       CurrentContainerNetworkResolver currentContainerNetworkResolver,
                       PortAllocator portAllocator,
                       EmulatorConfig config,
                       RegionResolver regionResolver,
                       BackendNetworks backendNetworks,
                       Clock clock,
                       Sleeper sleeper) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.logStreamer = logStreamer;
        this.containerDetector = containerDetector;
        this.currentContainerNetworkResolver = currentContainerNetworkResolver;
        this.portAllocator = portAllocator;
        this.config = config;
        this.regionResolver = regionResolver;
        this.backendNetworks = backendNetworks;
        // Seeded at run time, never in a native image's heap.
        SecureRandom random = new SecureRandom();
        byte[] secretBytes = new byte[32];
        random.nextBytes(secretBytes);
        char[] secret = Base64.getUrlEncoder().withoutPadding().encodeToString(secretBytes).toCharArray();
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        this.htpasswd = (REGISTRY_USER + ":" + OpenBSDBCrypt.generate("2y", secret, salt, HTPASSWD_BCRYPT_COST) + "\n")
                .getBytes(StandardCharsets.UTF_8);
        this.registryAuthorization = "Basic " + Base64.getEncoder().encodeToString(
                (REGISTRY_USER + ":" + new String(secret)).getBytes(StandardCharsets.UTF_8));
        Arrays.fill(secret, '\0');
        this.hostPort = config.services().ecr().registryBasePort();
        this.clock = clock;
        this.sleeper = sleeper;
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    void setClock(Clock clock) {
        this.clock = clock;
    }

    void setSleeper(Sleeper sleeper) {
        this.sleeper = sleeper;
    }

    /**
     * Rewrites a real-AWS-shaped ECR image URI to point at Floci's loopback registry,
     * starting the backing registry container on first use. Any image that doesn't
     * match the AWS ECR URI shape (e.g. a plain Docker Hub reference or an image
     * already pointing at Floci's registry) is returned unchanged, without starting
     * the registry container, as is an AWS-shaped URI naming an image the Docker
     * daemon already has (under the reference {@link ContainerBuilder#resolveImage}
     * launches, so {@code floci.docker.image-registry-base} is honoured) while
     * {@code floci.services.ecr.prefer-local-images} is on.
     */
    public String rewriteImageUri(String image) {
        if (image == null) {
            return null;
        }
        if (!config.services().ecr().enabled()) {
            return image;
        }
        Matcher m = AWS_ECR_URI.matcher(image);
        if (!m.matches()) {
            return image;
        }
        if (isLocallyBuilt(image)) {
            LOG.infov("Using locally present image {0} as-is (not rewriting to the emulated ECR registry)",
                    containerBuilder.resolveImage(image));
            return image;
        }
        String account = m.group(1);
        String region = m.group(2);
        String repoAndTag = m.group(3);
        ensureStarted();
        String rewritten;
        if (dockerDesktop()) {
            // Docker Desktop's daemon runs in a VM and dials localhost there, where a host port Docker
            // chose for Floci's container is not bound. It sends any other registry name through its
            // host proxy, which reaches the port, and pulls *.localhost over plain HTTP.
            rewritten = account + ".dkr.ecr." + region + ".localhost:" + advertisedPort() + "/" + repoAndTag;
        } else {
            // Path style on localhost whatever style the API advertises. A daemon with the
            // containerd image store, the default from Docker Engine 29, reaches only localhost and
            // 127.0.0.1 over plain HTTP and takes every other name, *.localhost included, for an
            // HTTPS registry: Floci's plain port cannot answer that, and its TLS port cannot prove
            // itself to a daemon that does not trust Floci's CA.
            rewritten = "localhost:" + advertisedPort() + "/" + internalRepoName(account, region, repoAndTag);
        }
        LOG.infov("Rewriting ECR image URI {0} -> {1}", image, rewritten);
        return rewritten;
    }

    /**
     * {@link #rewriteImageUri(String)} of an image that was deployed as {@code deployed}, its reference by digest, so that
     * a tag that has moved since does not change what starts. An image that the daemon holds itself and
     * {@code prefer-local-images} prefers stays the one its tag names. So does an image while Floci's ECR is off: the
     * digest is that of Floci's registry, and the image comes from another then.
     */
    public String rewriteImageUri(String image, String deployed) {
        return rewriteImageUri(deployed == null || !config.services().ecr().enabled() || isLocallyBuilt(image)
                ? image : deployed);
    }

    /**
     * The repository, tag and digest named by an AWS-shaped or emulator ECR image reference.
     */
    public static Optional<EcrImage> ecrImage(String image) {
        Matcher m = image != null ? ECR_IMAGE_PARTS.matcher(canonicalReference(image)) : null;
        if (m == null || !m.matches()) {
            return Optional.empty();
        }
        return Optional.of(ecrImage(m.group(1) != null ? m.group(1) : m.group(3),
                m.group(2) != null ? m.group(2) : m.group(4), m.group(5)));
    }

    /**
     * {@link #ecrImage(String)}, plus the path-style references on a host Floci itself serves
     * ({@link #servedRegistryHosts}): its base URL, advertised hostname or Docker host override, under which the
     * registry data plane serves the same repositories. A path-style reference on any other host stays outside ECR, so
     * a pull of a third-party image is never handed an ECR pull lease.
     */
    public static Optional<EcrImage> ecrImage(String image, EmulatorConfig config) {
        Optional<EcrImage> known = ecrImage(image);
        if (known.isPresent() || image == null) {
            return known;
        }
        Matcher path = PATH_STYLE_IMAGE.matcher(image);
        if (!path.matches() || !servedRegistryHosts(config).contains(canonicalAuthority(path.group(1)))) {
            return Optional.empty();
        }
        return Optional.of(ecrImage(path.group(2), path.group(3), path.group(4)));
    }

    /** {@link #imageRegion(String)}, plus {@link #ecrImage(String, EmulatorConfig)}'s served path-style hosts. */
    public static Optional<String> imageRegion(String image, EmulatorConfig config) {
        Optional<String> known = imageRegion(image);
        return known.isPresent() ? known : ecrImage(image, config).map(EcrImage::region);
    }

    /**
     * The {@code host:port} names Floci serves its registry under besides loopback: the base URL's host with its own
     * port and with {@code floci.port}, and {@code floci.hostname} and the effective Docker host override with
     * {@code floci.port}. Lower case, IPv6 literals bracketed.
     */
    static Set<String> servedRegistryHosts(EmulatorConfig config) {
        Set<String> hosts = new HashSet<>();
        if (config == null) {
            return hosts;
        }
        int port = config.port();
        String baseUrl = config.baseUrl();
        if (baseUrl != null && !baseUrl.isBlank()) {
            try {
                URI uri = URI.create(baseUrl.trim());
                if (uri.getHost() != null) {
                    int basePort = uri.getPort() >= 0 ? uri.getPort()
                            : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
                    hosts.add(authority(uri.getHost(), basePort));
                    hosts.add(authority(uri.getHost(), port));
                }
            } catch (IllegalArgumentException malformed) {
                LOG.debugv("floci.base-url {0} names no registry host: {1}", baseUrl, malformed.getMessage());
            }
        }
        Optional<String> hostname = config.hostname();
        if (hostname != null) {
            hostname.filter(name -> !name.isBlank()).ifPresent(name -> hosts.add(authority(name.trim(), port)));
        }
        Optional<String> override = config.docker().hostOverride();
        if (override != null) {
            override.filter(name -> !name.isBlank()).ifPresent(name -> hosts.add(authority(name.trim(), port)));
        }
        return hosts;
    }

    private static String authority(String host, int port) {
        String name = host.toLowerCase(Locale.ROOT);
        if (name.contains(":") && !name.startsWith("[")) {
            name = "[" + name + "]";
        }
        return canonicalAuthority(name + ":" + port);
    }

    /**
     * The reference with its registry host in the one spelling the matchers know, so a host Docker accepts in another
     * spelling (upper case, a trailing dot, a long IPv6 loopback) is classified as the host it names.
     */
    private static String canonicalReference(String image) {
        int slash = image.indexOf('/');
        return slash <= 0 ? image : canonicalAuthority(image.substring(0, slash)) + image.substring(slash);
    }

    /**
     * A registry host and optional port in lower case, without a trailing dot on the name, and with any spelling of
     * the IPv6 loopback as {@code [::1]}.
     */
    static String canonicalAuthority(String authority) {
        String lower = authority.toLowerCase(Locale.ROOT);
        if (lower.startsWith("[")) {
            int close = lower.indexOf(']');
            if (close < 0) {
                return lower;
            }
            String inner = lower.substring(1, close);
            String rest = lower.substring(close + 1);
            // Only a bracketed IPv6 literal (it holds a colon) is parsed, and never as a name, so no spelling of a
            // registry host makes Floci resolve it. Loopback is the data plane's own predicate.
            if (inner.indexOf(':') >= 0 && inner.matches("[0-9a-f:.]+")
                    && NetworkExposureGuard.isLoopback("[" + inner + "]")) {
                return "[::1]" + rest;
            }
            return "[" + inner + "]" + rest;
        }
        int colon = lower.lastIndexOf(':');
        String host = colon > 0 ? lower.substring(0, colon) : lower;
        String port = colon > 0 ? lower.substring(colon) : "";
        return (host.endsWith(".") ? host.substring(0, host.length() - 1) : host) + port;
    }

    private static EcrImage ecrImage(String registryId, String region, String reference) {
        String path = reference;
        String digest = null;
        int at = path.indexOf('@');
        if (at >= 0) {
            digest = path.substring(at + 1);
            path = path.substring(0, at);
        }
        String tag = null;
        int colon = path.lastIndexOf(':');
        if (colon > path.lastIndexOf('/')) {
            tag = path.substring(colon + 1);
            path = path.substring(0, colon);
        }
        return new EcrImage(registryId, region, path, digest == null && tag == null ? "latest" : tag, digest);
    }

    /** An image in an ECR repository: its registry, Region and repository, and the tag or the digest asked for. */
    public record EcrImage(String registryId, String region, String repository, String tag, String digest) {}

    /** The Region of an AWS-shaped or emulator ECR reference, empty for an image outside ECR. */
    public static Optional<String> imageRegion(String image) {
        Matcher m = image != null ? ECR_IMAGE_REGION.matcher(canonicalReference(image)) : null;
        if (m == null || !m.matches()) {
            return Optional.empty();
        }
        return Optional.of(m.group(1) != null ? m.group(1) : m.group(2));
    }

    /**
     * True when {@code floci.services.ecr.prefer-local-images} is on and the Docker daemon already holds the image.
     * With IAM enforcement on, an image under an ECR URI is always the registry's.
     */
    public boolean isLocallyBuilt(String image) {
        return config.services().ecr().preferLocalImages() && !config.services().iam().enforcementEnabled()
                && isPresentOnDaemon(containerBuilder.resolveImage(image));
    }

    /** Whether the Docker daemon holds the image under that reference. */
    public boolean isPresentOnDaemon(String image) {
        try {
            lifecycleManager.getDockerClient().inspectImageCmd(image).exec();
            return true;
        } catch (NotFoundException e) {
            return false;
        } catch (RuntimeException e) {
            LOG.debugv("Could not inspect image {0} on the Docker daemon ({1}); rewriting to the emulated ECR registry",
                    image, e.getMessage());
            return false;
        }
    }

    private boolean dockerDesktop() {
        Boolean cached = dockerDesktop;
        if (cached != null) {
            return cached;
        }
        try {
            String os = lifecycleManager.getDockerClient().infoCmd().exec().getOperatingSystem();
            cached = os != null && os.toLowerCase(Locale.ROOT).contains("docker desktop");
        } catch (RuntimeException e) {
            LOG.warnv("Could not read the operating system of the Docker daemon ({0}); pulling ECR images from localhost",
                    e.getMessage());
            return false;
        }
        dockerDesktop = cached;
        return cached;
    }

    /** Returns the docker-pullable repository URI for the given account/region/name. */
    public String getRepositoryUri(String accountId, String region, String repoName) {
        if (config.services().ecr().nativeUri()) {
            return nativeRegistryHost(accountId, region) + "/" + repoName;
        }
        return repositoryUri(accountId, region, repoName, tlsUriEnabled() ? "localhost.floci.io" : "localhost");
    }

    private String repositoryUri(String accountId, String region, String repoName, String domain) {
        int port = advertisedPort();
        String style = config.services().ecr().uriStyle();
        if ("path".equalsIgnoreCase(style)) {
            return domain + ":" + port + "/" + accountId + "/" + region + "/" + repoName;
        }
        return accountId + ".dkr.ecr." + region + "." + domain + ":" + port + "/" + repoName;
    }

    private static String nativeRegistryHost(String accountId, String region) {
        return accountId + ".dkr.ecr." + region + "." + AwsRegions.dnsSuffixFor(region);
    }

    private boolean tlsUriEnabled() {
        return config.services().ecr().tlsUri() && config.tls().enabled();
    }

    /**
     * The address a blob can be fetched from through Floci's registry endpoint: the repository URI's
     * host, with {@code /v2/<repository>/blobs/<digest>}, over the scheme the proxy endpoint uses.
     */
    public String blobUrl(String repositoryUri, String digest) {
        int slash = repositoryUri.indexOf('/');
        String endpoint = getProxyEndpoint();
        String scheme = endpoint.substring(0, endpoint.indexOf("://"));
        return scheme + "://" + repositoryUri.substring(0, slash) + "/v2/" + repositoryUri.substring(slash + 1)
                + "/blobs/" + digest;
    }

    /**
     * Returns the proxy endpoint a docker daemon should log into for any ECR repo.
     *
     * <p>An ECR registry is regional, so the region in the endpoint is the region of the
     * calling request, matching the one in the {@link #getRepositoryUri} of every repository
     * in that registry. A client logs in to this endpoint and then pushes to those URIs, so
     * the two must name the same host.
     */
    public String getProxyEndpoint() {
        return getProxyEndpoint(regionResolver.getAccountId(), regionResolver.getRegion());
    }

    public String getProxyEndpoint(String accountId, String region) {
        if (config.services().ecr().nativeUri()) {
            return "https://" + nativeRegistryHost(accountId, region);
        }
        if (tlsUriEnabled()) {
            String host = "path".equalsIgnoreCase(config.services().ecr().uriStyle())
                    ? "localhost.floci.io"
                    : accountId + ".dkr.ecr."
                            + region + ".localhost.floci.io";
            return "https://" + host + ":" + advertisedPort();
        }
        String scheme = config.services().ecr().tlsEnabled() ? "https" : "http";
        String host = "path".equalsIgnoreCase(config.services().ecr().uriStyle())
                ? "localhost" : accountId + ".dkr.ecr." + region + ".localhost";
        return scheme + "://" + host + ":" + advertisedPort();
    }

    /**
     * The port in every registry address Floci hands out. The Docker daemon performs login, push
     * and pull, and reaches Floci through the host port Floci's own container publishes for
     * {@code floci.port}. Outside a container, or when that port is not published, it is
     * {@code floci.port} itself.
     */
    public int advertisedPort() {
        int port = config.port();
        return currentContainerNetworkResolver.resolvePublishedPort(port).orElse(port);
    }

    /** Returns the effective registry port. Stable across calls once {@link #ensureStarted} runs. */
    public int effectivePort() {
        return hostPort;
    }

    /** Internal namespace prefix used to isolate cross-account/region repos within the shared registry. */
    public String internalRepoName(String accountId, String region, String repoName) {
        return accountId + "/" + region + "/" + repoName;
    }

    /**
     * The registry endpoint reachable from other containers on the Docker network:
     * the container name plus the container-internal port (not the published host port).
     */
    public String internalEndpoint() {
        // In-network clients reach the registry by container name, so this must be the name the
        // container actually has: a legacy-named survivor keeps resolving through its own name.
        String name = activeContainerName != null ? activeContainerName : registryContainerName();
        return "http://" + name + ":" + CONTAINER_INTERNAL_PORT;
    }

    /**
     * Returns the {@link RegistryHttpClient} bound to the current registry endpoint: one client while the endpoint
     * and the registry container stay the same, so its connections are pooled and reused, and a new one when either
     * changes. A client per call left one idle keep-alive connection behind for every request, dozens within a second
     * of a push, each with its own selector thread until it was collected. Keying on the container as well matters
     * when a registry is replaced at the same address (a reused Docker address, or the same host port): the old
     * client's pooled connections lead to the removed container, and the JDK retries only idempotent requests on a
     * reset connection, so a DELETE or PUT on one would fail.
     */
    public RegistryHttpClient httpClient() {
        String baseUrl;
        if (containerDetector.isRunningInContainer()) {
            // Not the container name: deleting the last repository replaces the container, and a
            // name lookup Floci cached for the old one keeps answering with its address.
            String address = registryAddress;
            baseUrl = address != null ? "http://" + address : internalEndpoint();
        } else {
            baseUrl = "http://localhost:" + effectivePort();
        }
        String container = containerId;
        synchronized (clientLock) {
            if (client == null || !baseUrl.equals(clientBaseUrl) || !Objects.equals(container, clientContainerId)) {
                // A client for an endpoint or container that changed is left to finish its in-flight requests and be
                // collected.
                client = config.services().ecr().acceptLocalImages() ? new LocalImagesClient(baseUrl)
                        : new RegistryHttpClient(baseUrl, registryAuthorization);
                clientBaseUrl = baseUrl;
                clientContainerId = container;
            }
            return client;
        }
    }

    /**
     * Registers a callback invoked once on first {@link #ensureStarted()} with the
     * list of repository names known to the backing registry. EcrService uses this
     * to recreate metadata entries for blobs whose metadata is missing (FR-013).
     */
    public void setReconcileHook(Consumer<List<String>> hook) {
        this.reconcileHook = hook;
    }

    /**
     * Reads the catalog into the reconcile hook again when the read at start failed, so a
     * registry that answered its health check but not its catalog does not leave the
     * repositories it holds without metadata. A no-op once a read succeeded, with no hook,
     * or before the registry started. A retry that fails waits {@link #RECONCILE_RETRY_MILLIS}
     * before the next, so a lookup made meanwhile does not pay a catalog read each time.
     *
     * <p>Holds the monitor {@link #ensureStarted()} and the storage deletes take, so the
     * hook's metadata writes cannot interleave with a forced repository delete.
     */
    public synchronized void ensureCatalogReconciled() {
        if (reconciled || reconcileHook == null || !started) {
            return;
        }
        long now = clock.millis();
        if (reconcileRetryFailedAt != 0 && now - reconcileRetryFailedAt < RECONCILE_RETRY_MILLIS) {
            return;
        }
        runReconcileOnce();
        reconcileRetryFailedAt = reconciled ? 0 : now;
    }

    /** Whether the registry's catalog has been read into the reconcile hook since it started. */
    public boolean isCatalogReconciled() {
        return reconciled;
    }

    /**
     * Attempts {@link #ensureStarted()} and reports whether the backing registry is
     * usable, instead of propagating the failure. Callers that only need repository
     * metadata (ARN, URI, tags) use this so ECR's control plane keeps working when
     * Floci itself runs inside Docker without access to a Docker daemon; the registry
     * is retried on the next call and starts as soon as a daemon becomes reachable.
     *
     * @return true when the registry container is running
     */
    public boolean tryEnsureStarted() {
        if (!config.services().ecr().enabled()) {
            unavailableReason = "ECR is disabled";
            return false;
        }
        try {
            ensureStarted();
        } catch (RuntimeException e) {
            unavailableReason = lifecycleManager.isDockerReachable() ? e.getMessage()
                    : "no Docker daemon is reachable from Floci";
            if (!unavailableLogged) {
                unavailableLogged = true;
                LOG.warnv("ECR backing registry is unavailable ({0}). Repository metadata operations "
                        + "continue to work; image push, pull and image queries stay disabled until it "
                        + "starts.", e.getMessage());
            }
            return false;
        }
        if (started) {
            unavailableLogged = false;
        }
        return started;
    }

    /** Why {@link #tryEnsureStarted()} last reported the registry unusable. */
    public String unavailableReason() {
        return unavailableReason;
    }

    /**
     * Lazily starts (or reuses) the {@code registry:2} container. Idempotent and
     * thread-safe. Throws if Docker is unreachable or the registry does not become ready.
     */
    public void ensureStarted() {
        if (!config.services().ecr().enabled()) {
            throw new IllegalStateException("ECR is disabled, the backing registry is not started");
        }
        // Bug #6150: Fast-path probe avoids acquiring the monitor when already running
        if (ready) {
            ContainerPresence presence = lifecycleManager.presenceOf(containerId);
            if (presence == ContainerPresence.RUNNING || presence == ContainerPresence.UNKNOWN) {
                return;
            }
        }
        ensureStartedSynchronized();
    }

    private synchronized void ensureStartedSynchronized() {
        if (!config.services().ecr().enabled()) {
            throw new IllegalStateException("ECR is disabled, the backing registry is not started");
        }
        // Before anything that can stop or replace a registry container.
        Optional<Integer> memoryMb = config.services().ecr().registryMemoryMb();
        Optional<Integer> cpuUnits = config.services().ecr().registryCpuUnits();
        requirePositiveLimit(memoryMb, "registry-memory-mb");
        requirePositiveLimit(cpuUnits, "registry-cpu-units");
        if (started) {
            ContainerPresence presence = lifecycleManager.presenceOf(containerId);
            if (presence == ContainerPresence.RUNNING || presence == ContainerPresence.UNKNOWN) {
                if (!ready) {
                    completeStartup();
                }
                return;
            }
            String previousContainerId = containerId;
            closeLogStream();
            containerId = null;
            registryAddress = null;
            started = false;
            ready = false;
            // The recovered registry's catalog is read again: it can hold images the one read before did not.
            reconciled = false;
            reconcileRetryFailedAt = 0;
            if (presence == ContainerPresence.ABSENT) {
                portAllocator.release(hostPort);
                hostPort = config.services().ecr().registryBasePort();
            }
            LOG.infov("ECR backing registry container {0} is {1}; recovering it without restarting Floci",
                    previousContainerId, presence == ContainerPresence.ABSENT ? "gone" : "stopped");
        }
        // Another Floci can have run a registry on the volume since this one's last start.
        volumeMade = null;
        String name = registryContainerName();

        // Check for existing container to adopt. The registry survives shutdown by design and is
        // adopted BY NAME, so look up the pre-migration name too: otherwise an upgraded emulator
        // orphans the old container while it still holds the registry host port and its data.
        Optional<Container> existing = survivor(name);
        String adoptedName = name;
        if (existing.isEmpty()) {
            adoptedName = legacyRegistryContainerName();
            existing = survivor(adoptedName);
        }
        // The network is only named here, never made: a survivor still on a backend network made for the other mode
        // (internal in a container, a bridge with a publish natively) is removed below before the network is made
        // again for this one, which BackendNetworks does only once nothing else is on it.
        String expectedNetwork = registryNetworkName();
        if (existing.isPresent()) {
            if (!hasThisModesPorts(existing.get())) {
                LOG.infov(backendNetworks.exposesOnlyToItsNetwork()
                        ? "Recreating ECR backing registry {0} without a host port binding"
                        : "Recreating ECR backing registry {0} with a loopback-only port binding", adoptedName);
            } else if (!runsInit(existing.get())) {
                LOG.infov("Recreating ECR backing registry {0} with an init process", adoptedName);
            } else if (!authenticates(existing.get())) {
                LOG.infov("Recreating ECR backing registry {0} with authentication", adoptedName);
            } else if (!carriesConfiguredLimits(existing.get(), memoryMb, cpuUnits)) {
                LOG.infov("Recreating ECR backing registry {0} with the configured resource limits", adoptedName);
            } else if (!mountsGivenVolume(existing.get())) {
                LOG.infov("Recreating ECR backing registry {0} with the configured volume", adoptedName);
            } else if (!ContainerNetworks.onAnotherNetwork(existing.get(), expectedNetwork)) {
                this.activeContainerName = adoptedName;
                String network = registryNetwork();
                renewCredential(existing.get().getId());
                adoptExisting(existing.get(), network);
                completeStartup();
                return;
            }
            // Recreated under the current name; the data volume is resolved by its own probe.
            lifecycleManager.stopAndRemove(existing.get().getId(), null);
        }
        this.activeContainerName = name;
        String network = registryNetwork();

        try {
            if (backendNetworks.exposesOnlyToItsNetwork()) {
                // No host port: Floci reaches the registry at its address on the network.
                ContainerInfo info = lifecycleManager.createAndStart(registryContainerSpec(name, network, 0),
                        this::installCredential);
                this.containerId = info.containerId();
                rememberRegistryAddress(info);
            } else {
                this.hostPort = portAllocator.allocateAndStart(
                        config.services().ecr().registryBasePort(),
                        config.services().ecr().registryMaxPort(),
                        port -> {
                            ContainerInfo info = lifecycleManager.createAndStart(
                                    registryContainerSpec(name, network, port), this::installCredential);
                            this.containerId = info.containerId();
                            rememberRegistryAddress(info);
                            return port;
                        });
            }
            attachLogStream(false);
            this.started = true;
            if (backendNetworks.exposesOnlyToItsNetwork()) {
                LOG.infov("Started ECR backing registry {0} on Docker network {1}", name, network);
            } else {
                LOG.infov("Started ECR backing registry {0} on host port {1}", name, String.valueOf(hostPort));
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to start ECR backing registry container from image "
                    + config.services().ecr().registryImage() + ": " + e.getMessage(), e);
        }
        completeStartup();
    }

    /**
     * The registry that is there under {@code name}, for this Floci to use or replace. Another Floci's holds that
     * one's images and takes only its credential, so it is left as it is and fails the start.
     */
    private Optional<Container> survivor(String name) {
        Optional<Container> found = lifecycleManager.findByName(name);
        if (found.isPresent() && ContainerStorageHelper.namesAnotherFloci(config, ownerLabels(found.get()))) {
            throw new IllegalStateException("Container " + name + " is the ECR registry of another Floci and is kept."
                    + " Set floci.docker.resource-namespace so this Floci has a registry of its own, or remove the"
                    + " container and its volume if that Floci is not used any more");
        }
        return found;
    }

    /**
     * The labels that tell whose a registry is: its own, or, for one from before the registry had an owner label, those
     * of its data volume, which had one earlier. None for such a registry on a bind mount, on a volume that is gone, or
     * on the volume that is given to this Floci, whoever made that.
     */
    private Map<String, String> ownerLabels(Container registry) {
        Map<String, String> labels = registry.getLabels();
        if (labels != null && ContainerStorageHelper.labelValue(labels, ContainerStorageHelper.OWNER_LABEL) != null) {
            return labels;
        }
        if (registry.getMounts() == null) {
            return Map.of();
        }
        String given = config.services().ecr().registryVolume().orElse(null);
        for (ContainerMount mount : registry.getMounts()) {
            if (DATA_DIRECTORY.equals(mount.getDestination()) && mount.getName() != null
                    && !mount.getName().equals(given)) {
                try {
                    return lifecycleManager.getDockerClient().inspectVolumeCmd(mount.getName()).exec().getLabels();
                } catch (NotFoundException gone) {
                    LOG.debugv("The volume {0} of the ECR backing registry is gone", mount.getName());
                }
            }
        }
        return Map.of();
    }

    private void completeStartup() {
        awaitRegistryReady();
        runReconcileOnce();
        this.ready = true;
    }

    private ContainerSpec registryContainerSpec(String name, String network, int port) {
        List<String> env = new ArrayList<>(List.of(
                "REGISTRY_STORAGE_DELETE_ENABLED=true",
                "REGISTRY_HTTP_ADDR=0.0.0.0:" + CONTAINER_INTERNAL_PORT,
                "REGISTRY_HTTP_RELATIVEURLS=true",
                // Set only together with the file, which is copied in before the registry starts: given the path of
                // a file that is missing, registry:2 makes a user of its own and logs its password.
                "REGISTRY_AUTH=htpasswd",
                "REGISTRY_AUTH_HTPASSWD_REALM=floci-ecr-backing-registry",
                "REGISTRY_AUTH_HTPASSWD_PATH=" + HTPASSWD_DIRECTORY + "/" + HTPASSWD_FILE
        ));
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.ownedIdentityLabels(config,
                SERVICE, null, regionResolver.getAccountId(), regionResolver.getDefaultRegion()));
        labels.putAll(BackendNetworks.memberLabels(SERVICE));
        ContainerBuilder.Builder specBuilder = containerBuilder.newContainer(config.services().ecr().registryImage())
                .withName(name)
                .withEnv(env)
                // The registry binary as PID 1 never reaps the commands execInRegistry leaves to it.
                .withInit()
                .withNetworkMode(network)
                .withLogRotation()
                .withPushedLogs()
                .withLabels(labels);
        // Floci running natively reaches it on the host's loopback; in a container, on its network.
        if (backendNetworks.exposesOnlyToItsNetwork()) {
            specBuilder.withExposedPort(CONTAINER_INTERNAL_PORT);
        } else {
            specBuilder.withLoopbackPortBinding(CONTAINER_INTERNAL_PORT, port);
        }
        config.services().ecr().registryMemoryMb().ifPresent(specBuilder::withMemoryMb);
        config.services().ecr().registryCpuUnits().ifPresent(specBuilder::withCpuUnits);
        addPersistenceMounts(specBuilder, env);
        return specBuilder.build();
    }

    private static void requirePositiveLimit(Optional<Integer> limit, String property) {
        if (limit.isPresent() && limit.get() <= 0) {
            throw new IllegalArgumentException("floci.services.ecr." + property + " must be positive");
        }
    }

    /**
     * Whether a surviving registry already runs under the configured limits. With none configured any
     * survivor qualifies, as before limits existed; one configured limit is compared on its own.
     * Recreating keeps the data: it lives in the named volume or bind mount, never in the container.
     */
    private boolean carriesConfiguredLimits(Container survivor, Optional<Integer> memoryMb,
                                            Optional<Integer> cpuUnits) {
        if (memoryMb.isEmpty() && cpuUnits.isEmpty()) {
            return true;
        }
        HostConfig hostConfig = lifecycleManager.getDockerClient()
                .inspectContainerCmd(survivor.getId()).exec().getHostConfig();
        if (hostConfig == null) {
            return false;
        }
        if (memoryMb.isPresent() && !Long.valueOf(memoryMb.get() * 1024L * 1024L).equals(hostConfig.getMemory())) {
            return false;
        }
        if (cpuUnits.isEmpty()) {
            return true;
        }
        long requested = cpuUnits.get() * NANO_CPUS_PER_CPU / 1024L;
        Long survivorNanoCpus = hostConfig.getNanoCPUs();
        Optional<Long> created = lifecycleManager.createdNanoCpus(requested);
        if (created.isEmpty()) {
            // The daemon's CPU count is unknown for now: only a survivor that is unbounded or above the configured
            // quota provably differs; one at or below it may be the clamped quota, so it is kept.
            LOG.debugv("Docker daemon CPU count unavailable; comparing the ECR registry CPU quota without the clamp");
            return survivorNanoCpus != null && survivorNanoCpus > 0 && survivorNanoCpus <= requested;
        }
        return created.get().equals(survivorNanoCpus);
    }

    /** Whether a surviving registry has its data in the volume that is given to it now. With none given any survivor does. */
    private boolean mountsGivenVolume(Container survivor) {
        Optional<String> given = config.services().ecr().registryVolume();
        return given.isEmpty() || survivor.getMounts() != null && survivor.getMounts().stream()
                .anyMatch(mount -> DATA_DIRECTORY.equals(mount.getDestination()) && given.get().equals(mount.getName()));
    }

    private String registryContainerName() {
        return ContainerStorageHelper.dockerName(config, config.services().ecr().registryContainerName());
    }

    /** The name a pre-migration version gave this container; only for finding a survivor. */
    private String legacyRegistryContainerName() {
        return ContainerStorageHelper.legacyDockerName(config, config.services().ecr().registryContainerName());
    }

    /**
     * The registry's data volume. It is a singleton with no persisted-name record, so probe: one
     * created before the {@code floci-aws-} migration keeps its legacy name, and every image
     * pushed into it, forever. Only when no legacy volume exists is the current name used.
     */
    private String registryVolumeName() {
        String legacyName = ContainerStorageHelper.legacyDockerName(config, NAMED_VOLUME);
        if (lifecycleManager.volumeExists(legacyName)) {
            return legacyName;
        }
        return ContainerStorageHelper.dockerName(config, NAMED_VOLUME);
    }

    private void addPersistenceMounts(ContainerBuilder.Builder specBuilder, List<String> env) {
        Optional<String> given = config.services().ecr().registryVolume();
        if (given.isPresent()) {
            specBuilder.withNamedVolume(given.get(), DATA_DIRECTORY);
            return;
        }
        if (ContainerStorageHelper.isNamedVolumeMode(config)) {
            String volumeName = registryVolumeName();
            boolean absent = lifecycleManager.tryVolumePresent(volumeName).filter(present -> !present).isPresent();
            lifecycleManager.ensureOwnedVolume(volumeName, Map.of());
            if (absent) {
                volumeMade = volumeName;
            }
            specBuilder.withNamedVolume(volumeName, DATA_DIRECTORY);
            return;
        }

        // Legacy host-path mode: host-persistent-path is an absolute path
        boolean inContainer = containerDetector.isRunningInContainer();
        String dataPath = Paths.get(config.services().ecr().dataPath(), "registry")
                .toAbsolutePath().normalize().toString();
        String persistentPath = Paths.get(config.storage().persistentPath())
                .toAbsolutePath().normalize().toString();
        String hostDataPath = dataPath.replace(persistentPath, config.storage().hostPersistentPath());
        if (!inContainer) {
            ensureDataDir();
        }
        specBuilder.withBind(hostDataPath, DATA_DIRECTORY);
    }

    // An adopted container carries history from before this process; only its new lines are wanted.
    private void attachLogStream(boolean adopted) {
        closeLogStream();
        String shortId = containerId.length() >= 8 ? containerId.substring(0, 8) : containerId;
        String logGroup = "/aws/ecr/registry";
        String logStreamName = logStreamer.generateLogStreamName(shortId);
        String region = regionResolver.getDefaultRegion();

        this.logStream = adopted
                ? logStreamer.attachPolledFromNow(containerId, logGroup, logStreamName, region, "ecr:registry")
                : logStreamer.attachPolled(containerId, logGroup, logStreamName, region, "ecr:registry");
    }

    private void closeLogStream() {
        Closeable previous = logStream;
        logStream = null;
        if (previous == null) {
            return;
        }
        try {
            previous.close();
        } catch (Exception e) {
            LOG.debugv("Could not close the previous ECR registry log stream: {0}", e.getMessage());
        }
    }

    /** The network {@code floci.services.ecr.docker-network} names, or else the opted-in docker network. */
    private Optional<String> configuredNetwork() {
        return backendNetworks.pinnedNetwork(config.services().ecr().dockerNetwork().map(String::strip));
    }

    /** The name of the network the registry joins, made or not. */
    private String registryNetworkName() {
        return configuredNetwork().orElseGet(() -> backendNetworks.networkName(SERVICE));
    }

    /**
     * The network the registry joins: ECR's backend network, made if missing and joined by Floci's own container when
     * Floci runs in one, or the network {@code floci.services.ecr.docker-network} names.
     */
    private String registryNetwork() {
        Optional<String> configured = configuredNetwork();
        if (configured.isPresent() && !warnedSharedNetwork) {
            warnedSharedNetwork = true;
            LOG.warnv("The pinned Docker network (floci.services.ecr.docker-network, or floci.docker.network with "
                    + "floci.docker.backends-on-docker-network) puts the ECR backing registry on Docker network {0}, "
                    + "beside every other container there, which can reach it past ECR''s own checks", configured.get());
        }
        return backendNetworks.network(SERVICE, configured);
    }

    private void runReconcileOnce() {
        if (reconciled || reconcileHook == null) {
            return;
        }
        try {
            // The strict read: a catalog the registry failed to give is not an empty one, and taking
            // it as one would leave the repositories it holds without metadata.
            // What a given volume holds are the repositories of other Flocis until this one creates them.
            List<String> repos = config.services().ecr().registryVolume().isPresent()
                    ? List.of() : httpClient().catalogStrict();
            reconcileHook.accept(repos);
            reconciled = true;
        } catch (Exception e) {
            LOG.warnv("ECR reconcile-on-startup failed: {0}", e.getMessage());
        }
    }

    private void awaitRegistryReady() {
        RegistryHttpClient registry = httpClient();
        long deadline = System.nanoTime() + REGISTRY_STARTUP_TIMEOUT.toNanos();
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("Interrupted while waiting for the ECR backing registry");
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new IllegalStateException("ECR backing registry did not become ready within "
                        + REGISTRY_STARTUP_TIMEOUT.toSeconds() + " seconds");
            }
            // Ready once it takes Floci's credential and refuses a request without it; one that answers without it
            // ends the wait at once and is not used.
            if (registry.ready(Duration.ofNanos(Math.min(remaining, TimeUnit.SECONDS.toNanos(1))))) {
                return;
            }
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(TimeUnit.MILLISECONDS.toNanos(200),
                        Math.max(0, deadline - System.nanoTime())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for the ECR backing registry", e);
            }
        }
    }

    /** Value object returned by {@link #runGarbageCollect}. */
    public record GcResult(String output, long durationMs) {}

    /**
     * Runs {@code registry garbage-collect} inside the running registry container
     * to reclaim disk space after image deletions. Synchronized to prevent concurrent
     * ECR operations during the GC window.
     *
     * @param timeoutSeconds max time to wait for the exec to complete
     * @return captured stdout+stderr output from the GC run
     * @throws IllegalStateException if the registry is not started
     * @throws RuntimeException if the exec fails, exits non-zero, or times out
     */
    public GcResult runGarbageCollect(int timeoutSeconds) {
        if (!started || containerId == null) {
            throw new IllegalStateException("ECR registry is not started");
        }
        if (garbageCollecting) {
            throw new IllegalStateException("ECR garbage collection is already in progress");
        }

        // Bug #6150: Atomically close write admission and drain admitted writes before starting GC
        synchronized (writeAdmissionLock) {
            if (garbageCollecting) {
                throw new IllegalStateException("ECR garbage collection is already in progress");
            }
            garbageCollecting = true;
            long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(timeoutSeconds);
            while (admittedWrites > 0) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    garbageCollecting = false;
                    writeAdmissionLock.notifyAll();
                    throw new RuntimeException("garbage-collect timed out waiting for admitted writes to drain");
                }
                try {
                    writeAdmissionLock.wait(remaining);
                } catch (InterruptedException e) {
                    garbageCollecting = false;
                    writeAdmissionLock.notifyAll();
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("garbage-collect interrupted while waiting for admitted writes to drain", e);
                }
            }
        }

        // Bug #6150: Mutual exclusion with EcrService manifest delete/restore, pruneStorage, and
        // deleteRepositoryStorage. Acquire the manager monitor ('this') only after admitted writes drain
        // to prevent deadlock if an in-flight write requires ensureStartedSynchronized().
        synchronized (this) {
            if (!started || containerId == null) {
                reopenWriteAdmission();
                throw new IllegalStateException("ECR registry is not started");
            }
            boolean execStarted = false;
            boolean execTerminated = false;
            String execId = null;
            try {
                long startMs = System.currentTimeMillis();
                StringBuilder output = new StringBuilder();

                DockerClient dockerClient = lifecycleManager.getDockerClient();

                ExecCreateCmdResponse exec = dockerClient
                        .execCreateCmd(containerId)
                        .withCmd("timeout", "-k", String.valueOf(GC_KILL_GRACE_SECONDS),
                                String.valueOf(timeoutSeconds), "registry", "garbage-collect",
                                "/etc/docker/registry/config.yml")
                        .withAttachStdout(true)
                        .withAttachStderr(true)
                        .exec();

                execId = exec.getId();
                activeGcExecId = execId;
                final String finalExecId = execId;

                try {
                    ResultCallback.Adapter<Frame> asyncCallback = lifecycleManager.getStreamingDockerClient()
                            .execStartCmd(finalExecId)
                            .exec(new ResultCallback.Adapter<Frame>() {
                                @Override
                                public void onNext(Frame frame) {
                                    output.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                                }

                                @Override
                                public void onComplete() {
                                    super.onComplete();
                                    confirmExecTerminated(finalExecId);
                                }

                                @Override
                                public void onError(Throwable throwable) {
                                    super.onError(throwable);
                                    confirmExecTerminated(finalExecId);
                                }
                            });
                    execStarted = true;
                    boolean completed = asyncCallback
                            .awaitCompletion(timeoutSeconds + GC_KILL_GRACE_SECONDS + 1, TimeUnit.SECONDS);

                    if (!completed) {
                        execTerminated = awaitTermination(dockerClient, finalExecId, 3);
                        throw new RuntimeException("garbage-collect timed out after " + timeoutSeconds + "s");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    execTerminated = awaitTermination(dockerClient, finalExecId, 3);
                    throw new RuntimeException("garbage-collect interrupted", e);
                } catch (Throwable t) {
                    if (!execStarted) {
                        reopenWriteAdmission();
                    }
                    throw t;
                }

                InspectExecResponse inspect;
                try {
                    inspect = dockerClient.inspectExecCmd(finalExecId).exec();
                } catch (Throwable t) {
                    execTerminated = true;
                    reopenWriteAdmission();
                    throw new RuntimeException("failed to inspect garbage-collect exec " + finalExecId, t);
                }
                long durationMs = System.currentTimeMillis() - startMs;
                Long exitCode = inspect != null ? inspect.getExitCodeLong() : null;

                if (exitCode != null) {
                    execTerminated = true;
                }
                if (exitCode == null) {
                    throw new RuntimeException("garbage-collect did not exit (still running after await)");
                }
                if (exitCode != 0) {
                    LOG.warnv("ECR GC exited with code {0}: {1}", exitCode, output);
                    throw new RuntimeException("garbage-collect exited with code " + exitCode + ": " + output);
                }

                LOG.infov("ECR GC completed in {0}ms", durationMs);
                return new GcResult(output.toString(), durationMs);
            } finally {
                if (!execStarted || execTerminated) {
                    reopenWriteAdmission();
                } else {
                    LOG.errorv("ECR GC exec {0} did not confirm termination; write admission remains closed for storage safety", execId);
                }
            }
        }
    }

    /**
     * The registry's client where {@code floci.services.ecr.accept-local-images} is on. It also stores the manifest of
     * an image that the Docker daemon has and whose layers the repository lacks. The registry looks for them only as it
     * takes a manifest, so this one is put where the registry keeps manifests. The repository has the layers that it had
     * before: a daemon with the image asks for no more than the manifest, and any other cannot pull it.
     */
    private class LocalImagesClient extends RegistryHttpClient {

        private LocalImagesClient(String baseUrl) {
            super(baseUrl, registryAuthorization);
        }

        @Override
        public String putManifest(String name, String reference, String mediaType, String body)
                throws IOException, InterruptedException {
            try {
                return super.putManifest(name, reference, mediaType, body);
            } catch (RegistryErrorException refused) {
                if (!"MANIFEST_BLOB_UNKNOWN".equals(refused.code()) || !namesLocalImage(body)) {
                    throw refused;
                }
            }
            byte[] manifest = body.getBytes(StandardCharsets.UTF_8);
            String digest = "sha256:" + Digests.sha256Hex(manifest);
            // Garbage collection holds this monitor too. It would delete the content before a link leads to it.
            synchronized (EcrRegistryManager.this) {
                finishUpload(patchUpload(startUpload(name), manifest, 0), digest);
                execInRegistry(containerId, "manifest of a local image", "sh", "-c", LINK_MANIFEST, "floci-link-manifest",
                        repositoryStoragePath(name) + "/_manifests", digest, reference.equals(digest) ? "" : reference);
            }
            return digest;
        }
    }

    /** Whether the Docker daemon has the image of {@code manifest}: its ID is the digest of its configuration. */
    private boolean namesLocalImage(String manifest) {
        String configuration = JsonNodes.asText(
                JacksonConfig.jsonMapper().readTree(manifest).path("config").path("digest"), "");
        return SHA256_DIGEST.matcher(configuration).matches() && isPresentOnDaemon(configuration);
    }

    /** Removes repository manifest storage without removing descendant repository directories. */
    public synchronized void deleteRepositoryStorage(String accountId, String region, String repositoryName) {
        deleteRepositoryStorageByInternalName(internalRepoName(accountId, region, repositoryName));
    }

    /**
     * Removes repository manifest storage for an already-resolved internal
     * repository name. Used when the caller resolved a bare name (hostname-style
     * pushes) that {@code internalRepoName} alone never addresses (issue #2444).
     */
    public synchronized void deleteRepositoryStorageByInternalName(String internalRepoName) {
        ensureStarted();
        if (!started || containerId == null) {
            throw new IllegalStateException("ECR registry is not started");
        }
        String path = repositoryStoragePath(internalRepoName);
        execInRegistry(containerId, "repository deletion", "rm", "-rf",
                path + "/_layers", path + "/_manifests", path + "/_uploads");
    }

    /**
     * The digests of every manifest the registry holds for one repository, untagged ones included, read from the
     * revision links of its storage, since the distribution API lists tags only. A deleted manifest's link is gone,
     * and a repository the registry never stored holds none.
     */
    public Set<String> heldManifestDigests(String internalRepoName) {
        String id = containerId;
        if (!started || id == null) {
            throw new IllegalStateException("ECR registry is not started");
        }
        String revisions = repositoryStoragePath(internalRepoName) + "/_manifests/revisions/sha256";
        String output = execInRegistry(id, "manifest listing", "sh", "-c",
                "[ -d '" + revisions + "' ] || exit 0; find '" + revisions + "' -mindepth 2 -maxdepth 2 -name link");
        Set<String> digests = new LinkedHashSet<>();
        for (String line : output.split("\n")) {
            Matcher revision = REVISION_LINK.matcher(line.trim());
            if (revision.matches()) {
                digests.add("sha256:" + revision.group(1));
            }
        }
        return digests;
    }

    /**
     * Runs {@code command} in the registry container under a bounded {@code timeout}, returning its output; one that
     * times out, is interrupted or exits non-zero fails as {@code what}.
     */
    private String execInRegistry(String container, String what, String... command) {
        List<String> bounded = new ArrayList<>(List.of("timeout", "-k",
                String.valueOf(REPOSITORY_DELETION_KILL_GRACE_SECONDS),
                String.valueOf(REPOSITORY_DELETION_TIMEOUT_SECONDS)));
        bounded.addAll(List.of(command));
        StringBuilder output = new StringBuilder();
        DockerClient dockerClient = lifecycleManager.getDockerClient();
        ExecCreateCmdResponse exec = dockerClient
                .execCreateCmd(container)
                .withCmd(bounded.toArray(String[]::new))
                .withAttachStdout(true)
                .withAttachStderr(true)
                .exec();
        try {
            boolean completed = dockerClient.execStartCmd(exec.getId())
                    .exec(new ResultCallback.Adapter<Frame>() {
                        @Override
                        public void onNext(Frame frame) {
                            output.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                        }
                    })
                    .awaitCompletion(REPOSITORY_DELETION_TIMEOUT_SECONDS
                            + REPOSITORY_DELETION_KILL_GRACE_SECONDS + 1, TimeUnit.SECONDS);
            if (!completed) {
                throw new RuntimeException(what + " timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(what + " interrupted", e);
        }
        Long exitCode = dockerClient.inspectExecCmd(exec.getId()).exec().getExitCodeLong();
        if (exitCode == null || exitCode != 0) {
            throw new RuntimeException(what + " failed: " + output);
        }
        return output.toString();
    }

    @Override
    public String shutdownHookName() {
        return "ECR registry";
    }

    @Override
    public int shutdownOrder() {
        return ShutdownOrder.SHARED_CONTAINERS + 10;
    }

    @Override
    public void onShutdown() {
        shutdown();
    }

    /** Stops the container if {@code keepRunningOnShutdown=false}. Called from EmulatorLifecycle hooks. */
    public synchronized void shutdown() {
        if (config.services().ecr().keepRunningOnShutdown()) {
            if (started && containerId != null) {
                LOG.infov("Leaving ECR backing registry container {0} running for next start-up", containerId);
            }
            return;
        }
        boolean unshared = shouldPruneStorage() && takesThisRunsCredential();
        stopRegistry();
        removeStorageIfConfigured(unshared);
    }

    /** Removes the shared registry storage after the final ECR repository is deleted. */
    public synchronized void pruneStorage() {
        if (!shouldPruneStorage()) {
            return;
        }
        boolean unshared = takesThisRunsCredential();
        stopRegistry();
        removeStorageIfConfigured(unshared);
    }

    /** Whether the registry runs and takes this run's credential, which another Floci that uses it replaces. */
    private boolean takesThisRunsCredential() {
        if (containerId == null) {
            return false;
        }
        try {
            return httpClient().ready();
        } catch (IllegalStateException e) {
            LOG.debugv("The ECR registry is not used by this Floci alone: {0}", e.getMessage());
            return false;
        }
    }

    private void stopRegistry() {
        if (containerId == null) {
            return;
        }
        lifecycleManager.stopAndRemove(containerId, logStream);
        portAllocator.release(hostPort);
        containerId = null;
        registryAddress = null;
        logStream = null;
        started = false;
        ready = false;
        reconciled = false;
        reconcileRetryFailedAt = 0;
        reopenWriteAdmission();
        hostPort = config.services().ecr().registryBasePort();
    }

    private void removeStorageIfConfigured(boolean unshared) {
        if (!shouldPruneStorage() || !ContainerStorageHelper.isNamedVolumeMode(config)
                || config.services().ecr().registryVolume().isPresent()) {
            return;
        }
        String volume = registryVolumeName();
        // Every Floci on this port uses the volume of this name: the images of one that keeps its state are there.
        Optional<Map<String, String>> labels = lifecycleManager.tryVolumeLabels(volume);
        if (labels.isEmpty() || FlociOwnership.keptByAnotherState(config, labels.get())) {
            return;
        }
        if (!unshared || !volume.equals(volumeMade)
                && !labels.get().containsKey(ContainerStorageHelper.STATE_LABEL)) {
            LOG.warnv("Floci leaves the Docker volume {0} of the ECR registry: another Floci can have images in it. If"
                    + " nobody needs them, remove it with docker volume rm {0}.", volume);
            return;
        }
        ContainerStorageHelper.removeOwnedNamedVolume(config, lifecycleManager, volume);
        volumeMade = null;
    }

    private boolean shouldPruneStorage() {
        return "memory".equals(config.storage().mode()) || config.storage().pruneVolumesOnDelete();
    }

    private static String repositoryStoragePath(String repository) {
        for (String segment : repository.split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("Invalid registry repository path");
            }
        }
        return REPOSITORIES_PATH + repository;
    }

    private void adoptExisting(Container existing, String network) {
        this.containerId = existing.getId();
        try {
            ContainerInfo info = lifecycleManager.adopt(containerId, List.of(CONTAINER_INTERNAL_PORT),
                    Optional.of(network));
            rememberRegistryAddress(info);
            // The control plane reaches the backing registry through this published loopback
            // binding when Floci runs on the host. In Docker, httpClient() uses the in-network address.
            OptionalInt published = info.publishedHostPort(CONTAINER_INTERNAL_PORT);
            if (published.isPresent()) {
                this.hostPort = published.getAsInt();
            } else if (!backendNetworks.exposesOnlyToItsNetwork()) {
                LOG.warnv("Adopted ECR registry container {0} has no published binding for port {1}; keeping configured port {2}",
                        containerId, String.valueOf(CONTAINER_INTERNAL_PORT), String.valueOf(hostPort));
            }
            attachLogStream(true);
            this.started = true;
            LOG.infov("Adopted existing ECR registry container {0} on host port {1}",
                    containerId, String.valueOf(hostPort));
        } catch (Exception e) {
            closeLogStream();
            LOG.warnv("Failed to adopt existing ECR registry container: {0}", e.getMessage());
            this.started = false;
            this.ready = false;
            throw new RuntimeException("Failed to adopt existing ECR registry container: " + e.getMessage(), e);
        }
    }

    private void rememberRegistryAddress(ContainerInfo info) {
        EndpointInfo endpoint = info.getEndpoint(CONTAINER_INTERNAL_PORT);
        this.registryAddress = endpoint != null ? endpoint.toString() : null;
    }

    /**
     * Copies this process's htpasswd entry into the registry container {@code containerId}, before it starts, with the
     * directory it goes in: the archive is unpacked at the root, which every image has.
     */
    private void installCredential(String containerId) {
        RetryingTarCopier.copyArchive(lifecycleManager.getDockerClient(), containerId, "/", HTPASSWD_FILE,
                htpasswdArchive());
    }

    /** A tar of {@code auth/}, with only the htpasswd entry in it: the hash, which is no secret, readable to all. */
    private byte[] htpasswdArchive() {
        String directory = HTPASSWD_DIRECTORY.substring(1);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(bytes)) {
            TarArchiveEntry folder = new TarArchiveEntry(directory + "/");
            folder.setMode(040755);
            tar.putArchiveEntry(folder);
            tar.closeArchiveEntry();
            TarArchiveEntry file = new TarArchiveEntry(directory + "/" + HTPASSWD_FILE);
            file.setMode(0100444);
            file.setSize(htpasswd.length);
            tar.putArchiveEntry(file);
            tar.write(htpasswd);
            tar.closeArchiveEntry();
        } catch (IOException e) {
            throw new IllegalStateException("Could not build the ECR registry's htpasswd archive", e);
        }
        return bytes.toByteArray();
    }

    /**
     * Gives a surviving registry this process's credential: the one it was started with went with the process that
     * minted it. It is stopped, given the new entry and then started again by the adoption, which reads it as it
     * starts; one that cannot be given it is never adopted, so no request reaches a registry Floci cannot
     * authenticate to.
     */
    private void renewCredential(String containerId) {
        if (!lifecycleManager.stop(containerId, REPOSITORY_DELETION_TIMEOUT_SECONDS)) {
            throw new IllegalStateException("Could not stop ECR backing registry " + containerId
                    + " to give it this process's credential");
        }
        installCredential(containerId);
    }

    /** Whether a surviving registry authenticates as this process sets it up: htpasswd, from the file Floci copies. */
    private boolean authenticates(Container container) {
        InspectContainerResponse inspected = lifecycleManager.getDockerClient()
                .inspectContainerCmd(container.getId()).exec();
        String[] env = inspected.getConfig() == null ? null : inspected.getConfig().getEnv();
        if (env == null) {
            return false;
        }
        List<String> settings = List.of(env);
        return settings.contains("REGISTRY_AUTH=htpasswd")
                && settings.contains("REGISTRY_AUTH_HTPASSWD_PATH=" + HTPASSWD_DIRECTORY + "/" + HTPASSWD_FILE);
    }

    private boolean runsInit(Container container) {
        HostConfig hostConfig = lifecycleManager.getDockerClient()
                .inspectContainerCmd(container.getId()).exec().getHostConfig();
        return hostConfig != null && Boolean.TRUE.equals(hostConfig.getInit());
    }

    /**
     * Whether a surviving registry's port is set up as this mode sets it: published on the host's loopback only when
     * Floci runs natively, and published nowhere when Floci runs in a container and reaches it on its network.
     */
    private boolean hasThisModesPorts(Container container) {
        return backendNetworks.exposesOnlyToItsNetwork() ? !publishesItsPort(container) : hasLoopbackBinding(container);
    }

    private static boolean publishesItsPort(Container container) {
        ContainerPort[] ports = container.getPorts();
        if (ports == null) {
            return false;
        }
        for (ContainerPort port : ports) {
            if (port.getPrivatePort() != null && port.getPrivatePort() == CONTAINER_INTERNAL_PORT
                    && port.getPublicPort() != null) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasLoopbackBinding(Container container) {
        ContainerPort[] ports = container.getPorts();
        if (ports == null) {
            return false;
        }
        boolean found = false;
        for (ContainerPort port : ports) {
            if (port.getPrivatePort() != null && port.getPrivatePort() == CONTAINER_INTERNAL_PORT) {
                if (port.getPublicPort() == null || !"127.0.0.1".equals(port.getIp())) {
                    return false;
                }
                found = true;
            }
        }
        return found;
    }

    private void ensureDataDir() {
        try {
            Path dir = Paths.get(config.services().ecr().dataPath(), "registry");
            Files.createDirectories(dir);
        } catch (IOException e) {
            LOG.warnv("Could not create ECR data directory: {0}", e.getMessage());
        }
    }

    // Bug #6150: Accessor for active garbage collection status
    public boolean isGarbageCollecting() {
        return garbageCollecting;
    }

    public boolean tryAcquireWriteAdmission() {
        synchronized (writeAdmissionLock) {
            if (garbageCollecting) {
                return false;
            }
            admittedWrites++;
            return true;
        }
    }

    public void releaseWriteAdmission() {
        synchronized (writeAdmissionLock) {
            if (admittedWrites > 0) {
                admittedWrites--;
                if (admittedWrites == 0) {
                    writeAdmissionLock.notifyAll();
                }
            }
        }
    }

    boolean awaitTermination(DockerClient dockerClient, String execId, int maxSeconds) {
        long deadline = clock.millis() + TimeUnit.SECONDS.toMillis(maxSeconds);
        while (clock.millis() < deadline) {
            try {
                InspectExecResponse inspect = dockerClient.inspectExecCmd(execId).exec();
                if (inspect != null && inspect.getExitCodeLong() != null) {
                    return true;
                }
            } catch (Exception ignored) {
            }
            try {
                // Bug #6150: Pause on every pass even if inspect throws to avoid tight spin loop
                sleeper.sleep(200);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    void confirmExecTerminated(String execId) {
        try {
            DockerClient dockerClient = lifecycleManager.getDockerClient();
            InspectExecResponse inspect = dockerClient.inspectExecCmd(execId).exec();
            if (inspect != null && inspect.getExitCodeLong() != null) {
                synchronized (writeAdmissionLock) {
                    if (execId.equals(activeGcExecId)) {
                        reopenWriteAdmission();
                    }
                }
            }
        } catch (Exception e) {
            LOG.debugv("Failed to inspect exec {0} on completion: {1}", execId, e.getMessage());
        }
    }

    private void reopenWriteAdmission() {
        synchronized (writeAdmissionLock) {
            garbageCollecting = false;
            activeGcExecId = null;
            writeAdmissionLock.notifyAll();
        }
    }

    public boolean isStarted() {
        return ready;
    }
}
