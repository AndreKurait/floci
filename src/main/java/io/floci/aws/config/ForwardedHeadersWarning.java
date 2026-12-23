package io.floci.aws.config;

import io.quarkus.runtime.StartupEvent;
import io.quarkus.vertx.http.runtime.ProxyConfig;
import io.quarkus.vertx.http.runtime.VertxHttpConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/**
 * Warns at startup when Quarkus reads forwarding headers and no trusted proxy is named, because it then takes them
 * from every peer: whoever reaches Floci's port chooses the scheme and address a request seems to come with, and so
 * what a policy's {@code aws:SecureTransport} condition reads. Only a warning, since a setup whose network lets
 * nobody but its proxy reach that port is sound.
 */
@ApplicationScoped
public class ForwardedHeadersWarning {

    private static final Logger LOG = Logger.getLogger(ForwardedHeadersWarning.class);

    private final ProxyConfig proxy;

    @Inject
    public ForwardedHeadersWarning(VertxHttpConfig http) {
        this(http.proxy());
    }

    ForwardedHeadersWarning(ProxyConfig proxy) {
        this.proxy = proxy;
    }

    void onStart(@Observes StartupEvent ignored) {
        if (everyPeerIsTrusted(proxy)) {
            LOG.warn("Proxy address forwarding is on without QUARKUS_HTTP_PROXY_TRUSTED_PROXIES, so any client can set "
                    + "the Forwarded or X-Forwarded-* headers Floci reads, and with them aws:SecureTransport: set it "
                    + "to your proxy's address");
        }
    }

    /** A proxy is trusted by its address or by its client certificate; with neither named, Quarkus trusts every peer. */
    static boolean everyPeerIsTrusted(ProxyConfig proxy) {
        return proxy.proxyAddressForwarding() && proxy.trustedProxies().isEmpty() && proxy.trustedProxy().isEmpty();
    }
}
