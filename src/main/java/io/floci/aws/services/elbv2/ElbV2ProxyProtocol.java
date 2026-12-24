package io.floci.aws.services.elbv2;

import io.floci.aws.services.elbv2.model.TargetGroup;
import io.netty.util.NetUtil;
import io.vertx.core.net.SocketAddress;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Proxy protocol version 2, with which a Network Load Balancer tells a target whose connection it relays: "the load
 * balancer prepends a proxy protocol header to the TCP data" (user guide of Network Load Balancers, Target group
 * attributes). The target sees the load balancer's own address otherwise. The HAProxy project specifies the bytes.
 */
final class ElbV2ProxyProtocol {
    private static final byte[] SIGNATURE = {'\r', '\n', '\r', '\n', 0, '\r', '\n', 'Q', 'U', 'I', 'T', '\n'};
    /** The version, 2, and the command: whether the sender speaks for itself or for a client. */
    private static final byte LOCAL = 0x20;
    private static final byte PROXY = 0x21;
    private static final byte NO_ADDRESSES = 0x00;
    private static final byte TCP_OVER_IPV4 = 0x11;
    private static final byte TCP_OVER_IPV6 = 0x21;

    private ElbV2ProxyProtocol() {}

    static boolean enabled(TargetGroup group) {
        return Boolean.parseBoolean(group.getAttributes().get("proxy_protocol_v2.enabled"));
    }

    /** What stands before the bytes of {@code client}, which reached the load balancer at {@code listener}. */
    static byte[] header(SocketAddress client, SocketAddress listener) {
        byte[] source = NetUtil.createByteArrayFromIpAddressString(client.hostAddress());
        byte[] destination = NetUtil.createByteArrayFromIpAddressString(listener.hostAddress());
        boolean ipv4 = source.length == 4 && destination.length == 4;
        int length = ipv4 ? 4 : 16;
        return start(PROXY, ipv4 ? TCP_OVER_IPV4 : TCP_OVER_IPV6, 2 * length + 4)
                .put(widened(source, length)).put(widened(destination, length))
                .putShort((short) client.port()).putShort((short) listener.port()).array();
    }

    /**
     * What stands before a health check: "The proxy protocol header is also included in health check connections from
     * the load balancer. However, with health check connections, the client connection information is not sent".
     */
    static byte[] healthCheck() {
        return start(LOCAL, NO_ADDRESSES, 0).array();
    }

    private static ByteBuffer start(byte command, byte family, int addresses) {
        return ByteBuffer.allocate(SIGNATURE.length + 4 + addresses).put(SIGNATURE).put(command).put(family)
                .putShort((short) addresses);
    }

    /** An IPv4 address beside an IPv6 one is written as IPv6 writes it, {@code ::ffff:192.0.2.1}. */
    private static byte[] widened(byte[] address, int length) {
        if (address.length == length) {
            return address;
        }
        byte[] mapped = new byte[length];
        Arrays.fill(mapped, 10, 12, (byte) 0xff);
        System.arraycopy(address, 0, mapped, 12, address.length);
        return mapped;
    }
}
