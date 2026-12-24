package io.floci.aws.core.common.tls;

import io.floci.aws.core.common.CertificateReferenceResolver.CertificateMaterial;
import io.vertx.core.Vertx;
import org.jboss.logging.Logger;

import javax.net.ssl.X509KeyManager;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The key managers of the names that services have certificates for. Every handshake asks the services, so a certificate
 * that is new, replaced or gone needs no change to a listener.
 */
public final class NamedKeyManagers {

    static final NamedKeyManagers NONE = new NamedKeyManagers(null, List.of());

    private static final Logger LOG = Logger.getLogger(NamedKeyManagers.class);

    private final Vertx vertx;
    private final Iterable<ServerNameCertificates> services;
    /** By name; one stays after its certificate has gone, for a handshake that has begun with it. */
    private final Map<String, Named> managers = new ConcurrentHashMap<>();

    private record Named(CertificateMaterial certificate, ReloadingKeyManager manager) {
    }

    public NamedKeyManagers(Vertx vertx, Iterable<ServerNameCertificates> services) {
        this.vertx = vertx;
        this.services = services;
    }

    /** The key manager for a handshake that begins now, or null for a name that no service has a certificate for. */
    X509KeyManager current(String host) {
        Optional<CertificateMaterial> certificate = certificateOf(host);
        if (certificate.isEmpty()) {
            return null;
        }
        try {
            return managers.compute(host, (name, known) -> upToDate(known, certificate.orElseThrow())).manager();
        } catch (IllegalStateException unusable) {
            LOG.warnv("Cannot serve {0} with its certificate {1}: {2}", host, certificate.orElseThrow().arn(),
                    unusable.getMessage());
            return null;
        }
    }

    /** The key manager that {@link #current} gave a handshake which reads its key and chain now, or null. */
    X509KeyManager begun(String host) {
        Named known = managers.get(host);
        return known == null ? null : known.manager();
    }

    private Named upToDate(Named known, CertificateMaterial certificate) {
        if (known != null && known.certificate().equals(certificate)) {
            return known;
        }
        X509KeyManager loaded = ReloadingKeyManager.keyManagerOf(vertx, SniKeyManager.keyStoreOf(List.of(certificate)));
        if (known == null) {
            return new Named(certificate, new ReloadingKeyManager(loaded));
        }
        known.manager().reload(loaded);
        return new Named(certificate, known.manager());
    }

    private Optional<CertificateMaterial> certificateOf(String host) {
        for (ServerNameCertificates service : services) {
            try {
                Optional<CertificateMaterial> certificate = service.certificateOf(host);
                if (certificate.isPresent()) {
                    return certificate;
                }
            } catch (RuntimeException failure) {
                LOG.debugv("No certificate of {0} for {1}: {2}", service.getClass().getSimpleName(), host,
                        failure.getMessage());
            }
        }
        return Optional.empty();
    }
}
