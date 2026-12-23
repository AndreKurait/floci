package io.floci.aws.services.ecs.container;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.regex.Pattern;

/**
 * The commands that, inside a task's own network namespace, send the credentials endpoint
 * (169.254.170.2:80) to the credentials proxy at that proxy's address on the task's Docker network. In the namespace of
 * an EC2 instance, which its {@code host} tasks share, they send it to Floci's credentials server.
 *
 * <p>The task still dials 169.254.170.2, as on AWS. Without this, that traffic is a link-local peer
 * on the same bridge, and Docker's isolation rules for an {@code --internal} network drop any packet
 * on the bridge whose source or destination is outside the network's subnet: the connection never
 * leaves SYN-SENT. Rewriting the destination to the proxy's in-subnet address, from an in-subnet
 * source, keeps every packet on the bridge inside the subnet, so neither the host's iptables nor the
 * Docker daemon configuration has to change.
 */
final class EcsCredentialsEndpointRouting {
    private EcsCredentialsEndpointRouting() {}

    private static final Pattern HOST_NAME = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?");

    /** The in-namespace script for the proxy at {@code proxyAddress}, an IPv4 literal. */
    static String commands(String proxyAddress) {
        if (proxyAddress == null) {
            throw new IllegalArgumentException("The credentials proxy address is required");
        }
        InetAddress address;
        try {
            address = InetAddress.ofLiteral(proxyAddress);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The credentials proxy address must be an IPv4 literal", e);
        }
        if (!(address instanceof Inet4Address) || address.isAnyLocalAddress()
                || address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isMulticastAddress()
                || "255.255.255.255".equals(address.getHostAddress())) {
            throw new IllegalArgumentException("The credentials proxy requires a unicast, non-link-local IPv4 address");
        }
        return script("target='" + address.getHostAddress() + "'", 80);
    }

    /**
     * The script for a server at {@code host}, an IPv4 address or a name the namespace resolves, on {@code port}.
     */
    static String serverCommands(String host, int port) {
        if (host == null || !HOST_NAME.matcher(host).matches() || port < 1 || port > 65535) {
            throw new IllegalArgumentException("The credentials server requires an IPv4 address or name, and a port");
        }
        // A name can be one that only the namespace's hosts file holds, as host.docker.internal.
        return script(host.matches("[0-9.]+") ? "target='" + host + "'"
                : "target=$(getent ahostsv4 '" + host + "' | awk 'NR == 1 {print $1; exit}')", port);
    }

    private static String script(String setTarget, int port) {
        // Linux selects a source before OUTPUT DNAT. The host route pins the source to the task's
        // address on the proxy's network, so the rewritten packet is in-subnet at both ends.
        return """
                set -eu
                %1$s
                route=$(ip -4 route get "$target")
                device=; source=
                set -- $route
                [ "${1-}" = "$target" ] || exit 1
                while [ "$#" -gt 0 ]; do
                  case "$1" in dev) device=${2-} ;; src) source=${2-} ;; esac
                  shift
                done
                case "$device" in ''|lo|*[!A-Za-z0-9_.:-]*) exit 1 ;; esac
                case "$source" in ''|*[!0-9.]*) exit 1 ;; esac
                ip -4 -o addr show dev "$device" | grep -Fq "inet $source/" || exit 1
                ip -4 route replace 169.254.170.2/32 dev "$device" scope link src "$source"
                nft -f - <<FLOCI_ECS_CREDENTIALS
                add table ip floci_ecs_credentials
                add chain ip floci_ecs_credentials output { type nat hook output priority dstnat; }
                flush chain ip floci_ecs_credentials output
                add rule ip floci_ecs_credentials output ip daddr 169.254.170.2 tcp dport 80 dnat to $target:%2$d
                FLOCI_ECS_CREDENTIALS
                """.formatted(setTarget, port);
    }
}
