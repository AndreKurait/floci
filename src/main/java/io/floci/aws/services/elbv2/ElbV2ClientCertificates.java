package io.floci.aws.services.elbv2;

import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.ssl.ApplicationProtocolNegotiator;
import io.netty.handler.ssl.SslContext;
import io.vertx.core.http.ClientAuth;
import io.vertx.core.net.JdkSSLEngineOptions;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.SSLEngineOptions;
import io.vertx.core.net.TrustOptions;
import io.vertx.core.spi.tls.SslContextFactory;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSessionContext;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Has a listener's TLS server ask its clients for a certificate, from the next handshake on and without a restart, when
 * one of the listeners it serves wants one. The handshake proves that a client holds the key of the certificate it
 * presents and decides nothing else: the server may serve several listeners, and which one a request is for shows only
 * later. {@link ElbV2MutualTls} then decides for that listener.
 */
final class ElbV2ClientCertificates {

    private ElbV2ClientCertificates() {
    }

    /** What the listeners of one server want: a certificate, of one of {@code advertised} where that names any. */
    record Request(boolean asked, List<X509Certificate> advertised) {
        static final Request NONE = new Request(false, List.of());
    }

    /** The engine options the server has already go on deciding all else, such as whether to negotiate HTTP/2. */
    static void configure(NetServerOptions options, Supplier<Request> wanted) {
        SSLEngineOptions own = options.getSslEngineOptions();
        options.setSslEngineOptions(new AskingEngineOptions(own == null ? new JdkSSLEngineOptions() : own, wanted))
                .setClientAuth(ClientAuth.REQUEST)
                .setTrustOptions(TrustOptions.wrap(new PresentedCertificates(wanted)));
    }

    private static final class AskingEngineOptions extends JdkSSLEngineOptions {

        private final SSLEngineOptions engine;
        private final Supplier<Request> wanted;

        private AskingEngineOptions(SSLEngineOptions engine, Supplier<Request> wanted) {
            this.engine = engine;
            this.wanted = wanted;
            setUseWorkerThread(engine.getUseWorkerThread());
        }

        @Override
        public AskingEngineOptions copy() {
            return new AskingEngineOptions(engine.copy(), wanted);
        }

        @Override
        public SslContextFactory sslContextFactory() {
            return new AskingContextFactory(engine.sslContextFactory(), engine.sslContextFactory(), wanted);
        }
    }

    /** Builds one context that asks for a certificate and one that does not. */
    private record AskingContextFactory(SslContextFactory asking, SslContextFactory silent, Supplier<Request> wanted)
            implements SslContextFactory {

        @Override
        public SslContextFactory useAlpn(boolean useAlpn) {
            asking.useAlpn(useAlpn);
            silent.useAlpn(useAlpn);
            return this;
        }

        @Override
        public SslContextFactory forServer(io.netty.handler.ssl.ClientAuth clientAuth) {
            asking.forServer(io.netty.handler.ssl.ClientAuth.OPTIONAL);
            silent.forServer(io.netty.handler.ssl.ClientAuth.NONE);
            return this;
        }

        @Override
        public SslContextFactory enabledProtocols(Set<String> protocols) {
            asking.enabledProtocols(protocols);
            silent.enabledProtocols(protocols);
            return this;
        }

        @Override
        public SslContextFactory keyMananagerFactory(KeyManagerFactory keys) {
            asking.keyMananagerFactory(keys);
            silent.keyMananagerFactory(keys);
            return this;
        }

        @Override
        public SslContextFactory trustManagerFactory(TrustManagerFactory trust) {
            asking.trustManagerFactory(trust);
            return this;
        }

        @Override
        public SslContextFactory enabledCipherSuites(Set<String> cipherSuites) {
            asking.enabledCipherSuites(cipherSuites);
            silent.enabledCipherSuites(cipherSuites);
            return this;
        }

        @Override
        public SslContextFactory applicationProtocols(List<String> protocols) {
            asking.applicationProtocols(protocols);
            silent.applicationProtocols(protocols);
            return this;
        }

        @Override
        public SslContext create() throws SSLException {
            return new AskingContext(asking.create(), silent.create(), wanted);
        }
    }

    /**
     * Takes one of two contexts for each connection. They share no sessions, so a client that connected before it was
     * asked for a certificate is asked for it with its next connection instead of resuming a session without one.
     */
    private static final class AskingContext extends SslContext {

        private final SslContext asking;
        private final SslContext silent;
        private final Supplier<Request> wanted;

        private AskingContext(SslContext asking, SslContext silent, Supplier<Request> wanted) {
            this.asking = asking;
            this.silent = silent;
            this.wanted = wanted;
        }

        private SslContext current() {
            return wanted.get().asked() ? asking : silent;
        }

        @Override
        public boolean isClient() {
            return false;
        }

        @Override
        public List<String> cipherSuites() {
            return silent.cipherSuites();
        }

        @Override
        public ApplicationProtocolNegotiator applicationProtocolNegotiator() {
            return silent.applicationProtocolNegotiator();
        }

        @Override
        public SSLEngine newEngine(ByteBufAllocator allocator) {
            return current().newEngine(allocator);
        }

        @Override
        public SSLEngine newEngine(ByteBufAllocator allocator, String peerHost, int peerPort) {
            return current().newEngine(allocator, peerHost, peerPort);
        }

        @Override
        public SSLSessionContext sessionContext() {
            return silent.sessionContext();
        }
    }

    /** Takes whatever certificate a client presents: whether it is trusted is for {@link ElbV2MutualTls} to say. */
    private static final class PresentedCertificates extends X509ExtendedTrustManager {

        private final Supplier<Request> wanted;

        private PresentedCertificates(Supplier<Request> wanted) {
            this.wanted = wanted;
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return wanted.get().advertised().toArray(new X509Certificate[0]);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
            throw new UnsupportedOperationException("A listener is a server");
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
            throw new UnsupportedOperationException("A listener is a server");
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
            throw new UnsupportedOperationException("A listener is a server");
        }
    }
}
