package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Keeps the guest image stopped while Floci prepares its link-local metadata route. */
final class Ec2MetadataNamespace {
    static final String HELPER_LABEL = "io.floci.ec2.metadata-helper";
    static final String DEFAULT_IMAGE = "floci/network-helper:local";

    private final DockerClient dockerClient;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;

    Ec2MetadataNamespace(DockerClient dockerClient, ContainerBuilder containerBuilder,
                         ContainerLifecycleManager lifecycleManager, EmulatorConfig config) {
        this.dockerClient = dockerClient;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
    }

    String create(String instanceId, String accountId, String region, int sshHostPort) {
        return create(instanceId, accountId, region, sshHostPort, false);
    }

    /**
     * With {@code ipv6}, the namespace starts with IPv6 enabled, so interfaces connected later carry it too. An
     * {@code sshHostPort} of 0 or less publishes no host port for SSH.
     */
    String create(String instanceId, String accountId, String region, int sshHostPort, boolean ipv6) {
        return create(instanceId, accountId, region, sshHostPort, ipv6, null, null, null, null);
    }

    /**
     * As above, created on {@code network}, when given, at {@code address} when given, with {@code resolver} as its
     * DNS server when given: an instance's own VPC network at its leased address, which it is then on alone from the
     * start, or the EC2 control network, at the address Docker picks, with its gateway as resolver. Otherwise on the
     * network Floci's containers share, with Floci's resolver there. {@code hostName}, when given, is the host name of
     * the helper and of the guest that joins it.
     */
    String create(String instanceId, String accountId, String region, int sshHostPort, boolean ipv6,
                  String network, String address, String resolver, String hostName) {
        String image = config.services().ec2().metadataHelperImage();
        LocallyBuiltHelperImage.ensureBuilt(dockerClient, containerBuilder, image, DEFAULT_IMAGE,
                "/docker/network-helper.Dockerfile");
        ContainerBuilder.Builder builder = containerBuilder.newContainer(image);
        if (ipv6) {
            builder.withNetworkSysctl("net.ipv6.conf.all.disable_ipv6", "0")
                    .withNetworkSysctl("net.ipv6.conf.default.disable_ipv6", "0");
        }
        builder.withName(ContainerStorageHelper.resourceName(config, "ec2-imds", null, instanceId));
        if (network != null) {
            builder.withDockerNetwork(Optional.of(network)).withDnsServer(resolver);
            if (address != null) {
                builder.withEndpointIpv4Address(address);
            }
        } else {
            builder.withDockerNetwork(Optional.empty());
        }
        builder.withDnsName(hostName)
                .withEmbeddedDns()
                .withHostDockerInternalOnLinux()
                .withEntrypoint(List.of("sh", "-c"))
                .withCmd(List.of("exec sleep 2147483647"))
                .withCapAdd("NET_ADMIN");
        if (sshHostPort > 0) {
            builder.withPortBinding(22, sshHostPort, sshHostBindAddress());
        }
        ContainerSpec spec = builder
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("ec2", instanceId, accountId, region))
                .withLabels(Map.of(HELPER_LABEL, "true",
                        ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                .build();
        return lifecycleManager.createAndStart(spec).containerId();
    }

    String sshHostBindAddress() {
        String address = config.services().ec2().sshHostBindAddress();
        return address == null || address.isBlank() ? "127.0.0.1" : address;
    }
}
