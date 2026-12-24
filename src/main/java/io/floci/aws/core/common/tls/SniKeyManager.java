package io.floci.aws.core.common.tls;

import io.floci.aws.core.common.CertificateReferenceResolver.CertificateMaterial;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.KeyCertOptions;
import io.vertx.core.net.PemKeyCertOptions;
import org.jboss.logging.Logger;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509KeyManager;
import java.io.ByteArrayInputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.Locale;
import java.util.function.Function;

/**
 * Chooses a listener's certificate by the server name that a client asks for: the one of its own that covers the name,
 * else the one that a service has for it ({@link NamedKeyManagers}), else the listener's default. Host-qualified aliases
 * keep key and chain lookups on the selected manager. The listener's own certificates are a snapshot, which an enclosing
 * {@link ReloadingKeyManager} replaces and also qualifies by certificate generation.
 */
public final class SniKeyManager extends X509ExtendedKeyManager {

    private static final Logger LOG = Logger.getLogger(SniKeyManager.class);

    private final X509KeyManager defaultManager;
    private final Function<String, KeyManagerFactory> managers;
    private final NamedKeyManagers named;

    public SniKeyManager(Vertx vertx, KeyCertOptions options) {
        this(vertx, options, NamedKeyManagers.NONE);
    }

    public SniKeyManager(Vertx vertx, KeyCertOptions options, NamedKeyManagers named) {
        this.named = named;
        defaultManager = ReloadingKeyManager.keyManagerOf(vertx, options);
        try {
            managers = options.keyManagerFactoryMapper(vertx);
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot load the listener's SNI certificates", failure);
        }
    }

    /** The key store of these certificates, the first one its default. */
    public static PemKeyCertOptions keyStoreOf(Collection<CertificateMaterial> certificates) {
        PemKeyCertOptions options = new PemKeyCertOptions();
        for (CertificateMaterial certificate : certificates) {
            if (certificate.privateKey() == null || certificate.privateKey().isBlank()
                    || certificate.certificateBody() == null || certificate.certificateBody().isBlank()) {
                throw new IllegalStateException("Certificate " + certificate.arn()
                        + " does not contain TLS key material");
            }
            options.addKeyValue(Buffer.buffer(certificate.privateKey()));
            options.addCertValue(Buffer.buffer(pemChain(certificate)));
        }
        return options;
    }

    private static String pemChain(CertificateMaterial certificate) {
        String body = certificate.certificateBody().stripTrailing();
        String chain = certificate.certificateChain();
        if (chain == null || chain.isBlank()) {
            return body + "\n";
        }
        try {
            CertificateFactory.getInstance("X.509").generateCertificates(
                    new ByteArrayInputStream(chain.getBytes(StandardCharsets.US_ASCII)));
            return body + "\n" + chain.strip() + "\n";
        } catch (CertificateException e) {
            LOG.warnv("Certificate {0} has an invalid optional chain; serving its leaf certificate only",
                    certificate.arn());
            return body + "\n";
        }
    }

    @Override
    public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
        String requested = SniHostNames.requested(engine.getHandshakeSession());
        String host = requested == null ? "" : requested.toLowerCase(Locale.ROOT);
        X509KeyManager manager = managerFor(host, named::current);
        String alias = manager instanceof X509ExtendedKeyManager extended
                ? extended.chooseEngineServerAlias(keyType, issuers, engine)
                : manager.chooseServerAlias(keyType, issuers, null);
        return alias == null ? null : host + ":" + alias;
    }

    @Override
    public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
        String alias = defaultManager.chooseServerAlias(keyType, issuers, socket);
        return alias == null ? null : ":" + alias;
    }

    @Override
    public String[] getServerAliases(String keyType, Principal[] issuers) {
        String[] aliases = defaultManager.getServerAliases(keyType, issuers);
        if (aliases == null) {
            return new String[0];
        }
        String[] qualified = new String[aliases.length];
        for (int i = 0; i < aliases.length; i++) {
            qualified[i] = ":" + aliases[i];
        }
        return qualified;
    }

    @Override
    public X509Certificate[] getCertificateChain(String alias) {
        int separator = alias == null ? -1 : alias.indexOf(':');
        return separator < 0 ? null : managerFor(alias.substring(0, separator), named::begun)
                .getCertificateChain(alias.substring(separator + 1));
    }

    @Override
    public PrivateKey getPrivateKey(String alias) {
        int separator = alias == null ? -1 : alias.indexOf(':');
        return separator < 0 ? null : managerFor(alias.substring(0, separator), named::begun)
                .getPrivateKey(alias.substring(separator + 1));
    }

    @Override
    public String[] getClientAliases(String keyType, Principal[] issuers) {
        return new String[0];
    }

    @Override
    public String chooseClientAlias(String[] keyTypes, Principal[] issuers, Socket socket) {
        return null;
    }

    @Override
    public String chooseEngineClientAlias(String[] keyTypes, Principal[] issuers, SSLEngine engine) {
        return null;
    }

    private X509KeyManager managerFor(String host, Function<String, X509KeyManager> ofServices) {
        if (host.isEmpty()) {
            return defaultManager;
        }
        KeyManagerFactory factory = managers.apply(host);
        if (factory != null) {
            for (KeyManager manager : factory.getKeyManagers()) {
                if (manager instanceof X509KeyManager x509) {
                    return x509;
                }
            }
        }
        X509KeyManager service = ofServices.apply(host);
        return service == null ? defaultManager : service;
    }
}
