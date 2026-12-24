package io.floci.aws.services.ec2.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * One of the two tunnels of a VPN connection. {@code settings}, {@code permitted} and {@code logging} hold the options
 * the caller gave, under the names of the API: single values, lists of permitted values, and the CloudWatch log
 * options.
 */
@RegisterForReflection
public record VpnTunnel(String outsideIpAddress, String insideCidr, String preSharedKey, Map<String, String> settings,
                        Map<String, List<String>> permitted, Map<String, String> logging) {

    /** Leaves out the pre-shared key, which must not reach a log. */
    @Override
    public String toString() {
        return "VpnTunnel[outsideIpAddress=" + outsideIpAddress + ", insideCidr=" + insideCidr + ']';
    }
}
