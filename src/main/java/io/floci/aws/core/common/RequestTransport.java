package io.floci.aws.core.common;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.InstanceHandle;
import io.quarkus.arc.Unremovable;
import io.quarkus.vertx.http.runtime.ProxyConfig;
import io.quarkus.vertx.http.runtime.VertxHttpConfig;
import io.quarkus.vertx.http.runtime.options.HttpServerCommonHandlers;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.ClientAuth;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.internal.http.HttpServerRequestInternal;
import io.vertx.core.internal.http.HttpServerRequestWrapper;
import io.vertx.core.net.SocketAddress;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Whether a request was sent over TLS, as {@code aws:SecureTransport} reads it: whether its connection is a TLS one
 * or, behind a proxy that Quarkus's own proxy settings trust, whether the scheme that proxy forwards is
 * {@code https}. Every reader of that key asks here, not {@link HttpServerRequest#isSSL()} or the scheme of the
 * request's URI: those take the scheme an HTTP/2 request names for itself, which says nothing of its connection.
 */
@ApplicationScoped
@Unremovable
public class RequestTransport {

    private static final String HTTPS = "https";

    private final ProxyConfig proxy;
    private final Vertx vertx;

    @Inject
    public RequestTransport(VertxHttpConfig http, Vertx vertx) {
        this(http.proxy(), vertx);
    }

    RequestTransport(ProxyConfig proxy, Vertx vertx) {
        this.proxy = proxy;
        this.vertx = vertx;
    }

    /** Whether {@code request} was sent over TLS. */
    public static boolean isSecure(HttpServerRequest request) {
        return isSecure(request, running());
    }

    static boolean isSecure(HttpServerRequest request, RequestTransport running) {
        HttpVersion version = request.version();
        if (version == null || version == HttpVersion.HTTP_1_0 || version == HttpVersion.HTTP_1_1) {
            // Names no scheme of its own: this is its connection's, or the one a trusted proxy forwards.
            return request.isSSL();
        }
        boolean tls = request.connection().isSsl();
        if (request.isSSL() == tls) {
            return tls;
        }
        return running == null ? tls : running.forwardedSecure(request, tls);
    }

    /** {@code https} or {@code http}, as {@link #isSecure} says. */
    public static String scheme(HttpServerRequest request) {
        return isSecure(request) ? HTTPS : "http";
    }

    /**
     * Whether {@code request}, which says otherwise than its connection, {@code tls}, was sent over TLS. A forwarding
     * header may say so, but only a trusted proxy's, so Quarkus reads the headers again with the connection's scheme
     * in place of the request's own. What it can't tell at once, as for a proxy trusted by a host name it has to look
     * up or by its client certificate, counts as not sent over TLS.
     */
    boolean forwardedSecure(HttpServerRequest request, boolean tls) {
        if (!proxy.proxyAddressForwarding()) {
            return tls;
        }
        if (!proxy.trustedProxy().isEmpty()) {
            return false;
        }
        AtomicBoolean secure = new AtomicBoolean();
        forwarding(forwarded -> secure.set(HTTPS.equals(forwarded.scheme()))).handle(new AsConnected(request, tls));
        return secure.get();
    }

    /** Quarkus's own reading of the forwarding headers, set as for Floci's listener, that hands the request on. */
    Handler<HttpServerRequest> forwarding(Handler<HttpServerRequest> next) {
        return HttpServerCommonHandlers.applyProxy(proxy, next, () -> vertx, ClientAuth.NONE, Optional.empty(),
                "quarkus.http");
    }

    /** The application's, or null off a running application (a plain unit test). */
    private static RequestTransport running() {
        ArcContainer container = Arc.container();
        if (container == null || !container.isRunning()) {
            return null;
        }
        // Not closed: the bean is application-scoped and shared, and closing its handle may destroy it.
        InstanceHandle<RequestTransport> transport = container.instance(RequestTransport.class);
        return transport.isAvailable() ? transport.get() : null;
    }

    /** The request with the scheme and peer of its connection, and headers of its own for Quarkus to change. */
    private static final class AsConnected extends HttpServerRequestWrapper {

        private final String scheme;
        private final MultiMap headers;

        AsConnected(HttpServerRequest request, boolean tls) {
            super((HttpServerRequestInternal) request);
            this.scheme = tls ? HTTPS : "http";
            this.headers = MultiMap.caseInsensitiveMultiMap().addAll(request.headers());
        }

        @Override
        public String scheme() {
            return scheme;
        }

        @Override
        public SocketAddress remoteAddress() {
            return connection().remoteAddress();
        }

        @Override
        public MultiMap headers() {
            return headers;
        }

        @Override
        public String getHeader(String name) {
            return headers.get(name);
        }

        @Override
        public String getHeader(CharSequence name) {
            return headers.get(name);
        }
    }
}
