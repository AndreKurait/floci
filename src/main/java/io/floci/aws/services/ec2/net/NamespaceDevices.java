package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import tools.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The devices Docker gave a protected namespace in isolated address spaces.
 *
 * @param own those of its primary interface's VPC and of Floci's transport networks
 * @param attached every other one: only an attached interface joins the network of another VPC
 */
public record NamespaceDevices(Set<String> own, Set<String> attached) {

    /** Whether one of {@code networks}, by name, is another VPC's than {@code primaryNetwork}. */
    public static boolean holdAttached(EmulatorConfig config, Collection<String> networks, String primaryNetwork) {
        return networks.stream().anyMatch(network -> ofAnotherVpc(config, network, primaryNetwork));
    }

    /** Reads them from the namespace and from Docker; {@code primaryNetwork} is the network of the primary interface's VPC. */
    public static NamespaceDevices read(DockerClient docker, EmulatorConfig config, String helper, String primaryNetwork) {
        // The devices first, so that Docker knows the network of each one read.
        JsonNode links = NativeVpcAddressSpace.links(docker, helper);
        Map<String, ContainerNetwork> networks = docker.inspectContainerCmd(helper).exec().getNetworkSettings().getNetworks();
        // By the addresses of its own: an attached device's is the interface's, which Docker may not know.
        Set<String> addresses = networks.entrySet().stream()
                .filter(network -> !ofAnotherVpc(config, network.getKey(), primaryNetwork))
                .map(network -> network.getValue().getMacAddress())
                .filter(address -> address != null && !address.isBlank())
                .map(address -> address.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        Set<String> own = new HashSet<>();
        Set<String> attached = new HashSet<>();
        for (JsonNode link : links) {
            String device = link.path("ifname").asString();
            if (device.startsWith("eth")) {
                (addresses.contains(link.path("address").asString().toLowerCase(Locale.ROOT)) ? own : attached).add(device);
            }
        }
        return new NamespaceDevices(own, attached);
    }

    private static boolean ofAnotherVpc(EmulatorConfig config, String network, String primaryNetwork) {
        return !network.equals(primaryNetwork) && VpcNetworkManager.isNativeNetwork(config, network);
    }
}
