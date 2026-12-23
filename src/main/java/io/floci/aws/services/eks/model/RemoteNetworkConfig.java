package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/** The networks of a cluster's EKS Hybrid Nodes and of the pods on them. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RemoteNetworkConfig(List<RemoteNetwork> remoteNodeNetworks, List<RemoteNetwork> remotePodNetworks) {

    /** The request that removes the configuration, as UpdateClusterConfig takes it. */
    public static final RemoteNetworkConfig REMOVED = new RemoteNetworkConfig(List.of(), List.of());

    /** One entry of either list. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RemoteNetwork(List<String> cidrs) { }

    /** {@code config} with each empty list left out, or null when it names no network. */
    public static RemoteNetworkConfig named(RemoteNetworkConfig config) {
        if (config == null) {
            return null;
        }
        List<RemoteNetwork> nodes = orNull(config.remoteNodeNetworks());
        List<RemoteNetwork> pods = orNull(config.remotePodNetworks());
        return nodes == null && pods == null ? null : new RemoteNetworkConfig(nodes, pods);
    }

    /** Every CIDR block {@code config} names, node networks first; none for null. */
    public static List<String> cidrs(RemoteNetworkConfig config) {
        return config == null ? List.of() : Stream.of(config.remoteNodeNetworks(), config.remotePodNetworks())
                .filter(Objects::nonNull).flatMap(List::stream).flatMap(network -> network.cidrs().stream()).toList();
    }

    private static List<RemoteNetwork> orNull(List<RemoteNetwork> networks) {
        return networks == null || networks.isEmpty() ? null : networks;
    }
}
