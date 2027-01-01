package io.floci.aws.core.common;

import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.quarkus.vertx.http.HttpServer;
import io.quarkus.vertx.http.runtime.ProxyConfig;
import io.quarkus.vertx.http.runtime.VertxHttpConfig;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.ext.web.Router;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Carries the forwarding headers of a request that Floci itself sends to its own listener, as CloudFront does to an
 * origin, API Gateway to an HTTP integration and EventBridge to an API destination that Floci serves. Quarkus's proxy
 * settings can make the listener take the address, scheme and host of a request from those headers. This request comes
 * from Floci, so they travel in {@link #HEADER} and get their own names back when the listener has taken all three from
 * the connection and the {@code Host}. Each value starts with a secret drawn when Floci starts, and one without it is
 * dropped. One over HTTP/2 gets no header back where Quarkus is set to read them, as {@link RequestTransport} reads the
 * scheme of such a request from its headers again.
 */
@ApplicationScoped
public class ForwardedHeaderRelay {

    /** Carries one forwarding header: the secret, a space, the header's name, a colon and its value. */
    public static final String HEADER = "X-Floci-Forwarded";

    /** Ahead of Floci's routes after {@link RequestTargets}, each of which finds the headers under their own names. */
    private static final int ROUTE_ORDER = -1000;

    private final byte[] token;
    /** The headers Quarkus is set to read the host and the path's prefix from, in lower case. */
    private final Set<String> configuredNames;
    private final boolean proxyForwarding;
    private final HttpServer httpServer;
    private final TlsProxyServer tlsProxy;
    private final BridgeGatewayRelay bridgeRelay;

    @Inject
    public ForwardedHeaderRelay(VertxHttpConfig http, HttpServer httpServer, TlsProxyServer tlsProxy,
                                BridgeGatewayRelay bridgeRelay) {
        this(http.proxy(), httpServer, tlsProxy, bridgeRelay);
    }

    ForwardedHeaderRelay(ProxyConfig proxy, HttpServer httpServer, TlsProxyServer tlsProxy,
                         BridgeGatewayRelay bridgeRelay) {
        this.httpServer = httpServer;
        this.tlsProxy = tlsProxy;
        this.bridgeRelay = bridgeRelay;
        this.proxyForwarding = proxy.proxyAddressForwarding();
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        this.token = HexFormat.of().formatHex(bytes).getBytes(StandardCharsets.UTF_8);
        this.configuredNames = Set.copyOf(List.of(proxy.forwardedHostHeader().toLowerCase(Locale.ROOT),
                proxy.forwardedPrefixHeader().toLowerCase(Locale.ROOT)));
    }

    /** Whether a header of this name says of a request what a proxy knows of the one it forwards. */
    public static boolean isForwardingHeader(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.equals("forwarded") || lower.startsWith("x-forwarded-");
    }

    /**
     * Whether Floci's own listener takes a request over a connection to {@code port} of {@code address}, which is a
     * TLS one to {@code tlsHost}, or a plain one when that is null. It is asked of the address connected to, as a name
     * can lead elsewhere the next time. The Docker bridge's gateway address leads to Floci while
     * {@link BridgeGatewayRelay} listens there.
     */
    public boolean reaches(InetAddress address, int port, String tlsHost) {
        if (port == (tlsHost == null ? httpServer.getPort() : httpServer.getSecurePort())) {
            return tlsProxy.apiListensOnOwn(address) || bridgeRelay.listensOn(address, port);
        }
        return (tlsHost == null ? tlsProxy.reservesPort(port) : tlsProxy.servesApiOverTls(port, tlsHost))
                && (tlsProxy.listensOnOwn(address) || bridgeRelay.listensOn(address, port));
    }

    /** As above, for a connection to {@code address} that a request to {@code target} goes over. */
    public boolean reaches(InetAddress address, URI target) {
        boolean tls = "https".equalsIgnoreCase(target.getScheme());
        int defaultPort = tls ? 443 : 80;
        return reaches(address, target.getPort() < 0 ? defaultPort : target.getPort(), tls ? target.getHost() : null);
    }

    /** Whether {@code name} has to travel in {@link #HEADER}. */
    public boolean carries(String name) {
        return isForwardingHeader(name) || configuredNames.contains(name.toLowerCase(Locale.ROOT));
    }

    /** Whether one of {@code names} has to. */
    public boolean carriesAny(Collection<String> names) {
        return names.stream().anyMatch(this::carries);
    }

    /** The value of {@link #HEADER} that carries the header {@code name} with {@code value}. */
    public String carried(String name, String value) {
        return new String(token, StandardCharsets.UTF_8) + " " + name + ":" + value;
    }

    /** Moves the headers among {@code headers} that have to travel in {@link #HEADER} there. */
    public void carry(MultiMap headers) {
        List<Map.Entry<String, String>> forwarding = headers.entries().stream()
                .filter(header -> carries(header.getKey())).toList();
        forwarding.forEach(header -> headers.remove(header.getKey()));
        forwarding.forEach(header -> headers.add(HEADER, carried(header.getKey(), header.getValue())));
    }

    void register(@Observes Router router) {
        router.route().order(ROUTE_ORDER).handler(context -> {
            restore(context.request());
            context.next();
        });
    }

    private void restore(HttpServerRequest request) {
        List<String> values = request.headers().getAll(HEADER);
        if (values.isEmpty()) {
            return;
        }
        request.headers().remove(HEADER);
        if (proxyForwarding && request.version() == HttpVersion.HTTP_2) {
            return;
        }
        // Quarkus reads the forwarding headers once, at the latest here: they are not back yet.
        request.remoteAddress();
        for (String value : values) {
            int nameAt = value.indexOf(' ') + 1;
            int colon = value.indexOf(':', nameAt);
            if (nameAt > 0 && colon > nameAt && MessageDigest.isEqual(token,
                    value.substring(0, nameAt - 1).getBytes(StandardCharsets.UTF_8))) {
                request.headers().add(value.substring(nameAt, colon), value.substring(colon + 1));
            }
        }
    }
}
