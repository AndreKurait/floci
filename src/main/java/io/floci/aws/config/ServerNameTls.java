package io.floci.aws.config;

import io.floci.aws.core.common.tls.NamedKeyManagers;
import io.floci.aws.core.common.tls.ServerNameCertificates;
import io.floci.aws.core.common.tls.SniKeyManager;
import io.quarkus.tls.TlsConfiguration;
import io.quarkus.vertx.http.HttpServerConfigCustomizer;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerConfig;
import io.vertx.core.net.ClientSSLOptions;
import io.vertx.core.net.KeyCertOptions;
import io.vertx.core.net.SSLEngineOptions;
import io.vertx.core.net.ServerSSLOptions;
import io.vertx.core.net.TrustOptions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import javax.net.ssl.SSLContext;
import java.security.KeyStore;
import java.util.Optional;

/**
 * Lets Floci's HTTPS listener present, beside its own certificate, those that services answer their customers' names with
 * ({@link ServerNameCertificates}), chosen by the server name in the TLS handshake. A name that Floci's certificate
 * covers keeps that one.
 */
@ApplicationScoped
public class ServerNameTls implements HttpServerConfigCustomizer {

    private final Vertx vertx;
    private final NamedKeyManagers named;

    @Inject
    public ServerNameTls(Vertx vertx, Instance<ServerNameCertificates> services) {
        this.vertx = vertx;
        this.named = new NamedKeyManagers(vertx, services);
    }

    @Override
    public void customizeHttpsServer(HttpServerConfig config, ServerSSLOptions options) {
        // Quarkus asks with TLS off, too, when there is no certificate.
        if (options.getKeyCertOptions() != null) {
            // The key manager chooses by the name itself; with SNI, Vert.x would look for a context of each name first.
            options.setSni(false).setKeyCertOptions(byServerName(options.getKeyCertOptions()));
        }
    }

    /**
     * {@code own} for the event that announces Floci's renewed certificate, from which the listener takes its options:
     * without this it would lose the services' certificates then.
     */
    TlsConfiguration presenting(TlsConfiguration own) {
        return new Presenting(own, byServerName(own.getKeyStoreOptions()));
    }

    private KeyCertOptions byServerName(KeyCertOptions own) {
        return KeyCertOptions.wrap(new SniKeyManager(vertx, own, named));
    }

    private record Presenting(TlsConfiguration own, KeyCertOptions keyStoreOptions) implements TlsConfiguration {
        @Override
        public KeyCertOptions getKeyStoreOptions() {
            return keyStoreOptions;
        }

        @Override
        public ServerSSLOptions getServerSSLOptions() {
            return own.getServerSSLOptions().setSni(false).setKeyCertOptions(keyStoreOptions);
        }

        @Override
        public boolean usesSni() {
            return false;
        }

        @Override
        public KeyStore getKeyStore() {
            return own.getKeyStore();
        }

        @Override
        public KeyStore getTrustStore() {
            return own.getTrustStore();
        }

        @Override
        public TrustOptions getTrustStoreOptions() {
            return own.getTrustStoreOptions();
        }

        @Override
        public ClientSSLOptions getClientSSLOptions() {
            return own.getClientSSLOptions();
        }

        @Override
        public SSLContext createSSLContext() throws Exception {
            return own.createSSLContext();
        }

        @Override
        public boolean isTrustAll() {
            return own.isTrustAll();
        }

        @Override
        public Optional<String> getHostnameVerificationAlgorithm() {
            return own.getHostnameVerificationAlgorithm();
        }

        @Override
        public Optional<SSLEngineOptions> getSslEngineOptions() {
            return own.getSslEngineOptions();
        }

        @Override
        public boolean reload() {
            return own.reload();
        }

        @Override
        public String getName() {
            return own.getName();
        }
    }
}
