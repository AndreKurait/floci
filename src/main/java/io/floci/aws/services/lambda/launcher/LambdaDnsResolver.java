package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.netty.util.NetUtil;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** Prepares DNS before runtime initialization on Docker bridges without external forwarding. */
final class LambdaDnsResolver {

    private static final Logger LOG = Logger.getLogger(LambdaDnsResolver.class);
    private static final String RESOLV_CONF = "/etc/resolv.conf";
    private static final String DOCKER_DNS = "127.0.0.11";
    private static final Set<String> SPECIAL_NETWORKS = Set.of("bridge", "default", "host", "none");
    private final ContainerBuilder containers;
    private final ContainerLifecycleManager lifecycle;
    private final EmulatorConfig config;
    private final Map<String, Cleanup> pendingCleanup = new ConcurrentHashMap<>();

    LambdaDnsResolver(ContainerBuilder containers, ContainerLifecycleManager lifecycle, EmulatorConfig config) {
        this.containers = containers;
        this.lifecycle = lifecycle;
        this.config = config;
    }

    String prepare(ContainerBuilder.Builder workload, String platform) {
        return prepare(workload, platform,
                helper -> platform == null ? lifecycle.create(helper) : lifecycle.create(helper, platform));
    }

    /**
     * Prepares the resolver with {@code create} making the helper container. The helper runs the workload's own
     * image, so a launcher whose image needs an authorized registry pull passes the same creation path it uses for
     * the workload; a helper created without that authorization cannot pull a private ECR image.
     */
    String prepare(ContainerBuilder.Builder workload, String platform, Function<ContainerSpec, String> create) {
        ContainerSpec spec = workload.build();
        if (!requiresResolver(spec, lifecycle)) {
            return null;
        }
        byte[] content = resolverContent(spec);
        String suffix = UUID.randomUUID().toString();
        String volume = ContainerStorageHelper.dockerName(config, "lambda-dns-" + suffix);
        String directory = "/floci-dns-" + suffix;
        Map<String, String> labels = new LinkedHashMap<>(spec.labels());
        labels.putAll(FlociOwnership.labels(config));
        String helperId = null;
        try {
            lifecycle.ensureVolume(volume, labels);
            ContainerSpec helper = containers.newContainer(spec.image())
                    .withName(volume + "-init")
                    .withEntrypoint(List.of("/floci-resolver-not-executed"))
                    .withCmd(List.of())
                    .withEnv(List.of())
                    .withNetworkMode("none")
                    .withLabels(labels)
                    .withNamedVolume(volume, directory, false)
                    .build();
            helperId = create.apply(helper);
            RetryingTarCopier.copyBytes(lifecycle.getDockerClient(), helperId, directory,
                    "resolv.conf", content, 0444);
            String mountpoint = lifecycle.getDockerClient().inspectVolumeCmd(volume).exec().getMountpoint();
            if (mountpoint == null || !mountpoint.startsWith("/") || mountpoint.contains("\n")) {
                throw new IllegalStateException("Docker did not return an absolute resolver volume mountpoint");
            }
            lifecycle.removeIfExistsStrict(helperId, true);
            helperId = null;
            // The named mount keeps Docker's in-use protection; the file bind survives runtime restarts.
            workload.withNamedVolume(volume, directory, true)
                    .withReadOnlyBind(mountpoint + "/resolv.conf", RESOLV_CONF);
            return volume;
        } catch (RuntimeException failure) {
            try {
                remove(volume, helperId);
            } catch (RuntimeException cleanupFailure) {
                if (cleanupFailure != failure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
    }

    void remove(String volume, String containerId) {
        Cleanup cleanup = pendingCleanup.computeIfAbsent(volume, ignored -> new Cleanup(volume, containerId));
        cleanup(cleanup);
    }

    void retryCleanup() {
        for (Cleanup cleanup : pendingCleanup.values()) {
            try {
                cleanup(cleanup);
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "Resolver cleanup remains pending for volume {0}", cleanup.volume());
            }
        }
    }

    private void cleanup(Cleanup cleanup) {
        synchronized (cleanup) {
            if (pendingCleanup.get(cleanup.volume()) != cleanup) {
                return;
            }
            if (cleanup.containerId() != null) {
                lifecycle.removeIfExistsStrict(cleanup.containerId(), true);
            }
            // Named for a random UUID and made by this process moments ago, with its owner label: no volume of another
            // owner can hold the name, so the removal is by name.
            lifecycle.removeVolumeStrict(cleanup.volume());
            pendingCleanup.remove(cleanup.volume(), cleanup);
        }
    }

    private record Cleanup(String volume, String containerId) { }

    static boolean requiresResolver(ContainerSpec spec, ContainerLifecycleManager lifecycle) {
        String networkMode = spec.networkMode();
        if (spec.dnsServers().isEmpty() || networkMode == null || networkMode.isBlank()
                || SPECIAL_NETWORKS.contains(networkMode) || networkMode.startsWith("container:")
                || !spec.volumesFrom().isEmpty()
                || spec.binds().stream().anyMatch(bind -> coversResolver(bind.getVolume().getPath()))
                || spec.mounts().stream().anyMatch(mount -> coversResolver(mount.getTarget()))) {
            return false;
        }
        Network network = lifecycle.getDockerClient().inspectNetworkCmd().withNetworkId(networkMode).exec();
        return Boolean.TRUE.equals(network.getInternal());
    }

    private static boolean coversResolver(String target) {
        if (target == null) {
            return false;
        }
        String normalized = Path.of(target).normalize().toString();
        return normalized.equals(RESOLV_CONF) || normalized.equals("/etc") || normalized.equals("/");
    }

    static byte[] resolverContent(ContainerSpec spec) {
        StringBuilder content = new StringBuilder("nameserver " + DOCKER_DNS + "\n");
        for (String server : spec.dnsServers()) {
            if (!NetUtil.isValidIpV4Address(server) && !NetUtil.isValidIpV6Address(server)) {
                throw new IllegalArgumentException("Lambda DNS requires an IP address");
            }
            if (!DOCKER_DNS.equals(server)) {
                content.append("nameserver ").append(server).append('\n');
            }
        }
        return content.append("options ndots:0\n").toString().getBytes(StandardCharsets.UTF_8);
    }
}
